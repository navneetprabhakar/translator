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
import com.translator.query.QueryContractModels.FilterGroup;
import com.translator.query.QueryContractModels.Logic;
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

    private static final Map<String, String> TABLES = Map.of(
            "src_orders", "analytics.public.orders", "src_order_items", "analytics.public.order_items",
            "src_customers", "analytics.public.customers");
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

        CompilationOutcome outcome = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", intent, TABLES);
        QueryArtifact artifact = outcome.artifact();

        assertThat(artifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(artifact.reservedSecurityParameters()).containsExactly("sys_tenant_id");
        assertThat(artifact.userParameters()).containsKey("p_1");
        assertThat(artifact.queryText())
                .contains("FROM \"analytics\".\"public\".\"orders\" t0")
                .contains("t0.\"tenant_id\" = :sys_tenant_id")
                .contains("t0.\"is_deleted\" = FALSE")
                .contains("t0.\"created_at\" >= :p_1")
                .contains("GROUP BY t0.\"status\"")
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
                TABLES
        );
        assertThat(filterOnlySelect.artifact().status()).isEqualTo(QueryStatus.DENIED);

        // FORBIDDEN blocked in WHERE
        CompilationOutcome forbiddenFilter = compiler.compile(
                ctx(PiiTier.UNMASKED), catalog, "pg_main", "scp_1",
                new StructuredQueryIntent("src_orders", List.of(),
                        List.of(new SelectItem("src_orders", "status", AggregateOp.NONE, "status")),
                        List.of(new FilterItem("src_orders", "internal_secret", FilterOp.EQ, "x")),
                        List.of(), List.of(), 10),
                TABLES
        );
        assertThat(forbiddenFilter.artifact().status()).isEqualTo(QueryStatus.DENIED);

        // MASKED hashes when MASKED, raw when UNMASKED
        StructuredQueryIntent emailQuery = new StructuredQueryIntent(
                "src_orders", List.of(),
                List.of(new SelectItem("src_orders", "customer_email", AggregateOp.NONE, "email")),
                List.of(), List.of(), List.of(), 10
        );
        QueryArtifact masked = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", emailQuery, TABLES).artifact();
        var mapping = Map.of("src_orders", "public.orders");
        assertThat(compiler.compileBound(ctx(PiiTier.UNMASKED), catalog, "pg_main", "scp_1", emailQuery,
                mapping, Set.of("src_customers")).artifact().queryText()).contains("sha256");
        QueryArtifact unmasked = compiler.compileBound(ctx(PiiTier.UNMASKED), catalog, "pg_main", "scp_1", emailQuery,
                mapping, Set.of("src_orders")).artifact();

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
        QueryArtifact fanOutArtifact = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", fanOut, TABLES).artifact();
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
                Map.of("src_order_items", "ten_104_schema.custom_order_items", "src_orders", TABLES.get("src_orders"))
        ).artifact();

        assertThat(safeArtifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(safeArtifact.queryText())
                .contains("FROM \"ten_104_schema\".\"custom_order_items\" t0")
                .contains("EXISTS (SELECT 1 FROM \"analytics\".\"public\".\"orders\" lk WHERE lk.\"order_id\" = t0.\"order_id\" AND lk.\"tenant_id\" = :sys_tenant_id AND lk.\"is_deleted\" = FALSE)");
    }

    @Test
    void enforcesLeftJoinOnPlacementReverseCardinalityAndGroupByCompleteness() {
        CompiledCatalog catalog = sampleCatalog();

        // 1. Reverse MANY_TO_ONE join (orders -> order_items is ONE_TO_MANY in reverse!) rejected on aggregate
        StructuredQueryIntent reverseFanOut = new StructuredQueryIntent(
                "src_orders",
                List.of("rel_items_orders_many_to_one"),
                List.of(new SelectItem("src_orders", "order_total", AggregateOp.SUM, "total_sales")),
                List.of(), List.of(), List.of(), 10
        );
        QueryArtifact reverseArtifact = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", reverseFanOut, TABLES).artifact();
        assertThat(reverseArtifact.status()).isEqualTo(QueryStatus.UNSUPPORTED);
        assertThat(reverseArtifact.checks()).containsEntry("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);

        // 2. Ungrouped non-aggregate column rejected
        StructuredQueryIntent ungrouped = new StructuredQueryIntent(
                "src_orders",
                List.of(),
                List.of(
                        new SelectItem("src_orders", "status", AggregateOp.NONE, "status"),
                        new SelectItem("src_orders", "order_total", AggregateOp.SUM, "total_sales")
                ),
                List.of(), List.of(), List.of(), 10
        );
        QueryArtifact ungroupedArtifact = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", ungrouped, TABLES).artifact();
        assertThat(ungroupedArtifact.status()).isEqualTo(QueryStatus.CLARIFICATION_REQUIRED);

        // 3. LEFT JOIN attaches right-table RLS to ON clause, preserving unmatched left rows
        CompiledCatalog leftCatalog = new CompiledCatalog(
                catalog.workspaceId(), catalog.catalogRevision(), catalog.policy(), catalog.sources(),
                List.of(new AcceptedRelationship("rel_ord_cust_left", "src_orders", "src_customers", "LEFT", "customer_id", "customer_id", Cardinality.MANY_TO_ONE))
        );
        StructuredQueryIntent leftJoin = new StructuredQueryIntent(
                "src_orders",
                List.of("rel_ord_cust_left"),
                List.of(new SelectItem("src_orders", "order_id", AggregateOp.NONE, "order_id")),
                List.of(), List.of(), List.of(), 10
        );
        QueryArtifact leftArtifact = compiler.compile(ctx(PiiTier.MASKED), leftCatalog, "pg_main", "scp_1", leftJoin, TABLES).artifact();
        assertThat(leftArtifact.status()).isEqualTo(QueryStatus.READY);
        assertThat(leftArtifact.queryText())
                .contains("LEFT JOIN \"analytics\".\"public\".\"customers\" t1 ON t0.\"customer_id\" = t1.\"customer_id\" AND t1.\"tenant_id\" = :sys_tenant_id")
                .contains("WHERE t0.\"tenant_id\" = :sys_tenant_id AND t0.\"is_deleted\" = FALSE");
    }

    @Test
    void refusesRepeatedMeasuresEvenAlongReverseAndMultiHopPaths() {
        var catalog = sampleCatalog();
        for (var op : List.of(AggregateOp.SUM, AggregateOp.AVG, AggregateOp.COUNT)) {
            var measure = new SelectItem("src_customers", "credit", op, "customer_metric");
            var orders = new SelectItem("src_orders", "order_total", AggregateOp.SUM, "sales");
            var mixed = compile(catalog, "src_orders", List.of("rel_customers_orders_1_to_many"), orders, measure);
            assertThat(mixed.status()).isEqualTo(QueryStatus.UNSUPPORTED);
            assertThat(mixed.reason()).isEqualTo("Join can repeat measure rows");
            assertThat(mixed.queryText()).isNull();
            assertThat(mixed.checks()).containsEntry("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
        }

        var path = List.of("rel_items_orders_many_to_one", "rel_customers_orders_1_to_many");
        var repeated = compile(catalog, "src_order_items", path,
                new SelectItem("src_customers", "credit", AggregateOp.SUM, "credit_total"));
        assertThat(repeated.status()).isEqualTo(QueryStatus.UNSUPPORTED);
        var safe = compile(catalog, "src_order_items", path,
                new SelectItem(null, "*", AggregateOp.COUNT, "line_count"),
                new SelectItem("src_customers", "credit", AggregateOp.MAX, "max_credit"));
        assertThat(safe.status()).isEqualTo(QueryStatus.READY);
    }

    @Test
    void propagatesRepetitionThroughOneToOneEdgesOnlyWhenParentRepeats() {
        var base = sampleCatalog();
        var customers = new AcceptedRelationship("customers", "src_orders", "src_customers",
                "INNER", "customer_id", "customer_id", Cardinality.ONE_TO_ONE);
        var catalog = new CompiledCatalog(base.workspaceId(), base.catalogRevision(), base.policy(),
                base.sources(), List.of(base.relationships().get(1), customers));
        var credit = new SelectItem("src_customers", "credit", AggregateOp.SUM, "credit_total");
        assertThat(compile(catalog, "src_order_items", List.of("rel_items_orders_many_to_one", "customers"),
                credit).status()).isEqualTo(QueryStatus.UNSUPPORTED);
        assertThat(compile(catalog, "src_orders", List.of("customers"), credit).status()).isEqualTo(QueryStatus.READY);
    }

    @Test
    void rejectsAmbiguousOutputsAndInvalidGroupingBeforeRendering() {
        var status = new SelectItem(null, "status", AggregateOp.NONE, "label");
        var total = new SelectItem(null, "order_total", AggregateOp.SUM, "sales");
        var catalog = sampleCatalog();
        assertThat(compile(catalog, "src_orders", List.of(), total, total).status())
                .isEqualTo(QueryStatus.CLARIFICATION_REQUIRED);
        for (String alias : List.of("bad alias", "a".repeat(64))) {
            var invalid = new SelectItem(null, "status", AggregateOp.NONE, alias);
            assertThat(compile(catalog, "src_orders", List.of(), invalid).status())
                    .isEqualTo(QueryStatus.CLARIFICATION_REQUIRED);
        }
        for (var intent : List.of(
                new StructuredQueryIntent("src_orders", List.of(), List.of(total),
                        List.of(), List.of("sales"), List.of(), 10),
                new StructuredQueryIntent("src_orders", List.of(), List.of(status),
                        List.of(), List.of("customer_id"), List.of(), 10),
                new StructuredQueryIntent("src_orders", List.of(), List.of(total),
                        List.of(), List.of(), List.of(new OrderItem("status", SortDirection.ASC)), 10))) {
            var result = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scope", intent, TABLES).artifact();
            assertThat(result.status()).isEqualTo(QueryStatus.CLARIFICATION_REQUIRED);
            assertThat(result.checks()).containsEntry("GRAIN_SAFETY", CheckStatus.FAIL);
            assertThat(result.queryText()).isNull();
        }
    }

    @Test
    void groupsAndOrdersByTheMaskedProjectionEvenWhenUsingItsOriginalName() {
        var intent = new StructuredQueryIntent("src_orders", List.of(),
                List.of(new SelectItem(null, "customer_email", AggregateOp.NONE, "buyer")),
                List.of(), List.of("buyer"), List.of(new OrderItem("customer_email", SortDirection.ASC)), 10);
        var result = compiler.compile(ctx(PiiTier.MASKED), sampleCatalog(), "pg_main", "scope", intent, TABLES).artifact();
        assertThat(result.queryText()).contains("GROUP BY encode(sha256(").contains("ORDER BY encode(sha256(");
    }

    @Test
    void requiresMappingsForJoinsAndImplicitLookupSources() {
        var mappings = Map.of("src_order_items", "tenant.items");
        for (List<String> joins : List.of(List.<String>of(), List.of("rel_items_orders_many_to_one"))) {
            var intent = new StructuredQueryIntent("src_order_items", joins,
                    List.of(new SelectItem(null, "line_amount", AggregateOp.SUM, "total")),
                    List.of(), List.of(), List.of(), 10);
            var artifact = compiler.compileBound(ctx(PiiTier.MASKED), sampleCatalog(), "pg_main", "scope",
                    intent, mappings, Set.of()).artifact();
            assertThat(artifact.status()).isEqualTo(QueryStatus.DENIED);
            assertThat(artifact.queryText()).isNull();
        }
    }

    @Test
    void rejectsUnsafeCatalogPredicatesAndLookupsEvenWhenWorkspaceFlagIsOff() {
        var orders = sampleCatalog().sources().get("src_orders");
        var select = new SelectItem(null, "order_id", null, null);
        for (String predicate : List.of("is_deleted = false OR true", "missing IS NULL", "lower(status) IS NULL",
                "exists (select 1 from orders)", "status = true", "internal_secret IS NOT NULL")) {
            assertThat(compile(replacePolicy(orders, orders.rlsPolicy(), predicate), orders.id(), List.of(), select).status())
                    .isEqualTo(QueryStatus.DENIED);
        }
        assertThat(compile(replacePolicy(orders, null, null), orders.id(), List.of(), select).status())
                .isEqualTo(QueryStatus.DENIED);
        var items = sampleCatalog().sources().get("src_order_items");
        for (String target : List.of("src_orders", "src_order_items")) {
            var lookup = new RlsPolicySpec(RlsMode.JOIN_LOOKUP, "tenant_id", target, "order_id", "order_id");
            assertThat(compile(replacePolicy(items, lookup, null), items.id(), List.of(), select).status())
                    .isEqualTo(QueryStatus.DENIED);
        }
        var indirect = new RlsPolicySpec(RlsMode.JOIN_LOOKUP, "tenant_id", items.id(), "order_id", "order_id");
        assertThat(compile(replacePolicy(orders, indirect, null), orders.id(), List.of(), select).status())
                .isEqualTo(QueryStatus.DENIED);
        var exempt = new RlsPolicySpec(RlsMode.EXEMPT_PUBLIC_DIM, null, null, null, null);
        assertThat(compile(replacePolicy(orders, exempt, null), orders.id(), List.of(), select).status())
                .isEqualTo(QueryStatus.DENIED);
        assertThat(compile(replacePolicy(items, exempt, null), items.id(), List.of(), select).status())
                .isEqualTo(QueryStatus.READY);
    }

    private static CompiledCatalog replacePolicy(DataSourceSpec source, RlsPolicySpec policy, String predicate) {
        var catalog = sampleCatalog();
        var sources = new java.util.HashMap<>(catalog.sources());
        sources.put(source.id(), new DataSourceSpec(source.id(), source.fqn(), source.objectKind(), source.fields(),
                policy, predicate, List.of(), null));
        return new CompiledCatalog(catalog.workspaceId(), "rev", new WorkspacePolicySpec("POSTGRES", false, 10, 100),
                sources, catalog.relationships());
    }

    @Test
    void deniesRestrictedFiltersKeysAndRawGrouping() {
        var catalog = sampleCatalog();
        var id = new SelectItem(null, "order_id", null, null);
        for (String column : List.of("tenant_id", "internal_secret", "customer_email")) {
            var filter = new FilterItem(null, column, FilterOp.EQ, "value");
            var intent = new StructuredQueryIntent("src_orders", null, List.of(id), List.of(filter), null, null, null);
            var denied = compiler.compile(ctx(PiiTier.MASKED), catalog, "pg", "scope", intent, TABLES).artifact();
            assertThat(denied.status()).isEqualTo(QueryStatus.DENIED);
            assertThat(denied.reason()).doesNotContain(column);
            var join = new AcceptedRelationship("bad", "src_orders", "src_customers", "INNER",
                    column, "customer_id", Cardinality.MANY_TO_ONE);
            var bad = new CompiledCatalog(catalog.workspaceId(), "rev", catalog.policy(), catalog.sources(), List.of(join));
            assertThat(compile(bad, "src_orders", List.of("bad"), id).status()).isEqualTo(QueryStatus.DENIED);
        }
        for (String column : List.of("tenant_id", "internal_secret")) {
            for (boolean group : List.of(true, false)) {
                var intent = new StructuredQueryIntent("src_orders", null, List.of(id), null,
                        group ? List.of(column) : null, group ? null : List.of(new OrderItem(column, null)), null);
                assertThat(compiler.compile(ctx(PiiTier.MASKED), catalog, "pg", "scope", intent, TABLES).artifact().status())
                        .isEqualTo(QueryStatus.DENIED);
            }
        }
    }

    @Test
    void boundsTreesAndListsAndRejectsRepeatedPaths() {
        var catalog = sampleCatalog();
        var id = new SelectItem(null, "order_id", null, null);
        String edge = "rel_customers_orders_1_to_many";
        assertThat(compile(catalog, "src_orders", List.of(edge, edge), id).status()).isEqualTo(QueryStatus.UNSUPPORTED);
        var leaf = new FilterItem(null, "status", FilterOp.EQ, "paid");
        var deep = new FilterGroup(Logic.AND, List.of(leaf), null);
        for (int i = 0; i < 6; i++) deep = new FilterGroup(Logic.OR, null, List.of(deep));
        for (var group : List.of(deep, new FilterGroup(Logic.AND, java.util.Collections.nCopies(64, leaf), null),
                new FilterGroup(Logic.OR, List.of(new FilterItem(null, "status", FilterOp.IN, List.of())), null),
                new FilterGroup(Logic.OR, List.of(new FilterItem(null, "status", FilterOp.IN,
                        java.util.Collections.nCopies(101, "paid"))), null))) {
            var intent = new StructuredQueryIntent("src_orders", null, List.of(id), null, null, null, null, group);
            assertThat(compiler.compile(ctx(PiiTier.MASKED), catalog, "pg", "scope", intent, TABLES).artifact().status())
                    .isEqualTo(QueryStatus.CLARIFICATION_REQUIRED);
        }
    }

    private QueryArtifact compile(CompiledCatalog catalog, String primary, List<String> joins, SelectItem... items) {
        var intent = new StructuredQueryIntent(primary, joins, List.of(items), List.of(), List.of(), List.of(), 10);
        return compiler.compile(ctx(PiiTier.MASKED), catalog, "pg_main", "scp_1", intent, TABLES).artifact();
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
                        new FieldSpec("is_deleted", "boolean", "BOOLEAN", false, false, AccessPolicy.FILTER_ONLY, "is_deleted"),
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
                        new FieldSpec("credit", "numeric", "NUMBER", false, false, AccessPolicy.PUBLIC, "credit"),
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
                new RlsPolicySpec(RlsMode.JOIN_LOOKUP, "tenant_id", "src_orders", "order_id", "order_id", null, true, List.of()),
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
