package com.translator.query;

import java.util.List;
import java.util.Map;

/**
 * Typed Query-IR (QueryContract) and immutable QueryArtifact response models for P3.
 *
 * @author navneet.prabhakar
 */
public final class QueryContractModels {

    private QueryContractModels() {
    }

    public enum QueryStatus {
        READY, CLARIFICATION_REQUIRED, UNSUPPORTED, DENIED, VALIDATION_FAILED, INSPECTION_UNAVAILABLE
    }

    public enum CheckStatus {
        PASS, FAIL, UNSUPPORTED, NOT_PERFORMED
    }

    public enum AggregateOp {
        NONE, COUNT, SUM, MIN, MAX, AVG
    }

    public enum FilterOp {
        EQ, NEQ, GT, GTE, LT, LTE, IN, IS_NULL, IS_NOT_NULL
    }

    public enum SortDirection {
        ASC, DESC
    }

    public record SelectItem(
            String sourceId,
            String column,
            AggregateOp agg,
            String alias
    ) {
        public SelectItem {
            if (agg == null) {
                agg = AggregateOp.NONE;
            }
            if (alias == null || alias.isBlank()) {
                alias = agg == AggregateOp.NONE ? column : agg.name().toLowerCase() + "_" + ("*".equals(column) ? "all" : column);
            }
        }
    }

    public record FilterItem(
            String sourceId,
            String column,
            FilterOp op,
            Object value
    ) {
    }

    public record OrderItem(
            String aliasOrColumn,
            SortDirection direction
    ) {
        public OrderItem {
            if (direction == null) {
                direction = SortDirection.ASC;
            }
        }
    }

    public enum Logic { AND, OR }

    public record FilterGroup(Logic logic, List<FilterItem> filters, List<FilterGroup> groups) {
        public FilterGroup {
            filters = filters == null ? List.of() : List.copyOf(filters);
            groups = groups == null ? List.of() : List.copyOf(groups);
        }
    }

    public record StructuredQueryIntent(
            String primarySourceId,
            List<String> joinProposalIds,
            List<SelectItem> select,
            List<FilterItem> filters,
            List<String> groupBy,
            List<OrderItem> orderBy,
            Integer limit,
            FilterGroup where
    ) {
        public StructuredQueryIntent(String primarySourceId, List<String> joinProposalIds, List<SelectItem> select,
                                     List<FilterItem> filters, List<String> groupBy, List<OrderItem> orderBy, Integer limit) {
            this(primarySourceId, joinProposalIds, select, filters, groupBy, orderBy, limit, null);
        }

        public StructuredQueryIntent {
            joinProposalIds = joinProposalIds == null ? List.of() : List.copyOf(joinProposalIds);
            select = select == null ? List.of() : List.copyOf(select);
            filters = filters == null ? List.of() : List.copyOf(filters);
            groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
            orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
        }
    }

    public record TypedParam(
            String logicalType,
            Object value
    ) {
    }

    public record Citation(
            String docKind,
            String docId
    ) {
    }

    public record QueryContract(
            String contractId,
            String scopeId,
            String catalogRevision,
            String connectionId,
            String languageFamily,
            String dialect,
            String workspaceId,
            String tenantId,
            List<String> sourceIds,
            StructuredQueryIntent intent,
            List<String> mandatoryPredicatesApplied
    ) {
    }

    public record Interpretation(String primarySourceId, List<String> relationships, List<String> projections,
                                 List<String> filters, List<String> groups, List<String> ordering, int limit) {}

    public record QueryArtifact(
            String artifactId,
            String contractId,
            QueryStatus status,
            String catalogRevision,
            String dialect,
            String queryText,
            Map<String, TypedParam> userParameters,
            List<String> reservedSecurityParameters,
            List<Citation> citations,
            Map<String, CheckStatus> checks,
            String reason,
            Interpretation interpretation
    ) {
        @com.fasterxml.jackson.annotation.JsonProperty(value = "schemaVersion", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public int schemaVersion() { return 2; }
    }
}
