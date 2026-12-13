package com.translator.state;

import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.gateway.GrantController;
import com.translator.gateway.SecurityContextResolver;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.Cardinality;
import com.translator.onboarding.CatalogSpecModels.ClaimBinding;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.onboarding.CatalogSyncService.SyncSummary;
import com.translator.onboarding.CatalogSyncService;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.onboarding.SemanticCompilerService;
import com.translator.query.PostgresQueryCompiler;
import com.translator.query.QueryContractModels.AggregateOp;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryGenerationService;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.rag.HybridRagService;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.PiiTier;
import com.translator.state.security.PrincipalDirectory;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.translator.connector.WarehouseFixture.approve;
import static com.translator.connector.WarehouseFixture.observe;
import static com.translator.connector.WarehouseFixture.tenantConnector;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end P2 + P3 PostgreSQL integration suite:
 * runs Flyway migrations, syncs schema, compiles snapshot, ingests isolated RAG docs,
 * and generates a QueryArtifact with live EXPLAIN verification.
 *
 * @author navneet.prabhakar
 */
@Testcontainers(disabledWithoutDocker = true)
class P2P3PostgresIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("translator")
            .withUsername("translator_admin")
            .withPassword("translator_admin_pass");

    private static DestinationConnectionRegistry registry;
    private static HikariDataSource adminPool;
    private static HikariDataSource appPool;
    private static JdbcClient appClient;
    private static ScopedTransactionExecutor scopedTx;
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @BeforeAll
    static void setup() {
        adminPool = new HikariDataSource();
        adminPool.setJdbcUrl(POSTGRES.getJdbcUrl());
        adminPool.setUsername(POSTGRES.getUsername());
        adminPool.setPassword(POSTGRES.getPassword());
        JdbcClient adminClient = JdbcClient.create(adminPool);

        adminClient.sql("""
                DO $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'translator_app') THEN
                        CREATE ROLE translator_app LOGIN PASSWORD 'translator_app_pass' NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS;
                    END IF;
                END
                $$;
                """).update();

        Flyway.configure()
                .dataSource(adminPool)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        adminClient.sql("CREATE ROLE warehouse_reader LOGIN PASSWORD 'fixture_pass'").update();
        adminClient.sql("CREATE ROLE second_reader LOGIN PASSWORD 'second_pass'").update();
        adminClient.sql("CREATE DATABASE warehouse").update();
        String warehouseUrl = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/warehouse";
        try (var warehouse = new HikariDataSource()) {
            warehouse.setJdbcUrl(warehouseUrl);
            warehouse.setUsername(POSTGRES.getUsername());
            warehouse.setPassword(POSTGRES.getPassword());
            JdbcClient.create(warehouse).sql("""
                    CREATE TABLE public.sample_orders (
                        order_id TEXT PRIMARY KEY, tenant_id TEXT NOT NULL,
                        status TEXT NOT NULL, order_total NUMERIC(12, 2) NOT NULL
                    );
                    GRANT SELECT ON public.sample_orders TO warehouse_reader, second_reader;
                    """).update();
        }
        adminClient.sql("""
                INSERT INTO workspaces (workspace_id, name, status) VALUES ('ws_1', 'Commerce', 'ACTIVE');
                INSERT INTO principals (principal_id, issuer, subject, principal_kind, display_name)
                    VALUES ('usr_1', 'http://localhost:8180/realms/translator', 'sub_1', 'HUMAN', 'Analyst');
                INSERT INTO feature_definitions (feature_key, description, default_enabled, emergency_disabled)
                    VALUES ('discovery.schema_sync','Discover', true,false), ('query.engine_inspection', 'Allow EXPLAIN inspection', true, false);
                INSERT INTO workspace_tenants (workspace_id, tenant_id, display_name, status) VALUES
                    ('ws_1', 'ten_1', 'Tenant 1', 'ACTIVE'),
                    ('ws_1', 'ten_2', 'Tenant 2', 'ACTIVE');
                """).update();

        appPool = new HikariDataSource();
        appPool.setJdbcUrl(POSTGRES.getJdbcUrl());
        appPool.setUsername("translator_app");
        appPool.setPassword("translator_app_pass");
        appClient = JdbcClient.create(appPool);
        scopedTx = new ScopedTransactionExecutor(appClient, new DataSourceTransactionManager(appPool));

        scopedTx.inWorkspaceScope("ws_1", false, () -> {
            appClient.sql("""
                    INSERT INTO connection_profiles (workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status)
                    VALUES ('ws_1', 'pg_local', 'POSTGRES', 'POSTGRES', ?, 'DEDICATED_CREDENTIALS', 'ACTIVE')
                    """).param(warehouseUrl).update();
            appClient.sql("""
                    INSERT INTO workspace_credentials (workspace_id, connection_id, credential_id, secret_ref)
                    VALUES ('ws_1','pg_local','metadata','local:warehouse_reader:fixture_pass')
                    """).update();
            return null;
        });
        scopedTx.inTenantScope(ctx("ten_1"), false, () -> appClient.sql("""
                INSERT INTO tenant_memberships (workspace_id,tenant_id,principal_id,role,pii_tier,status)
                VALUES ('ws_1','ten_1','usr_1','ANALYST','MASKED','ACTIVE');
                INSERT INTO connection_grants (workspace_id,tenant_id,principal_id,connection_id,operation,object_scope)
                VALUES ('ws_1','ten_1','usr_1','pg_local','DISCOVER','["public.sample_orders"]');
                """).update());
        registry = new DestinationConnectionRegistry(new ConnectionProfileRepository(appClient, scopedTx),
                appClient, scopedTx, new PostgresWarehouseDialect(), Set.of("localhost","127.0.0.1"));
    }

    @AfterAll
    static void tearDown() {
        if (registry != null) registry.close();
        if (appPool != null) {
            appPool.close();
        }
        if (adminPool != null) {
            adminPool.close();
        }
    }

    private static final String ISSUER = "http://localhost:8180/realms/translator";

    private static Jwt.Builder token() {
        return Jwt.withTokenValue("fixture").header("alg","RS256").issuer(ISSUER).subject("sub_1")
                .audience(List.of("translator")).expiresAt(Instant.now().plusSeconds(300))
                .claim("workspace_id","ws_1").claim("tenant_id","ten_1").claim("policy_revision",1L)
                .claim("roles",List.of("ANALYST","WORKSPACE_ADMIN")).claim("pii_tier","UNMASKED")
                .claim("row_scope_claims",Map.of("region",List.of("south","west")));
    }

    @Test
    void resolvesDirectoryIdentityAndChecksPolicyOnEveryRequest() {
        var resolver = new SecurityContextResolver(new PrincipalDirectory(appClient, scopedTx), ISSUER, "translator");
        var member = resolver.fromJwt(token().build());
        assertThat(member.principalId()).isEqualTo("usr_1");
        assertThat(member.roles()).containsExactly("ANALYST");
        assertThat(member.piiTier()).isEqualTo(PiiTier.MASKED);
        assertThat(member.rowScopeClaims()).containsEntry("region", List.of("south","west"));
        for (Jwt invalid : List.of(token().issuer("https://other.invalid").build(),
                token().audience(List.of("other")).build(), token().expiresAt(Instant.now().minusSeconds(2)).build(),
                token().claim("row_scope_claims", Map.of("region", 5)).build())) {
            assertThatThrownBy(() -> resolver.fromJwt(invalid)).isInstanceOf(ResponseStatusException.class);
        }
        assertThatThrownBy(() -> resolver.fromJwt(token().claim("policy_revision",2L).build()))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> resolver.fromJwt(token().claim("workspace_id","ws_other").build()))
                .isInstanceOf(AccessDeniedException.class);
        scopedTx.inTenantScope(member, false, () -> appClient.sql("""
                UPDATE tenant_memberships SET status='REVOKED' WHERE principal_id='usr_1'
                """).update());
        try {
            assertThatThrownBy(() -> resolver.fromJwt(token().build())).isInstanceOf(AccessDeniedException.class);
        } finally {
            scopedTx.inTenantScope(member, false, () -> appClient.sql("""
                    UPDATE tenant_memberships SET status='ACTIVE' WHERE principal_id='usr_1'
                    """).update());
        }
    }

    @Test
    void checksAdminGrantsBeforeDiscoveryAndSelectsOnlyTheAuthorizedWarehouse() {
        var actor = ctx("ten_1");
        var admin = JdbcClient.create(adminPool);
        admin.sql("CREATE DATABASE alternate").update();
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/alternate";
        try (var ds = new HikariDataSource()) {
            ds.setJdbcUrl(url);
            ds.setUsername(POSTGRES.getUsername());
            ds.setPassword(POSTGRES.getPassword());
            JdbcClient.create(ds).sql("""
                    CREATE TABLE sample_orders (alternate_key int);
                    CREATE TABLE unrelated (id int);
                    GRANT SELECT ON sample_orders,unrelated TO warehouse_reader;
                    """).update();
        }
        scopedTx.inWorkspaceScope("ws_1", false, () -> {
            appClient.sql("""
                    INSERT INTO connection_profiles(workspace_id,connection_id,engine,dialect,endpoint_uri,sharing_policy,status)
                    VALUES ('ws_1','alternate','POSTGRES','POSTGRES',?,'DEDICATED_CREDENTIALS','ACTIVE')
                    """).param(url).update();
            appClient.sql("""
                    INSERT INTO workspace_credentials(workspace_id,connection_id,credential_id,secret_ref)
                    VALUES ('ws_1','alternate','reader','local:warehouse_reader:fixture_pass');
                    INSERT INTO workspace_memberships(workspace_id,principal_id,role,status)
                    VALUES ('ws_1','usr_1','WORKSPACE_ADMIN','ACTIVE')
                    """).update();
            return null;
        });
        var resolver = new SecurityContextResolver(new PrincipalDirectory(appClient, scopedTx), ISSUER, "translator");
        var controller = new GrantController(resolver, new AccessLedger(appClient, scopedTx), scopedTx, appClient,
                new PostgresWarehouseDialect());
        var adminToken = new JwtAuthenticationToken(token().build(), List.of());
        var scope = new GrantController.Grant(List.of("public.sample_orders"));
        try {
            assertThatThrownBy(() -> registry.discover(actor, "alternate", "public")).isInstanceOf(AccessDeniedException.class);
            controller.replace("ws_1", "alternate", "usr_1", GrantController.Operation.DISCOVER, scope, adminToken);
            var tables = registry.discover(actor, "alternate", "public").tables();
            assertThat(tables).hasSize(1);
            assertThat(tables.getFirst().columns().getFirst().name()).isEqualTo("alternate_key");
            assertThat(registry.discover(actor, "pg_local", "public").tables().getFirst().columns())
                    .extracting("name").contains("order_total").doesNotContain("alternate_key");
            var repo = new CatalogAuthoringRepository(appClient,scopedTx,new SemanticCompilerService(MAPPER),MAPPER);
            var sync = new CatalogSyncService(registry,repo,appClient,scopedTx,MAPPER);
            var other = sync.syncSchema(actor,"alternate","public");
            var local = sync.syncSchema(actor,"pg_local","public");
            assertThat(other.observationIds()).doesNotContainAnyElementsOf(local.observationIds());
            assertThat(scopedTx.inTenantScope(actor,true, () -> appClient.sql("""
                    SELECT count(*) FROM latest_observations WHERE fqn='public.sample_orders'
                    """).query(Integer.class).single())).isEqualTo(2);
            assertThat(scopedTx.inTenantScope(ctx("ten_2"),true, () -> appClient.sql(
                    "SELECT count(*) FROM latest_observations").query(Integer.class).single())).isZero();
            assertThatThrownBy(() -> registry.authorize(actor,"alternate",false)).isInstanceOf(AccessDeniedException.class);
            scopedTx.inTenantScope(actor, false, () -> appClient.sql("""
                    INSERT INTO tenant_credentials(workspace_id,tenant_id,connection_id,credential_id,secret_ref)
                    VALUES ('ws_1','ten_1','alternate','reader','local:warehouse_reader:fixture_pass')
                    """).update());
            var alternate = tenantConnector(registry, actor, "alternate");
            assertThat(alternate.dryRunExplain("SELECT alternate_key FROM public.sample_orders").valid()).isTrue();
            assertThat(alternate.dryRunExplain("SELECT order_total FROM public.sample_orders").valid()).isFalse();
            controller.replace("ws_1","alternate","usr_1",GrantController.Operation.DISCOVER,
                    new GrantController.Grant(List.of()),adminToken);
            assertThatThrownBy(() -> registry.discover(actor,"alternate","public")).isInstanceOf(AccessDeniedException.class);
            var decisions = scopedTx.inTenantScope(actor, true, () -> appClient.sql("""
                    SELECT decision FROM tenant_audit_events WHERE action='DISCOVER' AND resource_id='alternate'
                    """).query(String.class).list());
            assertThat(decisions).contains("ALLOW","DENY");
        } finally {
            scopedTx.inWorkspaceScope("ws_1", false, () ->
                    appClient.sql("DELETE FROM workspace_memberships WHERE principal_id='usr_1'").update());
        }
        assertThatThrownBy(() -> controller.replace("ws_1","alternate","usr_1", GrantController.Operation.DISCOVER,
                scope, adminToken)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void documentGrantsAreCheckedBeforeRankingAndCanBeRevoked() {
        var user = ctx("ten_1");
        var service = new DocumentIngestionService(appClient, scopedTx);
        var search = new HybridRagService(appClient, scopedTx);
        service.ingestWorkspaceDocument("ws_1","usr_1","terms","Shared","text/plain","brandforecast");
        service.ingestTenantDocument(user,"terms","Private","text/plain","brandforecast");
        assertThat(search.searchScoped(user,"brandforecast",10)).hasSize(2);
        scopedTx.inTenantScope(user, false, () ->
                appClient.sql("DELETE FROM tenant_document_grants WHERE document_id='terms'").update());
        assertThat(search.searchScoped(user,"brandforecast",10)).extracting("scopeKind").containsExactly("WORKSPACE_DOC");
        scopedTx.inWorkspaceScope("ws_1", false, () ->
                appClient.sql("DELETE FROM workspace_document_grants WHERE document_id='terms'").update());
        assertThat(search.searchScoped(user,"brandforecast",10)).isEmpty();
    }

    @Test
    void enforcesEndpointPolicyAndTenantLimits() {
        var remote = new DestinationConnectionRegistry(new ConnectionProfileRepository(appClient, scopedTx),
                appClient, scopedTx, new PostgresWarehouseDialect(), Set.of("warehouse.example"));
        try (remote) {
            remote.validateEndpoint("jdbc:postgresql://warehouse.example/db?sslmode=verify-full");
            for (String url : List.of("jdbc:postgresql://warehouse.example/db",
                    "jdbc:postgresql://wrong.example/db?sslmode=verify-full", "jdbc:postgresql://warehouse.example/db?options=custom")) {
                assertThatThrownBy(() -> remote.validateEndpoint(url)).isInstanceOf(AccessDeniedException.class);
            }
        }
        var tenant = ctx("ten_2");
        scopedTx.inTenantScope(tenant,false, () -> appClient.sql("""
                INSERT INTO tenant_quotas(workspace_id,tenant_id,window_key,request_count)
                SELECT 'ws_1','ten_2','access:' || (floor(extract(epoch from now())/60)::bigint+n),600
                FROM generate_series(0,1) n
                ON CONFLICT(workspace_id,tenant_id,window_key) DO UPDATE SET request_count=600
                """).update());
        try {
            assertThatThrownBy(() -> registry.discover(tenant,"pg_local","public"))
                    .isInstanceOf(AccessDeniedException.class).hasMessageContaining("limit");
        } finally {
            scopedTx.inTenantScope(tenant,false, () -> appClient.sql("DELETE FROM tenant_quotas WHERE window_key LIKE 'access:%'").update());
        }
    }

    @Test
    void endToEndSyncCompileRagAndQueryGeneration() {
        PostgresWarehouseDialect dialect = new PostgresWarehouseDialect();
        SemanticCompilerService compiler = new SemanticCompilerService(MAPPER);
        CatalogAuthoringRepository authoringRepo = new CatalogAuthoringRepository(appClient, scopedTx, compiler, MAPPER);
        CatalogSyncService syncService = new CatalogSyncService(registry, authoringRepo, appClient, scopedTx, MAPPER);

        // 1. Sync sample_orders and attach DIRECT_COLUMN RLS policy
        SyncSummary sync = syncService.syncSchema(ctx("ten_1"), "pg_local", "public");
        assertThat(sync.observationIds()).hasSize(1);
        assertThat(sync.coverage()).isEqualTo("FULL");
        assertThat(authoringRepo.documents("ws_1",null,null)).isEmpty();
        var synced = CatalogSyncService.mergeWithHumanOverlays("src_public_sample_orders", "orders", sync.tables().getFirst(),null);
        assertThat(synced.fields()).allMatch(f -> f.accessPolicy()==AccessPolicy.FORBIDDEN);
        var reviewed = synced.fields().stream().map(f -> new FieldSpec(f.name(),f.nativeType(),f.logicalType(),f.nullable(),
                f.primaryKey(), f.name().equals("tenant_id") ? AccessPolicy.FILTER_ONLY : AccessPolicy.PUBLIC, f.displayLabel())).toList();
        DataSourceSpec withRls = new DataSourceSpec(
                synced.id(), synced.fqn(), synced.objectKind(), reviewed,
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null, null, false,
                        List.of(new ClaimBinding("statuses", "status", "STRING"))),
                null, synced.partitionFields(), synced.eventTimeField()
        );
        approve(authoringRepo, "ws_1", DocKind.WORKSPACE_POLICY, "policy_default",
                new WorkspacePolicySpec("POSTGRES", true, 100, 1000), "usr_1");
        approve(authoringRepo, "ws_1", DocKind.DATA_SOURCE, withRls.id(), withRls, "usr_1");

        CompilationResult compiled = authoringRepo.publishSnapshot("ws_1",authoringRepo.head("ws_1").version());
        assertThat(compiled.success()).isTrue();

        // 2. Verify private tenant RAG isolation
        DocumentIngestionService ingest = new DocumentIngestionService(appClient, scopedTx);
        HybridRagService rag = new HybridRagService(appClient, scopedTx);
        RequestSecurityContext ten1 = ctx("ten_1");
        RequestSecurityContext ten2 = ctx("ten_2");

        ingest.ingestWorkspaceDocument("ws_1", "usr_1", "doc_shared", "Order Definition", "text/markdown",
                "sample_orders stores gross revenue per order status.");
        ingest.ingestTenantDocument(ten1, "doc_t1", "Tenant 1 Secret Metric", "text/markdown",
                "ten1_secret_kpi equals order_total for VIP customers.");

        List<RetrievedHit> t1Hits = rag.searchScoped(ten1, "ten1_secret_kpi", 5);
        List<RetrievedHit> t2Hits = rag.searchScoped(ten2, "ten1_secret_kpi", 5);
        assertThat(t1Hits).isNotEmpty();
        assertThat(t2Hits).isEmpty();

        // 3. Compile QueryContract with live EXPLAIN inspection
        QueryGenerationService qgs = new QueryGenerationService(
                authoringRepo,
                new PostgresQueryCompiler(dialect),
                new FeatureFlagService(appClient, scopedTx),
                registry,
                appClient,
                scopedTx,
                MAPPER, org.mockito.Mockito.mock(com.translator.query.NaturalLanguageQueryService.class)
        );
        var intent = new StructuredQueryIntent("src_public_sample_orders", List.of(), List.of(
                new SelectItem(null, "status", AggregateOp.NONE, "status"),
                new SelectItem(null, "order_total", AggregateOp.SUM, "total_sales")
        ), List.of(), List.of("status"), List.of(), 50);
        assertThatThrownBy(() -> qgs.generate(ten1, "pg_local", intent, false))
                .isInstanceOf(AccessDeniedException.class);
        scopedTx.inTenantScope(ten1, false, () -> {
            appClient.sql("""
                    INSERT INTO tenant_memberships (workspace_id, tenant_id, principal_id, role, pii_tier, status)
                    VALUES ('ws_1','ten_1','usr_1','ANALYST','MASKED','ACTIVE') ON CONFLICT DO NOTHING;
                    INSERT INTO connection_grants (workspace_id, tenant_id, principal_id, connection_id, operation, object_scope)
                    VALUES ('ws_1','ten_1','usr_1','pg_local','GENERATE','["src_public_sample_orders"]');
                    """).update();
            return null;
        });
        assertThatThrownBy(() -> qgs.generate(ten1, "pg_local", intent, false))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(syncService.bind(ten1,"pg_local",new CatalogSyncService.BindingRequest(0,
                compiled.catalog().catalogRevision(),Map.of(withRls.id(),"public.sample_orders")))).isOne();
        assertThat(qgs.generate(ten1, "pg_local", intent, false).status()).isEqualTo(QueryStatus.READY);
        assertThatThrownBy(() -> qgs.generate(ten2, "pg_local", intent, false))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> qgs.generate(ten1, "pg_local", intent, true))
                .isInstanceOf(AccessDeniedException.class);
        scopedTx.inTenantScope(ten1, false, () -> {
            appClient.sql("""
                    INSERT INTO connection_grants (workspace_id, tenant_id, principal_id, connection_id, operation, object_scope)
                    VALUES ('ws_1','ten_1','usr_1','pg_local','INSPECT','["src_public_sample_orders"]');
                    INSERT INTO tenant_credentials (workspace_id, tenant_id, connection_id, credential_id, secret_ref)
                    VALUES ('ws_1','ten_1','pg_local','inspection','local:warehouse_reader:fixture_pass');
                    """).update();
            return null;
        });
        QueryArtifact artifact = qgs.generate(ten1, "pg_local", intent, true);
        assertThat(artifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(artifact.checks()).containsEntry("ENGINE_INSPECTION", CheckStatus.PASS);
        assertThat(artifact.reservedSecurityParameters()).contains("sys_claim_1", "sys_claim_2");
        assertThat(MAPPER.writeValueAsString(artifact)).contains("\"schemaVersion\":2").doesNotContain("paid", "sent");
        var unsupported = qgs.generate(ten1, "pg_local", new StructuredQueryIntent(intent.primarySourceId(), null,
                List.of(new SelectItem(null, "status", AggregateOp.SUM, null)), null, null, null, null), true);
        assertThat(unsupported.status()).isEqualTo(QueryStatus.UNSUPPORTED);
        assertThat(unsupported.checks()).containsEntry("ENGINE_INSPECTION", CheckStatus.NOT_PERFORMED);
        scopedTx.inTenantScope(ten1, false, () -> appClient.sql("""
                INSERT INTO tenant_features(workspace_id,tenant_id,feature_key,enabled)
                VALUES ('ws_1','ten_1','query.engine_inspection',false)
                """).update());
        var unavailable = qgs.generate(ten1, "pg_local", intent, true);
        assertThat(unavailable.status()).isEqualTo(QueryStatus.INSPECTION_UNAVAILABLE);
        assertThat(unavailable.queryText()).isNull();
        assertThat(unavailable.citations()).isEmpty();
        scopedTx.inTenantScope(ten1, false, () -> appClient.sql(
                "DELETE FROM tenant_features WHERE feature_key='query.engine_inspection'").update());
        for (var response : List.of(artifact, unsupported, unavailable)) {
            var stored = scopedTx.inTenantScope(ten1, true, () -> appClient.sql("""
                    SELECT status, reason, query_text, schema_version, operator_version, context_hash,
                           contract_json->'intent'->>'primarySourceId' AS source
                    FROM query_artifacts JOIN query_contracts USING(workspace_id, tenant_id, contract_id)
                    JOIN request_scopes USING(workspace_id, tenant_id, scope_id)
                    WHERE artifact_id=?
                    """).param(response.artifactId()).query().singleRow());
            assertThat(stored).containsEntry("status", response.status().name()).containsEntry("reason", response.reason())
                    .containsEntry("query_text", response.queryText()).containsEntry("schema_version", 2)
                    .containsEntry("operator_version", "postgres-v2");
            assertThat(stored.get("context_hash").toString()).matches("[a-f0-9]{64}");
            if (response == artifact) assertThat(stored).containsEntry("source", intent.primarySourceId());
        }
        scopedTx.inTenantScope(ten1, false, () ->
                appClient.sql("DELETE FROM connection_grants WHERE connection_id='pg_local' AND operation='DISCOVER'").update());
        assertThatThrownBy(() -> registry.discover(ten1, "pg_local", "public")).isInstanceOf(AccessDeniedException.class);
        scopedTx.inTenantScope(ten1, false, () -> appClient.sql("""
                INSERT INTO connection_grants(workspace_id,tenant_id,principal_id,connection_id,operation,object_scope)
                VALUES ('ws_1','ten_1','usr_1','pg_local','DISCOVER','["public.sample_orders"]')
                """).update());
        observe(appClient, scopedTx, ctx("ten_1"), "pg_local", "changed", "public.sample_orders");
        assertThatThrownBy(() -> qgs.generate(ten1, "pg_local", intent, false)).isInstanceOf(AccessDeniedException.class);
        observe(appClient, scopedTx, ctx("ten_1"), "pg_local", "fixture", "tenant_schema.orders");
        bind(ten1, 2, "ACTIVE", "tenant_schema.orders");
        assertThat(qgs.generate(ten1, "pg_local", intent, false).queryText())
                .contains("\"tenant_schema\".\"orders\"");
        var invalid = qgs.generate(ten1, "pg_local", intent, true);
        assertThat(invalid.status()).isEqualTo(QueryStatus.VALIDATION_FAILED);
        assertThat(invalid.reason()).isEqualTo("INVALID_PLAN");
        assertThat(invalid.queryText()).isNull();
        assertThat(invalid.checks()).containsEntry("ENGINE_INSPECTION", CheckStatus.FAIL);
        assertThat(scopedTx.inTenantScope(ten1, true, () -> appClient.sql("""
                SELECT status FROM query_artifacts WHERE artifact_id=? AND query_text IS NULL
                """).param(invalid.artifactId()).query(String.class).single())).isEqualTo("VALIDATION_FAILED");
        bind(ten1, 3, "REVOKED", "tenant_schema.orders");
        assertThatThrownBy(() -> qgs.generate(ten1, "pg_local", intent, false))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void refreshesPrincipalScopeAndProfileWithoutFallingBackToOlderBindings() {
        var first = ctx("ten_1");
        var second = new RequestSecurityContext("ws_1", "ten_1", "usr_2", first.roles(), Map.of(), false,
                PiiTier.MASKED, "req_2", 1L, first.expiresAt());
        JdbcClient.create(adminPool).sql("""
                INSERT INTO principals (principal_id, issuer, subject, principal_kind, display_name)
                VALUES ('usr_2', 'http://localhost:8180/realms/translator', 'sub_2', 'HUMAN', 'Viewer');
                INSERT INTO connection_profiles (workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status)
                VALUES ('ws_1','restricted','POSTGRES','POSTGRES','jdbc:postgresql://localhost:1/offline','DEDICATED_CREDENTIALS','ACTIVE');
                INSERT INTO tenant_memberships (workspace_id, tenant_id, principal_id, role, pii_tier, status) VALUES
                    ('ws_1','ten_1','usr_1','ANALYST','MASKED','ACTIVE'),
                    ('ws_1','ten_1','usr_2','ANALYST','MASKED','ACTIVE')
                ON CONFLICT DO NOTHING;
                INSERT INTO connection_grants (workspace_id, tenant_id, principal_id, connection_id, operation, object_scope) VALUES
                    ('ws_1','ten_1','usr_1','restricted','GENERATE','["orders"]'),
                    ('ws_1','ten_1','usr_2','restricted','GENERATE','["buyers"]');
                INSERT INTO customer_connection_bindings
                    (workspace_id, tenant_id, connection_id, schema_fingerprint, table_mappings, status)
                VALUES ('ws_1','ten_1','restricted','fixture','{"orders":"shop.orders","buyers":"shop.buyers"}','ACTIVE');
                """).update();
        observe(appClient, scopedTx, ctx("ten_1"), "restricted", "fixture", "shop.orders", "shop.buyers");
        assertThat(registry.authorize(first, "restricted", false).mappings()).containsExactlyEntriesOf(Map.of("orders", "shop.orders"));
        scopedTx.inTenantScope(first, false, () -> appClient.sql("""
                INSERT INTO tenant_features(workspace_id,tenant_id,feature_key,enabled)
                VALUES ('ws_1','ten_1','connector.postgres',false)
                """).update());
        try {
            assertThatThrownBy(() -> registry.authorize(first, "restricted", false)).isInstanceOf(AccessDeniedException.class);
        } finally {
            scopedTx.inTenantScope(first, false, () ->
                    appClient.sql("DELETE FROM tenant_features WHERE feature_key='connector.postgres'").update());
        }
        assertThat(registry.authorize(second, "restricted", false).mappings()).containsExactlyEntriesOf(Map.of("buyers", "shop.buyers"));
        var elevated = new RequestSecurityContext("ws_1", "ten_1", "usr_2", second.roles(), Map.of(), false,
                PiiTier.UNMASKED, "req_raw", 1L, second.expiresAt());
        scopedTx.inTenantScope(second, false, () -> appClient.sql("""
                UPDATE tenant_memberships SET pii_tier='UNMASKED' WHERE principal_id='usr_2'
                """).update());
        assertThat(registry.authorize(elevated, "restricted", false).unmasked()).isEmpty();
        scopedTx.inTenantScope(second, false, () -> appClient.sql("""
                INSERT INTO connection_grants(workspace_id,tenant_id,principal_id,connection_id,operation,object_scope)
                VALUES ('ws_1','ten_1','usr_2','restricted','UNMASK','["buyers"]')
                """).update());
        assertThat(registry.authorize(elevated, "restricted", false).unmasked()).containsExactly("buyers");
        assertThat(registry.authorize(second, "restricted", false).unmasked()).isEmpty();
        scopedTx.inTenantScope(second, false, () -> appClient.sql("""
                DELETE FROM connection_grants WHERE connection_id='restricted' AND principal_id='usr_2'
                """).update());
        assertThatThrownBy(() -> registry.authorize(second, "restricted", false))
                .isInstanceOf(AccessDeniedException.class);
        scopedTx.inWorkspaceScope("ws_1", false, () ->
                appClient.sql("UPDATE connection_profiles SET status='DISABLED' WHERE connection_id='restricted'").update());
        assertThatThrownBy(() -> registry.authorize(first, "restricted", false))
                .isInstanceOf(AccessDeniedException.class);
        scopedTx.inWorkspaceScope("ws_1", false, () ->
                appClient.sql("UPDATE connection_profiles SET status='ACTIVE' WHERE connection_id='restricted'").update());
        assertThat(registry.authorize(first, "restricted", false).mappings()).hasSize(1);
        scopedTx.inTenantScope(first, false, () -> appClient.sql("""
                INSERT INTO customer_connection_bindings
                    (workspace_id, tenant_id, connection_id, binding_version, schema_fingerprint, table_mappings, status)
                VALUES ('ws_1','ten_1','restricted',2,'drift','{"orders":"shop.orders"}','DRIFTED')
                """).update());
        assertThatThrownBy(() -> registry.authorize(first, "restricted", false))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void rotatesCredentialsAndRefusesDisabledTenantFallback() throws Exception {
        var tenant = ctx("ten_1");
        scopedTx.inWorkspaceScope("ws_1", false, () -> {
            appClient.sql("""
                    INSERT INTO connection_profiles (workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status)
                    SELECT workspace_id,'shared',engine,dialect,endpoint_uri,'SHARED_LOGICAL',status
                    FROM connection_profiles WHERE connection_id='pg_local';
                    INSERT INTO workspace_credentials (workspace_id, connection_id, credential_id, secret_ref)
                    VALUES ('ws_1','shared','metadata','local:warehouse_reader:fixture_pass');
                    """).update();
            return null;
        });
        assertThatThrownBy(() -> tenantConnector(registry, tenant, "shared")).isInstanceOf(AccessDeniedException.class);
        scopedTx.inWorkspaceScope("ws_1", false, () ->
                appClient.sql("UPDATE workspace_credentials SET dedicated_only=false WHERE connection_id='shared'").update());
        var shared = tenantConnector(registry, tenant, "shared");
        assertThat(shared.introspectSchema("public")).hasSize(1);
        scopedTx.inTenantScope(tenant, false, () -> appClient.sql("""
                INSERT INTO tenant_credentials (workspace_id, tenant_id, connection_id, credential_id, secret_ref)
                VALUES ('ws_1','ten_1','shared','dedicated','local:warehouse_reader:fixture_pass')
                """).update());
        var dedicated = tenantConnector(registry, tenant, "shared");
        assertThat(dedicated).isNotSameAs(shared);
        assertThat(shared.dryRunExplain("SELECT 1").valid()).isFalse();
        scopedTx.inTenantScope(tenant, false, () ->
                appClient.sql("UPDATE tenant_credentials SET rotation_version=2 WHERE connection_id='shared'").update());
        var rotated = tenantConnector(registry, tenant, "shared");
        assertThat(rotated).isNotSameAs(dedicated);
        scopedTx.inTenantScope(tenant, false, () ->
                appClient.sql("UPDATE tenant_credentials SET rotation_version=3 WHERE connection_id='shared'").update());
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var requests = java.util.stream.IntStream.range(0, 12)
                    .mapToObj(i -> workers.submit(() -> tenantConnector(registry, tenant, "shared"))).toList();
            var replacement = requests.getFirst().get(10, java.util.concurrent.TimeUnit.SECONDS);
            for (var request : requests) assertThat(request.get()).isSameAs(replacement);
            assertThat(rotated.dryRunExplain("SELECT 1").valid()).isFalse();
            rotated = replacement;
        }
        assertThat(rotated.dryRunExplain("SELECT 1").valid()).isTrue();
        scopedTx.inTenantScope(tenant, false, () ->
                appClient.sql("UPDATE tenant_credentials SET enabled=false WHERE connection_id='shared'").update());
        assertThatThrownBy(() -> tenantConnector(registry, tenant, "shared")).isInstanceOf(AccessDeniedException.class);
        assertThat(rotated.dryRunExplain("SELECT 1").valid()).isFalse();
        scopedTx.inTenantScope(ctx("ten_2"),false, () -> appClient.sql("""
                INSERT INTO tenant_credentials(workspace_id,tenant_id,connection_id,credential_id,secret_ref)
                VALUES ('ws_1','ten_2','shared','other','local:second_reader:second_pass')
                """).update());
        var other = tenantConnector(registry, ctx("ten_2"), "shared");
        assertThat(other.dryRunExplain("SELECT order_total FROM sample_orders").valid()).isTrue();
        assertThatThrownBy(() -> tenantConnector(registry, tenant, "shared")).isInstanceOf(AccessDeniedException.class);
    }

    private static void bind(RequestSecurityContext ctx, int version, String status, String table) {
        scopedTx.inTenantScope(ctx, false, () -> {
            appClient.sql("""
                    INSERT INTO customer_connection_bindings
                        (workspace_id, tenant_id, connection_id, binding_version, schema_fingerprint, table_mappings, status, object_hashes, catalog_revision)
                    SELECT 'ws_1','ten_1','pg_local',?,'fixture',jsonb_build_object('src_public_sample_orders', ?::text),?,
                        '{"src_public_sample_orders":"fixture"}',active_revision FROM valid_catalog_head
                    """).param(version).param(table).param(status).update();
            return null;
        });
    }

    @Test
    void secondOrderIncreasesSalesButCannotDoubleCustomerCredit() {
        var tenant = ctx("ten_1");
        var compiler = new PostgresQueryCompiler(new PostgresWarehouseDialect());
        var orders = grainSource("orders", "amount");
        var customers = grainSource("customers", "credit");
        var catalog = new CompiledCatalog("ws_1", "grain", new WorkspacePolicySpec("POSTGRES", true, 10, 100),
                Map.of("orders", orders, "customers", customers),
                List.of(new AcceptedRelationship("buyer", "orders", "customers", "INNER",
                        "customer_id", "customer_id", Cardinality.MANY_TO_ONE)));
        var tables = Map.of("orders", "pg_temp.orders", "customers", "pg_temp.customers");
        var unsafe = new StructuredQueryIntent("orders", List.of("buyer"),
                List.of(new SelectItem("customers", "credit", AggregateOp.SUM, "total")),
                List.of(), List.of(), List.of(), 10);
        var rejected = compiler.compile(tenant, catalog, "pg_local", "scope", unsafe, tables).artifact();
        assertThat(rejected.status()).isEqualTo(QueryStatus.UNSUPPORTED);
        assertThat(rejected.queryText()).isNull();

        var safe = new StructuredQueryIntent("orders", List.of("buyer"), List.of(
                // Alias intentionally collides with the input amount column.
                new SelectItem("customers", "customer_id", AggregateOp.NONE, "amount"),
                new SelectItem("orders", "amount", AggregateOp.SUM, "sales"),
                new SelectItem("customers", "credit", AggregateOp.MAX, "max_credit")),
                List.of(), List.of("amount"), List.of(), 10);
        var query = compiler.compile(tenant, catalog, "pg_local", "scope", safe, tables).artifact();
        assertThat(query.status()).isEqualTo(QueryStatus.READY);
        scopedTx.inTenantScope(tenant, false, () -> {
            appClient.sql("""
                    CREATE TEMP TABLE orders (tenant_id text, customer_id int, amount int) ON COMMIT DROP;
                    CREATE TEMP TABLE customers (tenant_id text, customer_id int, credit int,
                        PRIMARY KEY (tenant_id, customer_id)) ON COMMIT DROP;
                    INSERT INTO customers VALUES ('ten_1', 1, 100), ('ten_2', 1, 999);
                    INSERT INTO orders VALUES ('ten_1', 1, 10), ('ten_2', 1, 99);
                    """).update();
            for (long expected : List.of(10L, 30L)) {
                if (expected == 30L) {
                    appClient.sql("INSERT INTO orders VALUES ('ten_1', 1, 20)").update();
                }
                var result = appClient.sql(query.queryText()).param("sys_tenant_id", tenant.tenantId())
                        .query().singleRow();
                assertThat(result).containsEntry("sales", expected).containsEntry("max_credit", 100);
            }
            return null;
        });
    }

    private static DataSourceSpec grainSource(String name, String measure) {
        return new DataSourceSpec(name, "pg_temp." + name, "TABLE", List.of(
                new FieldSpec("tenant_id", "text", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id"),
                new FieldSpec("customer_id", "int", "NUMBER", false, false, AccessPolicy.PUBLIC, "customer_id"),
                new FieldSpec(measure, "int", "NUMBER", false, false, AccessPolicy.PUBLIC, measure)),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null), null, List.of(), null);
    }

    private static RequestSecurityContext ctx(String tenantId) {
        return new RequestSecurityContext(
                "ws_1", tenantId, "usr_1", Set.of("ANALYST"),
                Map.of("statuses", List.of("paid", "sent")), false, PiiTier.MASKED, "req_it", 1L, Instant.now().plusSeconds(300)
        );
    }
}
