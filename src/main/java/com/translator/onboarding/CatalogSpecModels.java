package com.translator.onboarding;

import java.util.List;
import java.util.Map;

/**
 * Declarative catalog specification models compiled into immutable CatalogSnapshots.
 *
 * @author navneet.prabhakar
 */
public final class CatalogSpecModels {

    private CatalogSpecModels() {
    }

    public enum DocKind {
        WORKSPACE_POLICY, DATA_SOURCE, ENTITY, METRIC, RECORD_PROFILE, RCA_PLAYBOOK, RELATIONSHIP, DESCRIPTION
    }

    public enum DocStatus {
        DRAFT, APPROVED, RETIRED
    }

    public enum AccessPolicy {
        PUBLIC, FILTER_ONLY, MASKED, FORBIDDEN
    }

    public enum RlsMode {
        DIRECT_COLUMN, JOIN_LOOKUP, EXEMPT_PUBLIC_DIM
    }

    public enum Cardinality {
        ONE_TO_ONE, MANY_TO_ONE, ONE_TO_MANY, MANY_TO_MANY, UNKNOWN
    }

    public record WorkspacePolicySpec(
            String dialect,
            boolean customerRlsRequired,
            int defaultLimit,
            int maxLimit
    ) {
        public WorkspacePolicySpec {
            if (dialect == null || dialect.isBlank()) {
                dialect = "POSTGRES";
            }
            if (defaultLimit <= 0) {
                defaultLimit = 100;
            }
            if (maxLimit < defaultLimit) {
                maxLimit = Math.max(1000, defaultLimit);
            }
        }
    }

    public record ClaimBinding(String claim, String column, String logicalType) {}

    public record RlsPolicySpec(
            RlsMode mode,
            String tenantColumn,
            String lookupSourceId,
            String localKey,
            String lookupKey,
            String localTenantColumn,
            Boolean globallyUniqueLookupKey,
            List<ClaimBinding> claims
    ) {
        public RlsPolicySpec {
            claims = claims == null ? List.of() : List.copyOf(claims);
        }

        public RlsPolicySpec(RlsMode mode, String tenantColumn, String lookupSourceId, String localKey, String lookupKey) {
            this(mode, tenantColumn, lookupSourceId, localKey, lookupKey, null, false, List.of());
        }
    }

    public record FieldSpec(
            String name,
            String nativeType,
            String logicalType,
            boolean nullable,
            boolean primaryKey,
            AccessPolicy accessPolicy,
            String displayLabel
    ) {
        public FieldSpec {
            if (accessPolicy == null) {
                accessPolicy = AccessPolicy.FORBIDDEN;
            }
            if (displayLabel == null || displayLabel.isBlank()) {
                displayLabel = name;
            }
        }
    }

    public record DataSourceSpec(
            String id,
            String fqn,
            String objectKind,
            List<FieldSpec> fields,
            RlsPolicySpec rlsPolicy,
            String mandatoryPredicate,
            List<String> partitionFields,
            String eventTimeField
    ) {
        public DataSourceSpec {
            fields = fields == null ? List.of() : List.copyOf(fields);
            partitionFields = partitionFields == null ? List.of() : List.copyOf(partitionFields);
        }

        public FieldSpec findField(String fieldName) {
            return fields.stream()
                    .filter(f -> f.name().equalsIgnoreCase(fieldName))
                    .findFirst()
                    .orElse(null);
        }
    }

    public record JoinKey(String leftColumn, String rightColumn) {}

    public record Evidence(String origin,double confidence,String reason,List<String> unknowns) {}

    public record AcceptedRelationship(
            String proposalId,
            String leftSourceId,
            String rightSourceId,
            String joinType,
            String leftColumn,
            String rightColumn,
            Cardinality cardinality,
            List<JoinKey> additionalKeys,
            Evidence evidence
    ) {
        public AcceptedRelationship(String proposalId,String leftSourceId,String rightSourceId,String joinType,
                                    String leftColumn,String rightColumn,Cardinality cardinality,List<JoinKey> additionalKeys) {
            this(proposalId,leftSourceId,rightSourceId,joinType,leftColumn,rightColumn,cardinality,additionalKeys,null);
        }

        public AcceptedRelationship(String proposalId, String leftSourceId, String rightSourceId, String joinType,
                                    String leftColumn, String rightColumn, Cardinality cardinality) {
            this(proposalId, leftSourceId, rightSourceId, joinType, leftColumn, rightColumn, cardinality, List.of());
        }

        public List<JoinKey> keys() {
            var keys = new java.util.ArrayList<JoinKey>();
            keys.add(new JoinKey(leftColumn, rightColumn));
            keys.addAll(additionalKeys);
            return List.copyOf(keys);
        }

        public AcceptedRelationship {
            additionalKeys = additionalKeys == null ? List.of() : List.copyOf(additionalKeys);
            if (joinType == null || joinType.isBlank()) {
                joinType = "INNER";
            }
            if (cardinality == null) {
                cardinality = Cardinality.UNKNOWN;
            }
        }
    }

    public record CompiledCatalog(
            String workspaceId,
            String catalogRevision,
            WorkspacePolicySpec policy,
            Map<String, DataSourceSpec> sources,
            List<AcceptedRelationship> relationships
    ) {
        public CompiledCatalog {
            sources = sources == null ? Map.of() : Map.copyOf(sources);
            relationships = relationships == null ? List.of() : List.copyOf(relationships);
        }
    }
}
