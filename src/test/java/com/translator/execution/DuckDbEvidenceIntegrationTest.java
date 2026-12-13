package com.translator.execution;

import com.translator.analysis.MetricsAnalyserService.DecompositionResult;
import com.translator.analysis.MetricsAnalyserService;
import com.translator.connector.DuckDbReadOnlyConnector.BoundedExecutionResult;
import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.connector.WarehouseConnector.DiscoveredTable;
import com.translator.connector.WarehouseConnector.ExplainResult;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.query.PostgresQueryCompiler.CompilationOutcome;
import com.translator.query.PostgresQueryCompiler;
import com.translator.query.QueryContractModels.AggregateOp;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hermetic in-process DuckDB integration test (no Docker required):
 * validates schema introspection, EXPLAIN, tenant-isolated query execution,
 * CSV formula-injection neutralization, and deterministic DECIMAL128 metric analysis.
 *
 * @author navneet.prabhakar
 */
class DuckDbEvidenceIntegrationTest {

    @Test
    void executesTenantIsolatedQueryOnDuckDbAndFeedsMetricsAnalyser() {
        try (DuckDbReadOnlyConnector duckDb = DuckDbReadOnlyConnector.inMemory()) {
            duckDb.executeFixtureDdl("""
                    CREATE TABLE main.orders (
                        order_id VARCHAR,
                        tenant_id VARCHAR,
                        period_tag VARCHAR,
                        order_total DECIMAL(12, 2),
                        is_deleted BOOLEAN
                    );
                    INSERT INTO main.orders VALUES
                        ('o1', 'ten_104', 'baseline', 100.00, FALSE),
                        ('o2', 'ten_104', 'incident', 160.00, FALSE),
                        ('o3', 'ten_999', 'incident', 9999.00, FALSE),
                        ('o4', 'ten_104', 'incident', 500.00, TRUE);
                    """);

            List<DiscoveredTable> tables = duckDb.introspectSchema("main");
            assertThat(tables).extracting(DiscoveredTable::tableName).contains("orders");

            CompiledCatalog catalog = new CompiledCatalog(
                    "ws_1", "sha256:duck1",
                    new WorkspacePolicySpec("DUCKDB", true, 100, 1000),
                    Map.of("src_orders", new DataSourceSpec(
                            "src_orders", "main.orders", "TABLE",
                            List.of(
                                    new FieldSpec("order_id", "VARCHAR", "STRING", false, true, AccessPolicy.PUBLIC, "order_id"),
                                    new FieldSpec("tenant_id", "VARCHAR", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id"),
                                    new FieldSpec("period_tag", "VARCHAR", "STRING", false, false, AccessPolicy.PUBLIC, "period_tag"),
                                    new FieldSpec("is_deleted", "boolean", "BOOLEAN", false, false, AccessPolicy.FILTER_ONLY, "is_deleted"),
                                    new FieldSpec("order_total", "DECIMAL", "NUMBER", false, false, AccessPolicy.PUBLIC, "order_total")
                            ),
                            new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                            "is_deleted = FALSE", List.of(), null
                    )),
                    List.of()
            );

            RequestSecurityContext ten104 = new RequestSecurityContext(
                    "ws_1", "ten_104", "usr_1", Set.of("ANALYST"),
                    Map.of(), false, PiiTier.MASKED, "req_duck", 1L, Instant.now().plusSeconds(300)
            );

            PostgresQueryCompiler compiler = new PostgresQueryCompiler(new com.translator.connector.PostgresWarehouseDialect());
            CompilationOutcome compiled = compiler.compile(
                    ten104, catalog, "duck_local", "scp_1",
                    new StructuredQueryIntent(
                            "src_orders", List.of(),
                            List.of(
                                    new SelectItem("src_orders", "period_tag", AggregateOp.NONE, "period_tag"),
                                    new SelectItem("src_orders", "order_total", AggregateOp.SUM, "revenue")
                            ),
                            List.of(), List.of("period_tag"), List.of(), 50
                    ),
                    Map.of("src_orders", "main.orders")
            );

            QueryArtifact artifact = compiled.artifact();
            assertThat(artifact.status()).isEqualTo(QueryStatus.READY);

            ExplainResult explain = duckDb.dryRunExplain(artifact.queryText().replace(":sys_tenant_id", "'ten_104'"));
            assertThat(explain.valid()).isTrue();

            BoundedExecutionResult exec = duckDb.executeReadOnly(
                    artifact.queryText(),
                    GovernedExecutionService.buildBoundParameters(ten104, artifact),
                    500
            );
            assertThat(exec.truncated()).isFalse();
            assertThat(exec.rows()).hasSize(2);

            BigDecimal baselineRev = extractRevenue(exec.rows(), "baseline");
            BigDecimal incidentRev = extractRevenue(exec.rows(), "incident");
            assertThat(baselineRev).isEqualByComparingTo("100.00");
            assertThat(incidentRev).isEqualByComparingTo("160.00");

            // Analyze delta deterministically with MetricsAnalyserService
            MetricsAnalyserService analyser = new MetricsAnalyserService();
            DecompositionResult decomp = analyser.decomposeAdditiveExact(
                    Map.of("revenue", BigDecimal.ONE),
                    BigDecimal.ZERO,
                    Map.of("revenue", baselineRev),
                    Map.of("revenue", incidentRev)
            );
            assertThat(decomp.movement()).isEqualByComparingTo("60.00");

            // Verify CSV export formula-injection protection
            String csv = EvidenceStoreService.renderRfc4180Csv(
                    List.of("cell"),
                    List.of(Map.of("cell", "=CMD('calc')"))
            );
            assertThat(csv).contains("'=CMD('calc')");
        }
    }

    private static BigDecimal extractRevenue(List<Map<String, Object>> rows, String period) {
        return rows.stream()
                .filter(r -> period.equals(r.get("period_tag")))
                .findFirst()
                .map(r -> new BigDecimal(String.valueOf(r.get("revenue"))))
                .orElseThrow();
    }
}
