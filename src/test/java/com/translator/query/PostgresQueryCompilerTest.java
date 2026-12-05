package com.translator.query;

import com.translator.connector.PostgresWarehouseDialect;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.Cardinality;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.query.PostgresQueryCompiler.CompilationOutcome;
import com.translator.query.QueryContractModels.AggregateOp;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.FilterItem;
import com.translator.query.QueryContractModels.FilterOp;
import com.translator.query.QueryContractModels.OrderItem;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.SortDirection;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author navneet.prabhakar
 */
class PostgresQueryCompilerTest {

    private final PostgresQueryCompiler compiler = new PostgresQueryCompiler(new PostgresWarehouseDialect());

    @Test
    void compilesQueryContractWithMandatoryRlsAndTypedParameters() {
        CompiledCatalog catalog = sampleCatalog();
        StructuredQueryIntent intent = new StructuredQueryIntent(
                "src_orders",
                List.of(),
                List.of(
                        new SelectItem("src_orders", "status", AggregateOp.NONE, "status"),
                        new SelectItem("src_orders", "*", AggregateOp.COUNT, "order_count"),
                        new SelectItem("src_orders", "order_total", AggregateOp.SUM, "total_sales")
                ),
                List.of(new FilterItem("src_orders", "created_at", FilterOp.GTE, "2026-11-01T00:00:00Z")),
                List.of("status"),
                List.of(new OrderItem("total_sales", SortDirection.DESC)),
                100
        );

        CompilationOutcome outcome = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", intent, Map.of());
        QueryArtifact artifact = outcome.artifact();

        assertThat(artifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(artifact.reservedSecurityParameters()).containsExactly("sys_tenant_id");
        assertThat(artifact.userParameters()).containsKey("p_1");
        assertThat(artifact.queryText())
                .contains("FROM \"analytics\".\"public\".\"orders\" t0")
                .contains("t0.\"tenant_id\" = :sys_tenant_id")
                .contains("(is_deleted = FALSE)")
                .contains("t0.\"created_at\" >= :p_1")
                .contains("GROUP BY \"status\"")
                .contains("ORDER BY \"total_sales\" DESC")
                .endsWith("LIMIT 100");
        assertThat(artifact.checks()).containsEntry("RLS_INJECTION", CheckStatus.PASS)
                .containsEntry("COLUMN_POLICY", CheckStatus.PASS)
                .containsEntry("ENGINE_INSPECTION", CheckStatus.NOT_PERFORMED);
    }

    @Test
    void enforcesColumnPoliciesAndPiiMasking() {
        CompiledCatalog catalog = sampleCatalog();

        // FILTER_ONLY blocked in SELECT
        CompilationOutcome filterOnlySelect = compiler.compile(
                ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1",
                new StructuredQueryIntent("src_orders", List.of(),
                        List.of(new SelectItem("src_orders", "tenant_id", AggregateOp.NONE, "tenant_id")),
                        List.of(), List.of(), List.of(), 10),
                Map.of()
        );
        assertThat(filterOnlySelect.artifact().status()).isEqualTo(QueryStatus.DENIED);

        // FORBIDDEN blocked in WHERE
        CompilationOutcome forbiddenFilter = compiler.compile(
                ctx(PiiTier.UNMASKED), catalog, "pg_main", "scp_1",
                new StructuredQueryIntent("src_orders", List.of(),
                        List.of(new SelectItem("src_orders", "status", AggregateOp.NONE, "status")),
                        List.of(new FilterItem("src_orders", "internal_secret", FilterOp.EQ, "x")),
                        List.of(), List.of(), 10),
                Map.of()
        );
        assertThat(forbiddenFilter.artifact().status()).isEqualTo(QueryStatus.DENIED);

        // MASKED hashes when MASKED, raw when UNMASKED
        StructuredQueryIntent emailQuery = new StructuredQueryIntent(
                "src_orders", List.of(),
                List.of(new SelectItem("src_orders", "customer_email", AggregateOp.NONE, "email")),
                List.of(), List.of(), List.of(), 10
        );
        QueryArtifact masked = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", emailQuery, Map.of()).artifact();
        QueryArtifact unmasked = compiler.compile(ctx(PiiTier.UNMASKED), catalog, "pg_main", "scp_1", emailQuery, Map.of()).artifact();

        assertThat(masked.queryText()).contains("encode(sha256(convert_to(t0.\"customer_email\"::text, 'UTF8')), 'hex')");
        assertThat(unmasked.queryText()).doesNotContain("sha256").contains("t0.\"customer_email\" AS \"email\"");
    }

    @Test
    void blocksFanOutAggregationAcrossUnknownOrToManyJoinsAndSupportsCat07Overrides() {
        CompiledCatalog catalog = sampleCatalog();

        // ONE_TO_MANY fan-out aggregation rejected
        StructuredQueryIntent fanOut = new StructuredQueryIntent(
                "src_customers",
                List.of("rel_customers_orders_1_to_many"),
                List.of(new SelectItem("src_customers", "region", AggregateOp.NONE, "region"),
                        new SelectItem("src_orders", "order_total", AggregateOp.SUM, "sales")),
                List.of(), List.of("region"), List.of(), 10
        );
        QueryArtifact fanOutArtifact = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", fanOut, Map.of()).artifact();
        assertThat(fanOutArtifact.status()).isEqualTo(QueryStatus.UNSUPPORTED);
        assertThat(fanOutArtifact.checks()).containsEntry("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);

        // MANY_TO_ONE join + JOIN_LOOKUP RLS + CAT-07 physical table override allowed
        StructuredQueryIntent safeJoin = new StructuredQueryIntent(
                "src_order_items",
                List.of("rel_items_orders_many_to_one"),
                List.of(new SelectItem("src_orders", "status", AggregateOp.NONE, "status"),
                        new SelectItem("src_order_items", "line_amount", AggregateOp.SUM, "line_sum")),
                List.of(), List.of("status"), List.of(), 10
        );
        QueryArtifact safeArtifact = compiler.compile(
                ctx(PiiTier.MASKED),
                catalog,
                "pg_main",
                "scp_1",
                safeJoin,
                Map.of("src_order_items", "ten_104_schema.custom_order_items")
        ).artifact();

        assertThat(safeArtifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(safeArtifact.queryText())
                .contains("FROM \"ten_104_schema\".\"custom_order_items\" t0")
                .contains("IN (SELECT lk.\"order_id\" FROM \"analytics\".\"public\".\"orders\" lk WHERE lk.\"tenant_id\" = :sys_tenant_id)");
    }

    private static RequestSecurityContext ctx(PiiTier tier) {
        return new RequestSecurityContext(
                "ws_commerce", "ten_104", "usr_42", Set.of("ANALYST"),
                Map.of(), false, tier, "req_1", 1L, Instant.now().plusSeconds(300)
        );
    }

    private static CompiledCatalog sampleCatalog() {
        DataSourceSpec orders = new DataSourceSpec(
                "src_orders", "analytics.public.orders", "TABLE",
                List.of(
                        new FieldSpec("order_id", "text", "STRING", false, true, AccessPolicy.PUBLIC, "order_id"),
                        new FieldSpec("tenant_id", "text", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id"),
                        new FieldSpec("customer_id", "text", "STRING", false, false, AccessPolicy.PUBLIC, "customer_id"),
                        new FieldSpec("customer_email", "text", "STRING", true, false, AccessPolicy.MASKED, "customer_email"),
                        new FieldSpec("internal_secret", "text", "STRING", true, false, AccessPolicy.FORBIDDEN, "internal_secret"),
                        new FieldSpec("order_total", "numeric", "NUMBER", false, false, AccessPolicy.PUBLIC, "order_total"),
                        new FieldSpec("status", "text", "STRING", false, false, AccessPolicy.PUBLIC, "status"),
                        new FieldSpec("created_at", "timestamptz", "TIMESTAMP", false, false, AccessPolicy.PUBLIC, "created_at")
                ),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                "is_deleted = FALSE", List.of(), "created_at"
        );
        DataSourceSpec customers = new DataSourceSpec(
                "src_customers", "analytics.public.customers", "TABLE",
                List.of(
                        new FieldSpec("customer_id", "text", "STRING", false, true, AccessPolicy.PUBLIC, "customer_id"),
                        new FieldSpec("tenant_id", "text", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id"),
                        new FieldSpec("region", "text", "STRING", false, false, AccessPolicy.PUBLIC, "region")
                ),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                null, List.of(), null
        );
        DataSourceSpec orderItems = new DataSourceSpec(
                "src_order_items", "analytics.public.order_items", "TABLE",
                List.of(
                        new FieldSpec("item_id", "text", "STRING", false, true, AccessPolicy.PUBLIC, "item_id"),
                        new FieldSpec("order_id", "text", "STRING", false, false, AccessPolicy.PUBLIC, "order_id"),
                        new FieldSpec("line_amount", "numeric", "NUMBER", false, false, AccessPolicy.PUBLIC, "line_amount")
                ),
                new RlsPolicySpec(RlsMode.JOIN_LOOKUP, "tenant_id", "src_orders", "order_id", "order_id"),
                null, List.of(), null
        );

        return new CompiledCatalog(
                "ws_commerce",
                "sha256:abc123",
                new WorkspacePolicySpec("POSTGRES", true, 100, 1000),
                Map.of("src_orders", orders, "src_customers", customers, "src_order_items", orderItems),
                List.of(
                        new AcceptedRelationship("rel_customers_orders_1_to_many", "src_customers", "src_orders", "INNER", "customer_id", "customer_id", Cardinality.ONE_TO_MANY),
                        new AcceptedRelationship("rel_items_orders_many_to_one", "src_order_items", "src_orders", "INNER", "order_id", "order_id", Cardinality.MANY_TO_ONE)
                )
        );
    }
}
