package com.translator.state;

import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.execution.ArtifactAccess;
import com.translator.execution.EvidenceStoreService.CsvExportResult;
import com.translator.execution.EvidenceStoreService.EvidencePageResult;
import com.translator.execution.EvidenceStoreService;
import com.translator.execution.GovernedExecutionService;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.onboarding.SemanticCompilerService;
import com.translator.query.PostgresQueryCompiler;
import com.translator.query.QueryContractModels.AggregateOp;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryGenerationService;
import com.translator.runtime.AgentAdminRepository;
import com.translator.runtime.AgentConfigCacheService;
import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.EvidencePreview;
import com.translator.runtime.AgentContracts.LlmRouteRecord;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ProviderType;
import com.translator.runtime.ConversationMemoryRepository;
import com.translator.runtime.ToolAllowlistPolicy;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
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

import static com.translator.connector.WarehouseFixture.approve;
import static com.translator.connector.WarehouseFixture.observe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Live PostgreSQL integration suite verifying V1-V4 Flyway migrations,
 * startup AgentConfigCacheService warming, and WT-isolated EvidenceStore + Conversations.
 *
 * @author navneet.prabhakar
 */
@Testcontainers(disabledWithoutDocker = true)
class P5AgentPostgresIntegrationTest {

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
    static void init() {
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

        Flyway.configure().dataSource(adminPool).locations("classpath:db/migration").load().migrate();

        adminClient.sql("""
                INSERT INTO workspaces (workspace_id, name, status) VALUES ('ws_p5', 'P5 Workspace', 'ACTIVE');
                INSERT INTO principals (principal_id, issuer, subject, principal_kind, display_name)
                    VALUES ('usr_p5', 'http://localhost:8180/realms/translator', 'sub_p5', 'HUMAN', 'P5 Analyst');
                INSERT INTO feature_definitions (feature_key, description, default_enabled, emergency_disabled)
                    VALUES ('execution.enabled', 'Enable execution', true, false);
                INSERT INTO workspace_tenants (workspace_id, tenant_id, display_name, status) VALUES
                    ('ws_p5', 'ten_1', 'Tenant 1', 'ACTIVE'),
                    ('ws_p5', 'ten_2', 'Tenant 2', 'ACTIVE');
                """).update();

        appPool = new HikariDataSource();
        appPool.setJdbcUrl(POSTGRES.getJdbcUrl());
        appPool.setUsername("translator_app");
        appPool.setPassword("translator_app_pass");
        appClient = JdbcClient.create(appPool);
        scopedTx = new ScopedTransactionExecutor(appClient, new DataSourceTransactionManager(appPool));
    }

    @AfterAll
    static void close() {
        if (appPool != null) {
            appPool.close();
        }
        if (adminPool != null) {
            adminPool.close();
        }
    }

    @Test
    void warmsCachedAgentConfigsExecutesDuckDbIntoEvidenceStoreAndIsolatesTenants() {
        AgentAdminRepository adminRepo = new AgentAdminRepository(appClient, scopedTx);
        AgentConfigCacheService cache = new AgentConfigCacheService(adminRepo, new ToolAllowlistPolicy());

        cache.upsertProvider(new ProviderConfigRecord("ws_p5", "p_anthropic", ProviderType.ANTHROPIC, "https://api.anthropic.com", true));
        int routeVer = cache.createRouteVersion(new LlmRouteRecord(
                "ws_p5", "r_orch", 1, "ORCHESTRATION", "p_anthropic", "claude-sonnet-4-5", null, 60, true
        ));
        cache.createAgentConfigVersion(new AgentConfigRecord(
                "ws_p5", AgentRole.ORCHESTRATOR, 1, "r_orch", routeVer, "Route cleanly",
                Set.of(ToolAllowlistPolicy.TOOL_PLAN_REQUEST), Set.of(ToolAllowlistPolicy.TOOL_PLAN_REQUEST), true
        ));

        cache.warmAtStartup();
        assertThat(cache.resolve("ws_p5", AgentRole.ORCHESTRATOR).route().modelId()).isEqualTo("claude-sonnet-4-5");

        // Publish minimal catalog and execute against DuckDB into PostgreSQL EvidenceStore
        scopedTx.inWorkspaceScope("ws_p5", false, () -> {
            appClient.sql("""
                    INSERT INTO connection_profiles (workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status)
                    VALUES ('ws_p5', 'offline_pg', 'POSTGRES', 'POSTGRES', 'jdbc:postgresql://localhost:1/offline', 'DEDICATED_CREDENTIALS', 'ACTIVE')
                    """).update();
            return null;
        });

        CatalogAuthoringRepository catalogRepo = new CatalogAuthoringRepository(appClient, scopedTx, new SemanticCompilerService(MAPPER), MAPPER);
        approve(catalogRepo, "ws_p5", DocKind.WORKSPACE_POLICY, "policy",
                new WorkspacePolicySpec("POSTGRES", true, 100, 1000), "usr_p5");
        approve(catalogRepo, "ws_p5", DocKind.DATA_SOURCE, "src_orders",
                new DataSourceSpec("src_orders", "main.orders", "TABLE",
                        List.of(
                                new FieldSpec("tenant_id", "VARCHAR", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id"),
                                new FieldSpec("amount", "DECIMAL", "NUMBER", false, false, AccessPolicy.PUBLIC, "amount")
                        ),
                        new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                        null, List.of(), null),
                "usr_p5");
        assertThat(catalogRepo.publishSnapshot("ws_p5",0).success()).isTrue();

        RequestSecurityContext ten1 = ctx("ten_1");
        RequestSecurityContext ten2 = ctx("ten_2");

        // Generate offline for PostgreSQL. DuckDB executes the portable fixture query only.
        scopedTx.inTenantScope(ten1, false, () -> {
            appClient.sql("""
                    INSERT INTO tenant_memberships (workspace_id, tenant_id, principal_id, role, pii_tier, status)
                    VALUES ('ws_p5','ten_1','usr_p5','ANALYST','MASKED','ACTIVE');
                    INSERT INTO connection_grants (workspace_id, tenant_id, principal_id, connection_id, operation, object_scope)
                    VALUES ('ws_p5','ten_1','usr_p5','offline_pg','GENERATE','["src_orders"]');
                    INSERT INTO customer_connection_bindings
                        (workspace_id, tenant_id, connection_id, schema_fingerprint, table_mappings, status)
                    VALUES ('ws_p5','ten_1','offline_pg','fixture','{"src_orders":"main.orders"}','ACTIVE');
                    """).update();
            return null;
        });
        observe(appClient, scopedTx, ten1, "offline_pg", "fixture", "main.orders");
        QueryGenerationService qgs = new QueryGenerationService(
                catalogRepo,
                new PostgresQueryCompiler(new PostgresWarehouseDialect()),
                new FeatureFlagService(appClient, scopedTx),
                new DestinationConnectionRegistry(new ConnectionProfileRepository(appClient, scopedTx),
                        appClient, scopedTx, new PostgresWarehouseDialect(), Set.of("localhost","127.0.0.1")),
                appClient,
                scopedTx,
                MAPPER, org.mockito.Mockito.mock(com.translator.query.NaturalLanguageQueryService.class)
        );
        QueryArtifact artifact = qgs.generate(ten1, "offline_pg", new StructuredQueryIntent(
                "src_orders", List.of(),
                List.of(new SelectItem("src_orders", "amount", AggregateOp.SUM, "total_amount")),
                List.of(), List.of(), List.of(), 10
        ), false);

        var access = new ArtifactAccess(appClient, scopedTx, new FeatureFlagService(appClient, scopedTx),
                new AccessLedger(appClient, scopedTx));
        EvidenceStoreService evidenceStore = new EvidenceStoreService(access, appClient, scopedTx, MAPPER, 500, 50, 10000, 24);
        GovernedExecutionService execService = new GovernedExecutionService(
                access, evidenceStore, appClient, scopedTx, MAPPER
        );

        try (DuckDbReadOnlyConnector duckDb = DuckDbReadOnlyConnector.inMemory()) {
            duckDb.executeFixtureDdl("CREATE TABLE main.orders (tenant_id VARCHAR, amount DECIMAL(12,2)); INSERT INTO main.orders VALUES ('ten_1', 42.50), ('ten_2', 999.00);");
            var admin=JdbcClient.create(adminPool);
            admin.sql("UPDATE feature_definitions SET emergency_disabled=true WHERE feature_key='execution.enabled'").update();
            try {
                assertThatThrownBy(() -> execService.createFetchContract(ten1,artifact,"scp_1","offline_pg",24))
                        .isInstanceOf(SecurityException.class).hasMessage("Operation disabled");
                assertThatThrownBy(() -> execService.executeDuckDb(ten1,duckDb,"missing",artifact,1))
                        .isInstanceOf(SecurityException.class).hasMessage("Operation disabled");
                assertThatThrownBy(() -> evidenceStore.storeExecutionResult(ten1,"missing","run","rev",List.of(),List.of(),false))
                        .isInstanceOf(SecurityException.class).hasMessage("Operation disabled");
                assertThatThrownBy(() -> evidenceStore.readPage(ten1,"missing",1))
                        .isInstanceOf(SecurityException.class).hasMessage("Operation disabled");
                assertThatThrownBy(() -> evidenceStore.exportCsv(ten1,"missing"))
                        .isInstanceOf(SecurityException.class).hasMessage("Operation disabled");
                assertThat(admin.sql("""
                        SELECT (SELECT count(*) FROM fetch_contracts) + (SELECT count(*) FROM execution_runs)
                             + (SELECT count(*) FROM evidence_headers)
                        """).query(Integer.class).single()).isZero();
            } finally {
                admin.sql("UPDATE feature_definitions SET emergency_disabled=false WHERE feature_key='execution.enabled'").update();
            }
            String fetchRef = execService.createFetchContract(ten1, artifact, "scp_1", "offline_pg", 24);
            assertThatThrownBy(() -> execService.executeDuckDb(ten1, duckDb, fetchRef, artifact, 100))
                    .isInstanceOf(SecurityException.class);
            scopedTx.inTenantScope(ten1, false, () -> appClient.sql("""
                    INSERT INTO connection_grants (workspace_id,tenant_id,principal_id,connection_id,operation,object_scope)
                    VALUES ('ws_p5','ten_1','usr_p5','offline_pg','EXECUTE','["src_orders"]')
                    """).update());
            EvidencePreview preview = execService.executeDuckDb(ten1, duckDb, fetchRef, artifact, 100);
            assertThat(preview.fetchedRows()).isEqualTo(1);

            EvidencePageResult page = evidenceStore.readPage(ten1, preview.evidenceId(), 1);
            assertThat(page.rows()).hasSize(1);
            scopedTx.inWorkspaceScope("ws_p5", false, () -> appClient.sql("""
                    INSERT INTO workspace_features(workspace_id,feature_key,enabled) VALUES ('ws_p5','evidence.export',true)
                    """).update());
            assertThatThrownBy(() -> evidenceStore.exportCsv(ten1, preview.evidenceId())).isInstanceOf(SecurityException.class);
            scopedTx.inTenantScope(ten1, false, () -> appClient.sql("""
                    INSERT INTO connection_grants (workspace_id,tenant_id,principal_id,connection_id,operation,object_scope)
                    VALUES ('ws_p5','ten_1','usr_p5','offline_pg','EXPORT','["src_orders"]')
                    """).update());
            CsvExportResult csv = evidenceStore.exportCsv(ten1, preview.evidenceId());
            assertThat(csv.csvContent()).contains("42.50").doesNotContain("999.00");

            // Cross-tenant EvidenceStore access denied by PostgreSQL RLS
            assertThatThrownBy(() -> evidenceStore.readPage(ten2, preview.evidenceId(), 1))
                    .isInstanceOf(SecurityException.class);
        }

        // Verify WT conversation isolation
        ConversationMemoryRepository memoryRepo = new ConversationMemoryRepository(appClient, scopedTx, MAPPER);
        String convId = memoryRepo.ensureConversation(ten1, "conv_t1", "Test");
        assertThat(memoryRepo.conversationExists(ten1, convId)).isTrue();
        assertThat(memoryRepo.conversationExists(ten2, convId)).isFalse();
    }

    private static RequestSecurityContext ctx(String tenantId) {
        return new RequestSecurityContext(
                "ws_p5", tenantId, "usr_p5", Set.of("ANALYST"),
                Map.of(), false, PiiTier.MASKED, "req_p5", 1L, Instant.now().plusSeconds(300)
        );
    }
}
