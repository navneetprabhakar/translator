package com.translator.onboarding;

import com.translator.connector.WarehouseConnector.DiscoveredColumn;
import com.translator.connector.WarehouseConnector.DiscoveredTable;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.Cardinality;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.onboarding.SemanticCompilerService.ApprovedSourceInput;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author navneet.prabhakar
 */
class SemanticCompilerServiceTest {

    private final SemanticCompilerService compiler = new SemanticCompilerService(JsonMapper.builder().build());

    @Test
    void rejectsDraftDriftedAndMissingRlsSources() {
        DataSourceSpec noRls = new DataSourceSpec(
                "src_orders", "public.orders", "TABLE",
                List.of(new FieldSpec("id", "text", "STRING", false, true, AccessPolicy.PUBLIC, "id")),
                null, null, List.of(), null
        );

        CompilationResult draftResult = compiler.compile(
                "ws_1",
                new WorkspacePolicySpec("POSTGRES", true, 100, 1000),
                List.of(new ApprovedSourceInput("src_orders", 1, DocStatus.DRAFT, false, noRls)),
                List.of()
        );
        assertThat(draftResult.success()).isFalse();
        assertThat(draftResult.errors()).anyMatch(e -> e.contains("non-APPROVED"));

        CompilationResult noRlsResult = compiler.compile(
                "ws_1",
                new WorkspacePolicySpec("POSTGRES", true, 100, 1000),
                List.of(new ApprovedSourceInput("src_orders", 1, DocStatus.APPROVED, false, noRls)),
                List.of()
        );
        assertThat(noRlsResult.success()).isFalse();
        assertThat(noRlsResult.errors()).anyMatch(e -> e.contains("requires rlsPolicy"));

        CompilationResult driftedResult = compiler.compile(
                "ws_1",
                new WorkspacePolicySpec("POSTGRES", false, 100, 1000),
                List.of(new ApprovedSourceInput("src_orders", 1, DocStatus.APPROVED, true, noRls)),
                List.of()
        );
        assertThat(driftedResult.success()).isFalse();
        assertThat(driftedResult.errors()).anyMatch(e -> e.contains("DRIFTED"));
    }

    @Test
    void producesDeterministicRevisionHashRegardlessOfInputOrder() {
        DataSourceSpec orders = new DataSourceSpec(
                "src_orders", "public.orders", "TABLE",
                List.of(
                        new FieldSpec("order_id", "text", "STRING", false, true, AccessPolicy.PUBLIC, "order_id"),
                        new FieldSpec("tenant_id", "text", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id"),
                        new FieldSpec("customer_id", "text", "STRING", false, false, AccessPolicy.PUBLIC, "customer_id")
                ),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                null, List.of(), null
        );
        DataSourceSpec customers = new DataSourceSpec(
                "src_customers", "public.customers", "TABLE",
                List.of(
                        new FieldSpec("customer_id", "text", "STRING", false, true, AccessPolicy.PUBLIC, "customer_id"),
                        new FieldSpec("tenant_id", "text", "STRING", false, false, AccessPolicy.FILTER_ONLY, "tenant_id")
                ),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                null, List.of(), null
        );
        AcceptedRelationship rel = new AcceptedRelationship(
                "rel_orders_customers", "src_orders", "src_customers", "INNER",
                "customer_id", "customer_id", Cardinality.MANY_TO_ONE
        );

        WorkspacePolicySpec policy = new WorkspacePolicySpec("POSTGRES", true, 100, 1000);
        CompilationResult first = compiler.compile(
                "ws_1", policy,
                List.of(
                        new ApprovedSourceInput("src_orders", 1, DocStatus.APPROVED, false, orders),
                        new ApprovedSourceInput("src_customers", 1, DocStatus.APPROVED, false, customers)
                ),
                List.of(rel)
        );
        CompilationResult second = compiler.compile(
                "ws_1", policy,
                List.of(
                        new ApprovedSourceInput("src_customers", 1, DocStatus.APPROVED, false, customers),
                        new ApprovedSourceInput("src_orders", 1, DocStatus.APPROVED, false, orders)
                ),
                List.of(rel)
        );

        assertThat(first.success()).isTrue();
        assertThat(second.success()).isTrue();
        assertThat(first.catalog().catalogRevision())
                .startsWith("sha256:")
                .isEqualTo(second.catalog().catalogRevision());
    }

    @Test
    void syncPreservesHumanPoliciesAndDetectsDroppedColumns() {
        DataSourceSpec existing = new DataSourceSpec(
                "src_public_orders", "public.orders", "TABLE",
                List.of(
                        new FieldSpec("tenant_id", "text", "STRING", false, false, AccessPolicy.FILTER_ONLY, "Tenant"),
                        new FieldSpec("legacy_col", "text", "STRING", true, false, AccessPolicy.PUBLIC, "legacy_col")
                ),
                new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant_id", null, null, null),
                "is_deleted = FALSE", List.of("created_date"), "created_at"
        );

        DiscoveredTable discovered = new DiscoveredTable("public", "orders", "BASE TABLE", List.of(
                new DiscoveredColumn("tenant_id", "text", false, false),
                new DiscoveredColumn("order_total", "numeric", false, false)
        ));

        DataSourceSpec merged = CatalogSyncService.mergeWithHumanOverlays(
                "src_public_orders", "public.orders", discovered, existing
        );

        assertThat(merged.rlsPolicy().tenantColumn()).isEqualTo("tenant_id");
        assertThat(merged.mandatoryPredicate()).isEqualTo("is_deleted = FALSE");
        assertThat(merged.findField("tenant_id").accessPolicy()).isEqualTo(AccessPolicy.FILTER_ONLY);
        assertThat(merged.findField("order_total").logicalType()).isEqualTo("NUMBER");
        assertThat(CatalogSyncService.hasDroppedColumns(existing, discovered)).isTrue();
    }
}
