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
        return compileBound(context, catalog, connectionId, scopeId, intent, customerTableOverrides, Set.of());
    }

    CompilationOutcome compileBound(RequestSecurityContext context, CompiledCatalog catalog, String connectionId,
                                       String scopeId, StructuredQueryIntent intent,
                                       Map<String, String> customerTableOverrides, Set<String> unmasked) {
        String contractId = "qc_" + UUID.randomUUID();
        String artifactId = "qa_" + UUID.randomUUID();

        Map<String, CheckStatus> checks = new LinkedHashMap<>();
        checks.put("CONTRACT_OWNERSHIP", CheckStatus.PASS);
        checks.put("COLUMN_POLICY", CheckStatus.NOT_PERFORMED);
        checks.put("RLS_INJECTION", CheckStatus.NOT_PERFORMED);
        checks.put("GRAIN_SAFETY", CheckStatus.NOT_PERFORMED);
        checks.put("ENGINE_INSPECTION", CheckStatus.NOT_PERFORMED);

        var attempt = new CompilationAttempt(contractId, artifactId, scopeId, catalog, connectionId, context, intent, checks);
        if (catalog == null || intent == null || isBlank(intent.primarySourceId())) {
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Primary source is required");
        }

        DataSourceSpec primary = catalog.sources().get(intent.primarySourceId());
        if (primary == null) {
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Unknown approved source: " + intent.primarySourceId());
        }

        if (intent.select().isEmpty()) {
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "At least one select projection or aggregation is required");
        }

        // 1. Resolve joins and verify grain safety
        Map<String, DataSourceSpec> activeSources = new LinkedHashMap<>();
        activeSources.put(primary.id(), primary);
        Map<String, String> aliases = new LinkedHashMap<>();
        aliases.put(primary.id(), "t0");

        List<OrientedJoin> resolvedJoins = new ArrayList<>();
        int aliasIdx = 1;
        for (String proposalId : intent.joinProposalIds()) {
            AcceptedRelationship rel = catalog.relationships().stream()
                    .filter(r -> r.proposalId().equals(proposalId))
                    .findFirst()
                    .orElse(null);
            if (rel == null) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Unapproved or missing relationship: " + proposalId);
            }
            boolean leftPresent = activeSources.containsKey(rel.leftSourceId());
            boolean rightPresent = activeSources.containsKey(rel.rightSourceId());
            if (!leftPresent && !rightPresent) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Disconnected join path: " + proposalId);
            }
            if (leftPresent && rightPresent) {
                checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                return attempt.fail(QueryStatus.UNSUPPORTED, "Cyclic or duplicate join path: " + proposalId);
            }
            boolean forward = leftPresent;
            String newSourceId = forward ? rel.rightSourceId() : rel.leftSourceId();
            Cardinality effectiveCardinality = forward ? rel.cardinality() : invertCardinality(rel.cardinality());
            DataSourceSpec joinedSource = catalog.sources().get(newSourceId);
            if (joinedSource == null) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.UNSUPPORTED, "Missing target source in relationship: " + newSourceId);
            }
            activeSources.put(newSourceId, joinedSource);
            aliases.put(newSourceId, "t" + aliasIdx++);
            resolvedJoins.add(new OrientedJoin(rel, newSourceId, effectiveCardinality));
        }

        Set<String> required = new LinkedHashSet<>(activeSources.keySet());
        for (DataSourceSpec source : activeSources.values()) {
            RlsPolicySpec policy = source.rlsPolicy();
            if (policy != null && policy.mode() == RlsMode.JOIN_LOOKUP) {
                required.add(policy.lookupSourceId());
            }
        }
        if (customerTableOverrides == null || !customerTableOverrides.keySet().containsAll(required)
                || required.stream().anyMatch(id -> isBlank(customerTableOverrides.get(id)))) {
            checks.put("CONTRACT_OWNERSHIP", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.DENIED, "Source outside authorized connection binding");
        }

        boolean hasAggregate = intent.select().stream().anyMatch(s -> s.agg() != AggregateOp.NONE);
        if (hasAggregate) {
            // A many-to-one edge preserves the primary row count but can repeat its target.
            // Track the responsible edge per branch, including subsequent one-to-one hops.
            Map<String, String> repeatedBy = new LinkedHashMap<>();
            for (OrientedJoin join : resolvedJoins) {
                if (join.effectiveCardinality() == Cardinality.ONE_TO_MANY
                        || join.effectiveCardinality() == Cardinality.MANY_TO_MANY
                        || join.effectiveCardinality() == Cardinality.UNKNOWN) {
                    checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                    return attempt.fail(QueryStatus.UNSUPPORTED,
                            "Cannot aggregate across join " + join.rel().proposalId()
                                    + " with effective cardinality " + join.effectiveCardinality());
                }
                AcceptedRelationship rel = join.rel();
                String parent = join.joinedSourceId().equals(rel.rightSourceId())
                        ? rel.leftSourceId() : rel.rightSourceId();
                if (join.effectiveCardinality() == Cardinality.MANY_TO_ONE) {
                    repeatedBy.put(join.joinedSourceId(), rel.proposalId());
                } else if (repeatedBy.containsKey(parent)) {
                    repeatedBy.put(join.joinedSourceId(), repeatedBy.get(parent));
                }
            }
            for (SelectItem item : intent.select()) {
                String sourceId = isBlank(item.sourceId()) ? primary.id() : item.sourceId();
                boolean sensitiveToDuplicates = switch (item.agg()) {
                    case SUM, AVG, COUNT -> true;
                    case MIN, MAX, NONE -> false;
                };
                if (sensitiveToDuplicates && repeatedBy.containsKey(sourceId)) {
                    checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                    return attempt.fail(QueryStatus.UNSUPPORTED, "Cannot compute " + item.agg() + " of "
                                    + sourceId + "." + item.column() + " because join " + repeatedBy.get(sourceId)
                                    + " can repeat rows of " + sourceId);
                }
            }
        }

        // 2. Compile SELECT expressions and enforce column access policy
        List<String> selectClauses = new ArrayList<>();
        Set<String> declaredSelectAliases = new LinkedHashSet<>();
        Map<String, String> dimensions = new LinkedHashMap<>();

        for (SelectItem item : intent.select()) {
            String srcId = isBlank(item.sourceId()) ? primary.id() : item.sourceId();
            DataSourceSpec source = activeSources.get(srcId);
            if (source == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Select references unjoined source: " + srcId);
            }
            if (!dialect.validOutputAlias(item.alias()) || !declaredSelectAliases.add(item.alias())) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Invalid or duplicate output alias: " + item.alias());
            }

            String safeAlias = dialect.quoteIdentifier(item.alias());
            if ("*".equals(item.column())) {
                if (item.agg() != AggregateOp.COUNT) {
                    checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                    return attempt.fail(QueryStatus.DENIED, "SELECT * is forbidden; specify explicit fields");
                }
                selectClauses.add("COUNT(*) AS " + safeAlias);
                continue;
            }

            FieldSpec field = source.findField(item.column());
            if (field == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Unknown column: " + srcId + "." + item.column());
            }

            if (field.accessPolicy() == AccessPolicy.FORBIDDEN || field.accessPolicy() == AccessPolicy.FILTER_ONLY) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED,
                        "Column " + field.name() + " has policy " + field.accessPolicy() + " and cannot be projected");
            }

            boolean raw = context.piiTier() == PiiTier.UNMASKED && unmasked.contains(srcId);
            if (field.accessPolicy() == AccessPolicy.MASKED && !raw
                    && (item.agg() == AggregateOp.SUM || item.agg() == AggregateOp.AVG)) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED, "Numeric aggregation disallowed on MASKED column " + field.name());
            }
            String projectedExpr = project(aliases.get(srcId), field, raw);
            if (item.agg() == AggregateOp.NONE) {
                dimensions.put(item.alias(), projectedExpr);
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

        // 3. Compile scan-local RLS & mandatory predicates (attach LEFT JOIN predicates to ON, not WHERE)
        List<String> whereClauses = new ArrayList<>();
        Map<String, List<String>> joinOnPredicates = new LinkedHashMap<>();
        List<String> mandatoryApplied = new ArrayList<>();
        Set<String> reservedSecurityParams = new LinkedHashSet<>();
        Set<String> leftJoinedSourceIds = new LinkedHashSet<>();
        for (OrientedJoin join : resolvedJoins) {
            if ("LEFT".equalsIgnoreCase(join.rel().joinType())) {
                leftJoinedSourceIds.add(join.joinedSourceId());
            }
        }

        for (DataSourceSpec source : activeSources.values()) {
            String srcAlias = aliases.get(source.id());
            List<String> targetList = leftJoinedSourceIds.contains(source.id())
                    ? joinOnPredicates.computeIfAbsent(source.id(), k -> new ArrayList<>())
                    : whereClauses;

            if (catalog.policy().customerRlsRequired()) {
                RlsPolicySpec rls = source.rlsPolicy();
                if (rls == null) {
                    checks.put("RLS_INJECTION", CheckStatus.FAIL);
                    return attempt.fail(QueryStatus.DENIED, "Missing RLS policy on source " + source.id());
                }
                switch (rls.mode()) {
                    case DIRECT_COLUMN -> {
                        String pred = srcAlias + "." + dialect.quoteIdentifier(rls.tenantColumn()) + " = :sys_tenant_id";
                        targetList.add(pred);
                        mandatoryApplied.add(pred);
                        reservedSecurityParams.add("sys_tenant_id");
                    }
                    case JOIN_LOOKUP -> {
                        DataSourceSpec lookup = catalog.sources().get(rls.lookupSourceId());
                        FieldSpec lookupKeyField = lookup != null ? lookup.findField(rls.lookupKey()) : null;
                        if (lookup == null || lookupKeyField == null || !lookupKeyField.primaryKey()) {
                            checks.put("RLS_INJECTION", CheckStatus.FAIL);
                            return attempt.fail(QueryStatus.DENIED,
                                    "JOIN_LOOKUP requires a globally unique primaryKey on lookup source " + rls.lookupSourceId() + "." + rls.lookupKey());
                        }
                        String lookupTable = resolvePhysicalTable(lookup, customerTableOverrides);
                        StringBuilder lkWhere = new StringBuilder("lk.")
                                .append(dialect.quoteIdentifier(rls.tenantColumn()))
                                .append(" = :sys_tenant_id");
                        if (!isBlank(lookup.mandatoryPredicate())) {
                            lkWhere.append(" AND (").append(lookup.mandatoryPredicate().trim()).append(")");
                        }
                        String pred = srcAlias + "." + dialect.quoteIdentifier(rls.localKey())
                                + " IN (SELECT lk." + dialect.quoteIdentifier(rls.lookupKey())
                                + " FROM " + lookupTable + " lk"
                                + " WHERE " + lkWhere + ")";
                        targetList.add(pred);
                        mandatoryApplied.add(pred);
                        reservedSecurityParams.add("sys_tenant_id");
                    }
                    case EXEMPT_PUBLIC_DIM -> mandatoryApplied.add("EXEMPT_PUBLIC_DIM:" + source.id());
                }
            }
            if (!isBlank(source.mandatoryPredicate())) {
                String mp = "(" + source.mandatoryPredicate().trim() + ")";
                targetList.add(mp);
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
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Filter references unjoined source: " + srcId);
            }
            FieldSpec field = source.findField(filter.column());
            if (field == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Unknown filter column: " + srcId + "." + filter.column());
            }
            if (field.accessPolicy() == AccessPolicy.FORBIDDEN) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED, "FORBIDDEN column cannot be filtered: " + field.name());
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
        // PostgreSQL resolves ambiguous GROUP BY names against input columns first.
        // Bind aliases to the exact projected expression, including any masking.
        boolean primaryRaw = context.piiTier() == PiiTier.UNMASKED && unmasked.contains(primary.id());
        Set<String> groupByClauses = new LinkedHashSet<>();
        for (String key : intent.groupBy()) {
            if (dimensions.containsKey(key)) {
                groupByClauses.add(dimensions.get(key));
            } else if (declaredSelectAliases.contains(key)) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Cannot group by aggregate alias: " + key);
            } else {
                String expression = primaryExpression(primary, key, primaryRaw);
                if (expression == null) {
                    checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                    return attempt.fail(QueryStatus.DENIED, "Disallowed GROUP BY target: " + key);
                }
                groupByClauses.add(expression);
            }
        }
        boolean grouped = hasAggregate || !groupByClauses.isEmpty();
        if (grouped && !groupByClauses.containsAll(dimensions.values())) {
            checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Every non-aggregate projection must be grouped");
        }

        List<String> orderByClauses = new ArrayList<>();
        for (OrderItem order : intent.orderBy()) {
            String target = order.aliasOrColumn();
            boolean output = declaredSelectAliases.contains(target);
            String expression = output ? dialect.quoteIdentifier(target) : primaryExpression(primary, target, primaryRaw);
            if (expression == null) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED, "Disallowed ORDER BY target: " + target);
            }
            if (grouped && !output && !groupByClauses.contains(expression)) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Ungrouped ORDER BY target: " + target);
            }
            orderByClauses.add(expression + " " + order.direction().name());
        }
        checks.put("GRAIN_SAFETY", CheckStatus.PASS);
        checks.put("COLUMN_POLICY", CheckStatus.PASS);

        // 5. Render deterministic SQL
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", selectClauses));
        sql.append(" FROM ").append(resolvePhysicalTable(primary, customerTableOverrides)).append(" ").append(aliases.get(primary.id()));

        for (OrientedJoin join : resolvedJoins) {
            AcceptedRelationship rel = join.rel();
            String joinedId = join.joinedSourceId();
            DataSourceSpec joined = activeSources.get(joinedId);
            String joinKw = "LEFT".equalsIgnoreCase(rel.joinType()) ? "LEFT JOIN" : "INNER JOIN";
            sql.append(" ").append(joinKw).append(" ")
                    .append(resolvePhysicalTable(joined, customerTableOverrides)).append(" ").append(aliases.get(joinedId))
                    .append(" ON ")
                    .append(aliases.get(rel.leftSourceId())).append(".").append(dialect.quoteIdentifier(rel.leftColumn()))
                    .append(" = ")
                    .append(aliases.get(rel.rightSourceId())).append(".").append(dialect.quoteIdentifier(rel.rightColumn()));
            List<String> extraOn = joinOnPredicates.get(joinedId);
            if (extraOn != null && !extraOn.isEmpty()) {
                for (String pred : extraOn) {
                    sql.append(" AND ").append(pred);
                }
            }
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

        List<String> sourceIds = List.copyOf(required);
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

    private String primaryExpression(DataSourceSpec primary, String key, boolean raw) {
        FieldSpec field = primary.findField(key);
        if (field == null || field.accessPolicy() == AccessPolicy.FORBIDDEN || field.accessPolicy() == AccessPolicy.FILTER_ONLY) {
            return null;
        }
        return project("t0", field, raw);
    }

    private String project(String alias, FieldSpec field, boolean raw) {
        String column = alias + "." + dialect.quoteIdentifier(field.name());
        return field.accessPolicy() == AccessPolicy.MASKED && !raw
                ? dialect.sha256HexExpr(column) : column;
    }

    private String resolvePhysicalTable(DataSourceSpec source, Map<String, String> overrides) {
        String rawFqn = overrides.get(source.id());
        String[] parts = rawFqn.split("\\.");
        if (parts.length == 2) {
            return dialect.qualifyTable(parts[0], parts[1]);
        }
        if (parts.length == 3) {
            return dialect.quoteIdentifier(parts[0]) + "." + dialect.quoteIdentifier(parts[1]) + "." + dialect.quoteIdentifier(parts[2]);
        }
        return dialect.quoteIdentifier(rawFqn);
    }

    private record CompilationAttempt(
            String contractId, String artifactId, String scopeId, CompiledCatalog catalog,
            String connectionId, RequestSecurityContext context, StructuredQueryIntent intent,
            Map<String, CheckStatus> checks
    ) {
        CompilationOutcome fail(QueryStatus status, String reason) {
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
    }

    private static Cardinality invertCardinality(Cardinality c) {
        return switch (c) {
            case ONE_TO_ONE -> Cardinality.ONE_TO_ONE;
            case MANY_TO_ONE -> Cardinality.ONE_TO_MANY;
            case ONE_TO_MANY -> Cardinality.MANY_TO_ONE;
            case MANY_TO_MANY -> Cardinality.MANY_TO_MANY;
            case UNKNOWN -> Cardinality.UNKNOWN;
        };
    }

    private record OrientedJoin(AcceptedRelationship rel, String joinedSourceId, Cardinality effectiveCardinality) {
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
