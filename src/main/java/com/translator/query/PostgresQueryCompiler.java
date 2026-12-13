package com.translator.query;

import com.translator.connector.PostgresWarehouseDialect;
import com.translator.onboarding.CatalogRules;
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
import com.translator.query.QueryContractModels.OrderItem;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryContract;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.SelectItem;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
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
            QueryArtifact artifact,
            @com.fasterxml.jackson.annotation.JsonIgnore Map<String, Object> reservedValues
    ) {
        @Override public String toString() { return "CompilationOutcome[" + artifact.status() + "]"; }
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
        checks.put("CONTRACT_OWNERSHIP", CheckStatus.NOT_PERFORMED);
        checks.put("FILTERS", CheckStatus.NOT_PERFORMED);
        checks.put("COLUMN_POLICY", CheckStatus.NOT_PERFORMED);
        checks.put("RLS_INJECTION", CheckStatus.NOT_PERFORMED);
        checks.put("GRAIN_SAFETY", CheckStatus.NOT_PERFORMED);
        checks.put("ENGINE_INSPECTION", CheckStatus.NOT_PERFORMED);

        var attempt = new CompilationAttempt(contractId, artifactId, scopeId, catalog, connectionId, context, intent, checks);
        if (catalog == null || intent == null || isBlank(intent.primarySourceId())) {
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Primary source is required");
        }

        if (!context.workspaceId().equals(catalog.workspaceId())) {
            checks.put("CONTRACT_OWNERSHIP", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.DENIED, "Invalid catalog scope");
        }
        if (intent.joinProposalIds().size() > 12 || intent.select().size() > 100
                || intent.groupBy().size() > 100 || intent.orderBy().size() > 100) {
            return attempt.fail(QueryStatus.UNSUPPORTED, "Query exceeds structural limits");
        }
        DataSourceSpec primary = catalog.sources().get(intent.primarySourceId());
        if (primary == null) {
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Unknown approved source");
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
            var matches = catalog.relationships().stream().filter(r -> proposalId.equals(r.proposalId())).toList();
            if (matches.size() != 1) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Expected one approved relationship");
            }
            AcceptedRelationship rel = matches.getFirst();
            boolean leftPresent = activeSources.containsKey(rel.leftSourceId());
            boolean rightPresent = activeSources.containsKey(rel.rightSourceId());
            if (!leftPresent && !rightPresent) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Disconnected join path");
            }
            if (leftPresent && rightPresent) {
                checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                return attempt.fail(QueryStatus.UNSUPPORTED, "Cyclic or duplicate join path");
            }
            if (!leftPresent && "LEFT".equalsIgnoreCase(rel.joinType())) {
                checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                return attempt.fail(QueryStatus.UNSUPPORTED, "Cannot reverse a left join");
            }
            try {
                CatalogRules.validateJoin(rel, catalog.sources().get(rel.leftSourceId()), catalog.sources().get(rel.rightSourceId()));
            } catch (IllegalArgumentException ex) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED, "Invalid join policy");
            }
            boolean forward = leftPresent;
            String newSourceId = forward ? rel.rightSourceId() : rel.leftSourceId();
            Cardinality effectiveCardinality = forward ? rel.cardinality() : invertCardinality(rel.cardinality());
            DataSourceSpec joinedSource = catalog.sources().get(newSourceId);
            if (joinedSource == null) {
                checks.put("GRAIN_SAFETY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.UNSUPPORTED, "Missing target source in relationship");
            }
            activeSources.put(newSourceId, joinedSource);
            aliases.put(newSourceId, "t" + aliasIdx++);
            resolvedJoins.add(new OrientedJoin(rel, newSourceId, effectiveCardinality));
        }

        Set<String> required = new LinkedHashSet<>(activeSources.keySet());
        for (DataSourceSpec source : activeSources.values()) {
            RlsPolicySpec policy = source.rlsPolicy();
            if (policy != null && policy.mode() == RlsMode.JOIN_LOOKUP) {
                if (isBlank(policy.lookupSourceId())) {
                    checks.put("RLS_INJECTION", CheckStatus.FAIL);
                    return attempt.fail(QueryStatus.DENIED, "Invalid lookup");
                }
                required.add(policy.lookupSourceId());
            }
        }
        if (customerTableOverrides == null || !customerTableOverrides.keySet().containsAll(required)
                || required.stream().anyMatch(id -> isBlank(customerTableOverrides.get(id)))) {
            checks.put("CONTRACT_OWNERSHIP", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.DENIED, "Source outside authorized connection binding");
        }

        checks.put("CONTRACT_OWNERSHIP", CheckStatus.PASS);
        boolean hasAggregate = intent.select().stream().anyMatch(s -> s.agg() != AggregateOp.NONE);
        if (hasAggregate) {
            // A many-to-one edge preserves the primary row count but can repeat its target.
            // Propagate repetition along subsequent one-to-one hops on the same branch.
            Set<String> repeatedSources = new LinkedHashSet<>();
            for (OrientedJoin join : resolvedJoins) {
                if (join.effectiveCardinality() == Cardinality.ONE_TO_MANY
                        || join.effectiveCardinality() == Cardinality.MANY_TO_MANY
                        || join.effectiveCardinality() == Cardinality.UNKNOWN) {
                    checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                    return attempt.fail(QueryStatus.UNSUPPORTED,
                            "Aggregate would cross a fan-out or unknown grain");
                }
                AcceptedRelationship rel = join.rel();
                String parent = join.joinedSourceId().equals(rel.rightSourceId())
                        ? rel.leftSourceId() : rel.rightSourceId();
                if (join.effectiveCardinality() == Cardinality.MANY_TO_ONE || repeatedSources.contains(parent)) {
                    repeatedSources.add(join.joinedSourceId());
                }
            }
            for (SelectItem item : intent.select()) {
                String sourceId = isBlank(item.sourceId()) ? primary.id() : item.sourceId();
                boolean sensitiveToDuplicates = switch (item.agg()) {
                    case SUM, AVG, COUNT -> true;
                    case MIN, MAX, NONE -> false;
                };
                if (sensitiveToDuplicates && repeatedSources.contains(sourceId)) {
                    checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                    return attempt.fail(QueryStatus.UNSUPPORTED, "Join can repeat measure rows");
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
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Select references unjoined source");
            }
            if (!dialect.validOutputAlias(item.alias()) || !declaredSelectAliases.add(item.alias())) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Invalid or duplicate output alias");
            }

            String safeAlias = dialect.quoteIdentifier(item.alias());
            if ("*".equals(item.column())) {
                if (item.agg() == AggregateOp.COUNT && !srcId.equals(primary.id())) {
                    checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                    return attempt.fail(QueryStatus.UNSUPPORTED, "COUNT(*) counts primary rows only");
                }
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
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Unknown column");
            }

            if (field.accessPolicy() == AccessPolicy.FORBIDDEN || field.accessPolicy() == AccessPolicy.FILTER_ONLY) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED,
                        "Column " + field.name() + " has policy " + field.accessPolicy() + " and cannot be projected");
            }

            boolean raw = context.piiTier() == PiiTier.UNMASKED && unmasked.contains(srcId);
            if (field.accessPolicy() == AccessPolicy.MASKED && item.agg() != AggregateOp.NONE) {
                checks.put("COLUMN_POLICY", CheckStatus.FAIL);
                return attempt.fail(QueryStatus.DENIED, "Aggregate on masked field requires a separate policy");
            }
            boolean supported = switch (item.agg()) {
                case NONE, COUNT -> true;
                case SUM, AVG -> "NUMBER".equals(field.logicalType());
                case MIN, MAX -> Set.of("STRING", "NUMBER", "TIMESTAMP", "DATE").contains(field.logicalType());
            };
            if (!supported) {
                checks.put("GRAIN_SAFETY", CheckStatus.UNSUPPORTED);
                return attempt.fail(QueryStatus.UNSUPPORTED, "Incompatible aggregate and field type");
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

        // Resolve policy inputs independently of the user expression.
        Map<String, String> tables = new LinkedHashMap<>();
        Map<String, PostgresPlan.Scan> scans = new LinkedHashMap<>();
        var predicates = new PredicatePlanner(dialect, context, catalog.sources(), tables, aliases);
        try {
            for (String id : required) {
                var source = catalog.sources().get(id);
                if (source == null) throw new IllegalArgumentException();
                tables.put(id, resolvePhysicalTable(source, customerTableOverrides));
            }
            for (var source : activeSources.values()) {
                scans.put(source.id(), predicates.scan(source, aliases.get(source.id())));
            }
        } catch (IllegalArgumentException ex) {
            checks.put("RLS_INJECTION", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.DENIED, "Invalid source policy or required claim");
        }
        checks.put("RLS_INJECTION", CheckStatus.PASS);
        List<PostgresPlan.Expression> filters;
        try {
            filters = predicates.filters(intent);
        } catch (SecurityException ex) {
            checks.put("COLUMN_POLICY", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.DENIED, "Restricted filter");
        } catch (IllegalArgumentException ex) {
            checks.put("FILTERS", CheckStatus.FAIL);
            return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Invalid filter type, value, source or expression size");
        }
        checks.put("FILTERS", CheckStatus.PASS);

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
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Cannot group by aggregate alias");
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
                return attempt.fail(QueryStatus.CLARIFICATION_REQUIRED, "Ungrouped ORDER BY target");
            }
            orderByClauses.add(expression + " " + order.direction().name());
        }
        checks.put("GRAIN_SAFETY", CheckStatus.PASS);
        checks.put("COLUMN_POLICY", CheckStatus.PASS);

        List<PostgresPlan.Join> joins = new ArrayList<>();
        for (var edge : resolvedJoins) {
            var rel = edge.rel();
            var left = activeSources.get(rel.leftSourceId());
            var right = activeSources.get(rel.rightSourceId());
            var keys = rel.keys().stream().map(k -> new PostgresPlan.Equality(
                    predicates.column(aliases.get(left.id()), left.findField(k.leftColumn())),
                    predicates.column(aliases.get(right.id()), right.findField(k.rightColumn())))).toList();
            joins.add(new PostgresPlan.Join(scans.get(edge.joinedSourceId()), "LEFT".equalsIgnoreCase(rel.joinType()),
                    edge.effectiveCardinality(), keys));
        }

        int requestedLimit = intent.limit() != null && intent.limit() > 0
                ? Math.min(intent.limit(), catalog.policy().maxLimit())
                : catalog.policy().defaultLimit();
        var plan = new PostgresPlan(scans.get(primary.id()), List.copyOf(joins), List.copyOf(selectClauses), filters,
                List.copyOf(groupByClauses), List.copyOf(orderByClauses), requestedLimit);
        var mandatoryApplied = scans.values().stream().flatMap(scan -> scan.policy().stream())
                .map(PostgresPlan.Expression::render).toList();

        List<String> sourceIds = List.copyOf(required);
        var relationships = resolvedJoins.stream().map(edge -> edge.rel().proposalId()).toList();
        var citations = new ArrayList<Citation>();
        sourceIds.forEach(id -> citations.add(new Citation("DATA_SOURCE", id)));
        relationships.forEach(id -> citations.add(new Citation("RELATIONSHIP", id)));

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
                plan.render(),
                predicates.user(),
                List.copyOf(predicates.reserved().keySet()),
                List.copyOf(citations),
                Map.copyOf(checks),
                null,
                new QueryContractModels.Interpretation(plan.root().sourceId(), relationships, plan.projections(),
                        plan.filters().stream().map(PostgresPlan.Expression::render).toList(),
                        plan.groups(), plan.ordering(), plan.limit())
        );

        return new CompilationOutcome(contract, artifact, predicates.reserved());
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
        return com.translator.connector.ObjectName.parts(rawFqn).stream().map(dialect::quoteIdentifier)
                .collect(java.util.stream.Collectors.joining("."));
    }

    private record CompilationAttempt(
            String contractId, String artifactId, String scopeId, CompiledCatalog catalog,
            String connectionId, RequestSecurityContext context, StructuredQueryIntent intent,
            Map<String, CheckStatus> checks
    ) {
        CompilationOutcome fail(QueryStatus status, String reason) {
            if (status == QueryStatus.DENIED) reason = "Access or policy denied";
            String rev = catalog != null ? catalog.catalogRevision() : "NONE";
            QueryContract contract = new QueryContract(
                    contractId, scopeId, rev, connectionId, "SQL", "POSTGRES",
                    context.workspaceId(), context.tenantId(), List.of(), null, List.of()
            );
            QueryArtifact artifact = new QueryArtifact(
                    artifactId, contractId, status, rev, "POSTGRES", null,
                    Map.of(), List.of(), List.of(), Map.copyOf(checks), reason, null
            );
            return new CompilationOutcome(contract, artifact, Map.of());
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
