package com.translator.state;

import com.translator.connector.PostgresReadOnlyConnector;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.Cardinality;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.onboarding.CatalogSyncService;
import com.translator.onboarding.CatalogSyncService.SyncSummary;
import com.translator.onboarding.SemanticCompilerService;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.query.PostgresQueryCompiler;
import com.translator.query.QueryContractModels.AggregateOp;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryGenerationService;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.HybridRagService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end P2 + P3 PostgreSQL integration suite:
 * runs V1..V3 Flyway migrations, syncs schema, compiles snapshot, ingests isolated RAG docs,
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

        adminClient.sql("""
                CREATE TABLE public.sample_orders (
                    order_id TEXT PRIMARY KEY,
                    tenant_id TEXT NOT NULL,
                    status TEXT NOT NULL,
                    order_total NUMERIC(12, 2) NOT NULL
                );
                GRANT SELECT ON public.sample_orders TO translator_app;
                INSERT INTO workspaces (workspace_id, name, status) VALUES ('ws_1', 'Commerce', 'ACTIVE');
                INSERT INTO principals (principal_id, issuer, subject, principal_kind, display_name)
                    VALUES ('usr_1', 'http://localhost:8180/realms/translator', 'sub_1', 'HUMAN', 'Analyst');
                INSERT INTO feature_definitions (feature_key, description, default_enabled, emergency_disabled)
                    VALUES ('query.engine_inspection', 'Allow EXPLAIN inspection', true, false);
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
                    VALUES ('ws_1', 'pg_local', 'POSTGRES', 'POSTGRES', 'jdbc:postgresql://localhost:5432/translator', 'DEDICATED_CREDENTIALS', 'ACTIVE')
                    """).update();
            return null;
        });
    }

    @AfterAll
    static void tearDown() {
        if (appPool != null) {
            appPool.close();
        }
        if (adminPool != null) {
            adminPool.close();
        }
    }

    @Test
    void endToEndSyncCompileRagAndQueryGeneration() {
        PostgresWarehouseDialect dialect = new PostgresWarehouseDialect();
        PostgresReadOnlyConnector connector = new PostgresReadOnlyConnector(appClient, dialect);
        SemanticCompilerService compiler = new SemanticCompilerService(MAPPER);
        CatalogAuthoringRepository authoringRepo = new CatalogAuthoringRepository(appClient, scopedTx, compiler, MAPPER);
        CatalogSyncService syncService = new CatalogSyncService(connector, authoringRepo, appClient, scopedTx, MAPPER);

        // 1. Sync sample_orders and attach DIRECT_COLUMN RLS policy
        SyncSummary sync = syncService.syncSchema("ws_1", "pg_local", "public", "usr_1");
        assertThat(sync.sourceIds()).contains("src_public_sample_orders");

        DataSourceSpec synced = authoringRepo.findLatestDataSource("ws_1", "src_public_sample_orders").orElseThrow();
        DataSourceSpec withRls = new DataSourceSpec(
                synced.id(), synced.fqn(), synced.objectKind(), synced.fields(),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                null, synced.partitionFields(), synced.eventTimeField()
        );
        authoringRepo.saveDocumentVersion("ws_1", DocKind.WORKSPACE_POLICY, "policy_default", DocStatus.APPROVED,
                new WorkspacePolicySpec("POSTGRES", true, 100, 1000), "usr_1");
        authoringRepo.saveDocumentVersion("ws_1", DocKind.DATA_SOURCE, withRls.id(), DocStatus.APPROVED, withRls, "usr_1");

        CompilationResult compiled = authoringRepo.publishSnapshot("ws_1");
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
                connector,
                appClient,
                scopedTx,
                MAPPER
        );
        QueryArtifact artifact = qgs.generate(
                ten1,
                "pg_local",
                new StructuredQueryIntent(
                        "src_public_sample_orders",
                        List.of(),
                        List.of(
                                new SelectItem("src_public_sample_orders", "status", AggregateOp.NONE, "status"),
                                new SelectItem("src_public_sample_orders", "order_total", AggregateOp.SUM, "total_sales")
                        ),
                        List.of(),
                        List.of("status"),
                        List.of(),
                        50
                ),
                true
        );

        assertThat(artifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(artifact.checks()).containsEntry("ENGINE_INSPECTION", CheckStatus.PASS);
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
        var unsafe = new StructuredQueryIntent("orders", List.of("buyer"),
                List.of(new SelectItem("customers", "credit", AggregateOp.SUM, "total")),
                List.of(), List.of(), List.of(), 10);
        var rejected = compiler.compile(tenant, catalog, "pg_local", "scope", unsafe, Map.of()).artifact();
        assertThat(rejected.status()).isEqualTo(QueryStatus.UNSUPPORTED);
        assertThat(rejected.queryText()).isNull();

        var safe = new StructuredQueryIntent("orders", List.of("buyer"), List.of(
                // Alias intentionally collides with the input amount column.
                new SelectItem("customers", "customer_id", AggregateOp.NONE, "amount"),
                new SelectItem("orders", "amount", AggregateOp.SUM, "sales"),
                new SelectItem("customers", "credit", AggregateOp.MAX, "max_credit")),
                List.of(), List.of("amount"), List.of(), 10);
        var query = compiler.compile(tenant, catalog, "pg_local", "scope", safe, Map.of()).artifact();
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
                Map.of(), false, PiiTier.MASKED, "req_it", 1L, Instant.now().plusSeconds(300)
        );
    }
}
