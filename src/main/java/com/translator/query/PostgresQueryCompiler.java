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
import com.translator.query.QueryContractModels.AggregateOp;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.Citation;
import com.translator.query.QueryContractModels.FilterItem;
import com.translator.query.QueryContractModels.FilterOp;
import com.translator.query.QueryContractModels.OrderItem;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryContract;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryContractModels.TypedParam;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic P3 Query-IR compiler for PostgreSQL.
 * Compiles structured intent against an approved CatalogSnapshot directly into parameterized SQL,
 * enforcing column policies, join grain safety, and mandatory RLS predicates by construction.
 *
 * @author navneet.prabhakar
 */
@Service
public class PostgresQueryCompiler {

    private final PostgresWarehouseDialect dialect;

    public PostgresQueryCompiler(PostgresWarehouseDialect dialect) {
        this.dialect = dialect;
    }

    public record CompilationOutcome(
            QueryContract contract,
            QueryArtifact artifact
    ) {
    }

    public CompilationOutcome compile(
            RequestSecurityContext context,
            CompiledCatalog catalog,
            String connectionId,
            String scopeId,
            StructuredQueryIntent intent,
            Map<String, String> customerTableOverrides
    ) {
        String contractId = "qc_" + UUID.randomUUID();
        String artifactId = "qa_" + UUID.randomUUID();

        Map<String, CheckStatus> checks = new LinkedHashMap<>();
        checks.put("CONTRACT_OWNERSHIP", CheckStatus.PASS);
        checks.put("COLUMN_POLICY", CheckStatus.NOT_PERFORMED);
        checks.put("RLS_INJECTION", CheckStatus.NOT_PERFORMED);
        checks.put("GRAIN_SAFETY", CheckStatus.NOT_PERFORMED);
        checks.put("ENGINE_INSPECTION", CheckStatus.NOT_PERFORMED);

        if (catalog == null || intent == null || isBlank(intent.primarySourceId())) {
            return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                    QueryStatus.CLARIFICATION_REQUIRED, checks, "Primary source is required");
        }

        DataSourceSpec primary = catalog.sources().get(intent.primarySourceId());
        if (primary == null) {
            return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                    QueryStatus.CLARIFICATION_REQUIRED, checks, "Unknown approved source: " + intent.primarySourceId());
        }

        if (intent.select().isEmpty()) {
            return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                    QueryStatus.CLARIFICATION_REQUIRED, checks, "At least one select projection or aggregation is required");
        }

        // 1. Resolve joins and verify grain safety
        Map<String, DataSourceSpec> activeSources = new LinkedHashMap<>();
        activeSources.put(primary.id(), primary);
        Map<String, String> aliases = new LinkedHashMap<>();
        aliases.put(primary.id(), "t0");

        List<AcceptedRelationship> resolvedJoins = new ArrayList<>();
        int aliasIdx = 1;
        for (String proposalId : intent.joinProposalIds()) {
            AcceptedRelationship rel = catalog.relationships().stream()
                    .filter(r -> r.proposalId().equals(proposalId))
                    .findFirst()
                    .orElse(null);
            if (rel == null) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.CLARIFICATION_REQUIRED, checks, "Unapproved or missing relationship: " + proposalId);
            }
            if (!activeSources.containsKey(rel.leftSourceId()) && !activeSources.containsKey(rel.rightSourceId())) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.CLARIFICATION_REQUIRED, checks, "Disconnected join path: " + proposalId);
            }
            String newSourceId = activeSources.containsKey(rel.leftSourceId()) ? rel.rightSourceId() : rel.leftSourceId();
            DataSourceSpec joinedSource = catalog.sources().get(newSourceId);
            if (joinedSource == null) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.UNSUPPORTED, checks, "Missing target source in relationship: " + newSourceId);
            }
            activeSources.put(newSourceId, joinedSource);
            aliases.put(newSourceId, "t" + aliasIdx++);
            resolvedJoins.add(rel);
        }

        boolean hasAggregate = intent.select().stream().anyMatch(s -> s.agg() != AggregateOp.NONE);
        if (hasAggregate) {
            for (AcceptedRelationship rel : resolvedJoins) {
                if (rel.cardinality() == Cardinality.ONE_TO_MANY
                        || rel.cardinality() == Cardinality.MANY_TO_MANY
                        || rel.cardinality() == Cardinality.UNKNOWN) {
                    checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                    return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                            QueryStatus.UNSUPPORTED, checks,
                            "Cannot aggregate across join " + rel.proposalId() + " with cardinality " + rel.cardinality());
                }
            }
        }
        checks.put("GRAIN_SAFETY", CheckStatus.PASS);

        // 2. Compile SELECT expressions and enforce column access policy
        List<String> selectClauses = new ArrayList<>();
        Set<String> declaredSelectAliases = new LinkedHashSet<>();

        for (SelectItem item : intent.select()) {
            String srcId = isBlank(item.sourceId()) ? primary.id() : item.sourceId();
            DataSourceSpec source = activeSources.get(srcId);
            if (source == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.CLARIFICATION_REQUIRED, checks, "Select references unjoined source: " + srcId);
            }
            String safeAlias = dialect.quoteIdentifier(item.alias());
            declaredSelectAliases.add(item.alias());

            if ("*".equals(item.column())) {
                if (item.agg() != AggregateOp.COUNT) {
                    checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                    return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                            QueryStatus.DENIED, checks, "SELECT * is forbidden; specify explicit fields");
                }
                selectClauses.add("COUNT(*) AS " + safeAlias);
                continue;
            }

            FieldSpec field = source.findField(item.column());
            if (field == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.CLARIFICATION_REQUIRED, checks, "Unknown column: " + srcId + "." + item.column());
            }

            if (field.accessPolicy() == AccessPolicy.FORBIDDEN || field.accessPolicy() == AccessPolicy.FILTER_ONLY) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.DENIED, checks,
                        "Column " + field.name() + " has policy " + field.accessPolicy() + " and cannot be projected");
            }

            String colRef = aliases.get(srcId) + "." + dialect.quoteIdentifier(field.name());
            String projectedExpr = colRef;

            if (field.accessPolicy() == AccessPolicy.MASKED && context.piiTier() != PiiTier.UNMASKED) {
                if (item.agg() == AggregateOp.SUM || item.agg() == AggregateOp.AVG) {
                    checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                    return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                            QueryStatus.DENIED, checks, "Numeric aggregation disallowed on MASKED column " + field.name());
                }
                projectedExpr = "encode(sha256(convert_to(" + colRef + "::text, 'UTF8')), 'hex')";
            }

            String finalExpr = switch (item.agg()) {
                case NONE -> projectedExpr;
                case COUNT -> "COUNT(" + projectedExpr + ")";
                case SUM -> "SUM(" + projectedExpr + ")";
                case MIN -> "MIN(" + projectedExpr + ")";
                case MAX -> "MAX(" + projectedExpr + ")";
                case AVG -> "AVG(" + projectedExpr + ")";
            };
            selectClauses.add(finalExpr + " AS " + safeAlias);
        }

        // 3. Compile WHERE filters + mandatory RLS predicates
        List<String> whereClauses = new ArrayList<>();
        List<String> mandatoryApplied = new ArrayList<>();
        Set<String> reservedSecurityParams = new LinkedHashSet<>();

        for (DataSourceSpec source : activeSources.values()) {
            String srcAlias = aliases.get(source.id());
            if (catalog.policy().customerRlsRequired()) {
                RlsPolicySpec rls = source.rlsPolicy();
                if (rls == null) {
                    checks.put("RLS_INJECTION", CheckStatus.FAIL);
                    return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                            QueryStatus.DENIED, checks, "Missing RLS policy on source " + source.id());
                }
                switch (rls.mode()) {
                    case DIRECT_COLUMN -> {
                        String pred = srcAlias + "." + dialect.quoteIdentifier(rls.tenantColumn()) + " = :sys_tenant_id";
                        whereClauses.add(pred);
                        mandatoryApplied.add(pred);
                        reservedSecurityParams.add("sys_tenant_id");
                    }
                    case JOIN_LOOKUP -> {
                        DataSourceSpec lookup = catalog.sources().get(rls.lookupSourceId());
                        String lookupTable = resolvePhysicalTable(lookup, customerTableOverrides);
                        String pred = srcAlias + "." + dialect.quoteIdentifier(rls.localKey())
                                + " IN (SELECT lk." + dialect.quoteIdentifier(rls.lookupKey())
                                + " FROM " + lookupTable + " lk"
                                + " WHERE lk." + dialect.quoteIdentifier(rls.tenantColumn()) + " = :sys_tenant_id)";
                        whereClauses.add(pred);
                        mandatoryApplied.add(pred);
                        reservedSecurityParams.add("sys_tenant_id");
                    }
                    case EXEMPT_PUBLIC_DIM -> mandatoryApplied.add("EXEMPT_PUBLIC_DIM:" + source.id());
                }
            }
            if (!isBlank(source.mandatoryPredicate())) {
                String mp = "(" + source.mandatoryPredicate().trim() + ")";
                whereClauses.add(mp);
                mandatoryApplied.add(mp);
            }
        }
        checks.put("RLS_INJECTION", CheckStatus.PASS);

        Map<String, TypedParam> userParams = new LinkedHashMap<>();
        int paramIdx = 1;
        for (FilterItem filter : intent.filters()) {
            String srcId = isBlank(filter.sourceId()) ? primary.id() : filter.sourceId();
            DataSourceSpec source = activeSources.get(srcId);
            if (source == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.CLARIFICATION_REQUIRED, checks, "Filter references unjoined source: " + srcId);
            }
            FieldSpec field = source.findField(filter.column());
            if (field == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.CLARIFICATION_REQUIRED, checks, "Unknown filter column: " + srcId + "." + filter.column());
            }
            if (field.accessPolicy() == AccessPolicy.FORBIDDEN) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                        QueryStatus.DENIED, checks, "FORBIDDEN column cannot be filtered: " + field.name());
            }
            String colRef = aliases.get(srcId) + "." + dialect.quoteIdentifier(field.name());
            if (filter.op() == FilterOp.IS_NULL) {
                whereClauses.add(colRef + " IS NULL");
            } else if (filter.op() == FilterOp.IS_NOT_NULL) {
                whereClauses.add(colRef + " IS NOT NULL");
            } else if (filter.op() == FilterOp.IN) {
                String pName = "p_" + paramIdx++;
                userParams.put(pName, new TypedParam(field.logicalType() + "[]", filter.value()));
                whereClauses.add(colRef + " = ANY(:" + pName + ")");
            } else {
                String pName = "p_" + paramIdx++;
                userParams.put(pName, new TypedParam(field.logicalType(), filter.value()));
                String sqlOp = switch (filter.op()) {
                    case EQ -> "=";
                    case NEQ -> "<>";
                    case GT -> ">";
                    case GTE -> ">=";
                    case LT -> "<";
                    case LTE -> "<=";
                    default -> throw new IllegalStateException("Unexpected op: " + filter.op());
                };
                whereClauses.add(colRef + " " + sqlOp + " :" + pName);
            }
        }

        // 4. Validate GROUP BY and ORDER BY against policy
        List<String> groupByClauses = new ArrayList<>();
        for (String groupCol : intent.groupBy()) {
            if (declaredSelectAliases.contains(groupCol)) {
                groupByClauses.add(dialect.quoteIdentifier(groupCol));
            } else {
                FieldSpec f = primary.findField(groupCol);
                if (f == null || f.accessPolicy() == AccessPolicy.FORBIDDEN || f.accessPolicy() == AccessPolicy.FILTER_ONLY) {
                    checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                    return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                            QueryStatus.DENIED, checks, "Disallowed GROUP BY target: " + groupCol);
                }
                groupByClauses.add(aliases.get(primary.id()) + "." + dialect.quoteIdentifier(f.name()));
            }
        }

        List<String> orderByClauses = new ArrayList<>();
        for (OrderItem order : intent.orderBy()) {
            String target = order.aliasOrColumn();
            if (declaredSelectAliases.contains(target)) {
                orderByClauses.add(dialect.quoteIdentifier(target) + " " + order.direction().name());
            } else {
                FieldSpec f = primary.findField(target);
                if (f == null || f.accessPolicy() == AccessPolicy.FORBIDDEN || f.accessPolicy() == AccessPolicy.FILTER_ONLY) {
                    checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                    return failOutcome(contractId, artifactId, scopeId, catalog, connectionId, context, intent,
                            QueryStatus.DENIED, checks, "Disallowed ORDER BY target: " + target);
                }
                orderByClauses.add(aliases.get(primary.id()) + "." + dialect.quoteIdentifier(f.name()) + " " + order.direction().name());
            }
        }
        checks.put("COLUMN_POLICY", CheckStatus.PASS);

        // 5. Render deterministic SQL
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", selectClauses));
        sql.append(" FROM ").append(resolvePhysicalTable(primary, customerTableOverrides)).append(" ").append(aliases.get(primary.id()));

        for (AcceptedRelationship rel : resolvedJoins) {
            boolean leftIsNew = !rel.leftSourceId().equals(primary.id()) && activeSources.containsKey(rel.leftSourceId());
            String joinedId = activeSources.containsKey(rel.rightSourceId()) && !rel.rightSourceId().equals(primary.id())
                    ? rel.rightSourceId()
                    : rel.leftSourceId();
            DataSourceSpec joined = activeSources.get(joinedId);
            String joinKw = "LEFT".equalsIgnoreCase(rel.joinType()) ? "LEFT JOIN" : "INNER JOIN";
            sql.append(" ").append(joinKw).append(" ")
                    .append(resolvePhysicalTable(joined, customerTableOverrides)).append(" ").append(aliases.get(joinedId))
                    .append(" ON ")
                    .append(aliases.get(rel.leftSourceId())).append(".").append(dialect.quoteIdentifier(rel.leftColumn()))
                    .append(" = ")
                    .append(aliases.get(rel.rightSourceId())).append(".").append(dialect.quoteIdentifier(rel.rightColumn()));
        }

        if (!whereClauses.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", whereClauses));
        }
        if (!groupByClauses.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groupByClauses));
        }
        if (!orderByClauses.isEmpty()) {
            sql.append(" ORDER BY ").append(String.join(", ", orderByClauses));
        }

        int requestedLimit = intent.limit() != null && intent.limit() > 0
                ? Math.min(intent.limit(), catalog.policy().maxLimit())
                : catalog.policy().defaultLimit();
        sql.append(" LIMIT ").append(requestedLimit);

        List<String> sourceIds = List.copyOf(activeSources.keySet());
        List<Citation> citations = sourceIds.stream()
                .map(id -> new Citation("DATA_SOURCE", id))
                .toList();

        QueryContract contract = new QueryContract(
                contractId,
                scopeId,
                catalog.catalogRevision(),
                connectionId,
                "SQL",
                "POSTGRES",
                context.workspaceId(),
                context.tenantId(),
                sourceIds,
                intent,
                List.copyOf(mandatoryApplied)
        );

        QueryArtifact artifact = new QueryArtifact(
                artifactId,
                contractId,
                QueryStatus.READY,
                catalog.catalogRevision(),
                "POSTGRES",
                sql.toString(),
                Map.copyOf(userParams),
                List.copyOf(reservedSecurityParams),
                citations,
                Map.copyOf(checks),
                null
        );

        return new CompilationOutcome(contract, artifact);
    }

    private String resolvePhysicalTable(DataSourceSpec source, Map<String, String> overrides) {
        String rawFqn = (overrides != null && overrides.containsKey(source.id()))
                ? overrides.get(source.id())
                : source.fqn();
        String[] parts = rawFqn.split("\\.");
        if (parts.length == 2) {
            return dialect.qualifyTable(parts[0], parts[1]);
        }
        if (parts.length == 3) {
            return dialect.quoteIdentifier(parts[0]) + "." + dialect.quoteIdentifier(parts[1]) + "." + dialect.quoteIdentifier(parts[2]);
        }
        return dialect.quoteIdentifier(rawFqn);
    }

    private static CompilationOutcome failOutcome(
            String contractId,
            String artifactId,
            String scopeId,
            CompiledCatalog catalog,
            String connectionId,
            RequestSecurityContext context,
            StructuredQueryIntent intent,
            QueryStatus status,
            Map<String, CheckStatus> checks,
            String reason
    ) {
        String rev = catalog != null ? catalog.catalogRevision() : "NONE";
        QueryContract contract = new QueryContract(
                contractId, scopeId, rev, connectionId, "SQL", "POSTGRES",
                context.workspaceId(), context.tenantId(), List.of(), intent, List.of()
        );
        QueryArtifact artifact = new QueryArtifact(
                artifactId, contractId, status, rev, "POSTGRES", null,
                Map.of(), List.of(), List.of(), Map.copyOf(checks), reason
        );
        return new CompilationOutcome(contract, artifact);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
