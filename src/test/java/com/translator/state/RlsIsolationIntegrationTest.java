package com.translator.state;

import com.translator.connector.PostgresReadOnlyConnector;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.connector.WarehouseConnector.DiscoveredTable;
import com.translator.connector.WarehouseConnector.ExplainResult;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.ConnectionProfileRepository.ConnectionProfile;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pre-P1 Spike 2 integration suite: verifies V1__p1_foundation.sql Flyway migration,
 * FORCE ROW LEVEL SECURITY across pooled HikariCP connections under a non-superuser role,
 * feature-flag intersection, and PostgresReadOnlyConnector discovery/EXPLAIN.
 *
 * @author navneet.prabhakar
 */
@Testcontainers(disabledWithoutDocker = true)
class RlsIsolationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("pgvector/pgvector:pg17")
            .withDatabaseName("translator")
            .withUsername("translator_admin")
            .withPassword("translator_admin_pass");

    private static HikariDataSource adminPool;
    private static HikariDataSource appPool;
    private static JdbcClient adminClient;
    private static JdbcClient appClient;
    private static ScopedTransactionExecutor scopedTx;

    @BeforeAll
    static void initDatabase() {
        adminPool = new HikariDataSource();
        adminPool.setJdbcUrl(POSTGRES.getJdbcUrl());
        adminPool.setUsername(POSTGRES.getUsername());
        adminPool.setPassword(POSTGRES.getPassword());
        adminClient = JdbcClient.create(adminPool);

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
                INSERT INTO workspaces (workspace_id, name, status) VALUES
                    ('ws_a', 'Workspace A', 'ACTIVE'),
                    ('ws_b', 'Workspace B', 'ACTIVE');
                INSERT INTO principals (principal_id, issuer, subject, principal_kind, display_name) VALUES
                    ('usr_1', 'http://localhost:8180/realms/translator', 'sub_1', 'HUMAN', 'Alice');
                INSERT INTO feature_definitions (feature_key, description, default_enabled, emergency_disabled) VALUES
                    ('discovery.schema_sync', 'Allow metadata sync', false, false),
                    ('execution.emergency_off', 'Disabled globally', true, true);
                INSERT INTO workspace_tenants (workspace_id, tenant_id, display_name, status) VALUES
                    ('ws_a', 'ten_1', 'Tenant 1', 'ACTIVE'),
                    ('ws_a', 'ten_2', 'Tenant 2', 'ACTIVE'),
                    ('ws_b', 'ten_9', 'Tenant 9', 'ACTIVE');
                INSERT INTO workspace_features (workspace_id, feature_key, enabled) VALUES
                    ('ws_a', 'discovery.schema_sync', true),
                    ('ws_a', 'execution.emergency_off', true);
                INSERT INTO tenant_features (workspace_id, tenant_id, feature_key, enabled) VALUES
                    ('ws_a', 'ten_2', 'discovery.schema_sync', false);
                INSERT INTO tenant_quotas (workspace_id, tenant_id, window_key, active_queries) VALUES
                    ('ws_a', 'ten_1', '2026-12-04', 1),
                    ('ws_a', 'ten_2', '2026-12-04', 2),
                    ('ws_b', 'ten_9', '2026-12-04', 9);
                """).update();

        appPool = new HikariDataSource();
        appPool.setJdbcUrl(POSTGRES.getJdbcUrl());
        appPool.setUsername("translator_app");
        appPool.setPassword("translator_app_pass");
        appPool.setMaximumPoolSize(2);
        appClient = JdbcClient.create(appPool);

        scopedTx = new ScopedTransactionExecutor(appClient, new DataSourceTransactionManager(appPool));
    }

    @AfterAll
    static void closePools() {
        if (appPool != null) {
            appPool.close();
        }
        if (adminPool != null) {
            adminPool.close();
        }
    }

    @Test
    void absentContextFailsClosedUnderNonSuperuserRole() {
        List<String> rows = appClient.sql("SELECT tenant_id FROM tenant_quotas").query(String.class).list();
        assertThat(rows).isEmpty();

        assertThatThrownBy(() -> appClient.sql("""
                INSERT INTO tenant_quotas (workspace_id, tenant_id, window_key, active_queries)
                VALUES ('ws_a', 'ten_1', '2026-12-05', 0)
                """).update())
                .rootCause().isInstanceOf(java.sql.SQLException.class)
                .hasMessageContaining("row-level security policy");
    }

    @Test
    void isolatesWorkspacesAndTenantsAcrossPooledConnectionReuse() {
        RequestSecurityContext ctxA1 = ctx("ws_a", "ten_1");
        RequestSecurityContext ctxA2 = ctx("ws_a", "ten_2");
        RequestSecurityContext ctxB9 = ctx("ws_b", "ten_9");

        List<Integer> q1 = scopedTx.inTenantScope(ctxA1, true, () ->
                appClient.sql("SELECT active_queries FROM tenant_quotas").query(Integer.class).list());
        List<Integer> q2 = scopedTx.inTenantScope(ctxA2, true, () ->
                appClient.sql("SELECT active_queries FROM tenant_quotas").query(Integer.class).list());
        List<Integer> q9 = scopedTx.inTenantScope(ctxB9, true, () ->
                appClient.sql("SELECT active_queries FROM tenant_quotas").query(Integer.class).list());
        List<String> noContextAfterReuse = appClient.sql("SELECT tenant_id FROM tenant_quotas").query(String.class).list();

        assertThat(q1).containsExactly(1);
        assertThat(q2).containsExactly(2);
        assertThat(q9).containsExactly(9);
        assertThat(noContextAfterReuse).isEmpty();

        ConnectionProfileRepository repo = new ConnectionProfileRepository(appClient, scopedTx);
        repo.upsert(new ConnectionProfile("ws_a", "pg_a", "POSTGRES", "POSTGRES", "jdbc:postgresql://a", "DEDICATED_CREDENTIALS", "ACTIVE"));
        assertThat(repo.listByWorkspace("ws_a")).hasSize(1);
        assertThat(repo.listByWorkspace("ws_b")).isEmpty();
    }

    @Test
    void featureFlagsIntersectGlobalEmergencyWorkspaceAndTenantDenials() {
        FeatureFlagService flags = new FeatureFlagService(appClient, scopedTx);
        assertThat(flags.isFeatureEnabled(ctx("ws_a", "ten_1"), "discovery.schema_sync")).isTrue();
        assertThat(flags.isFeatureEnabled(ctx("ws_a", "ten_2"), "discovery.schema_sync")).isFalse();
        assertThat(flags.isFeatureEnabled(ctx("ws_a", "ten_1"), "execution.emergency_off")).isFalse();
    }

    @Test
    void postgresConnectorIntrospectsTablesAndRunsNonExecutingExplain() {
        PostgresReadOnlyConnector connector = new PostgresReadOnlyConnector(adminPool, new PostgresWarehouseDialect(), 10);
        List<DiscoveredTable> tables = connector.introspectSchema("public");
        assertThat(tables).extracting(DiscoveredTable::tableName).contains("workspaces", "tenant_quotas");

        ExplainResult ok = connector.dryRunExplain("SELECT workspace_id, status FROM workspaces");
        assertThat(ok.valid()).isTrue();
        assertThat(ok.summary()).contains("Plan");
    }

    private static RequestSecurityContext ctx(String workspaceId, String tenantId) {
        return new RequestSecurityContext(
                workspaceId, tenantId, "usr_1", Set.of("ANALYST"),
                Map.of(), false, PiiTier.MASKED, "req_test", 1L, Instant.now().plusSeconds(300)
        );
    }
}
