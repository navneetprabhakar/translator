package com.translator.query;

import com.translator.connector.PostgresWarehouseDialect;
import com.translator.onboarding.CatalogRules;
import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.query.PostgresPlan.*;
import com.translator.query.QueryContractModels.*;
import com.translator.state.security.RequestSecurityContext;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/** Builds scan policies and a bounded user expression independently for one compilation.
 * @author navneet.prabhakar
 */
final class PredicatePlanner {
    private final PostgresWarehouseDialect dialect;
    private final RequestSecurityContext context;
    private final Map<String, DataSourceSpec> sources;
    private final Map<String, String> tables;
    private final Map<String, String> aliases;
    private final Map<String, TypedParam> user = new LinkedHashMap<>();
    private final Map<String, Object> reserved = new LinkedHashMap<>();
    private int nodes;

    PredicatePlanner(PostgresWarehouseDialect dialect, RequestSecurityContext context,
                     Map<String, DataSourceSpec> sources, Map<String, String> tables, Map<String, String> aliases) {
        this.dialect = dialect;
        this.context = context;
        this.sources = sources;
        this.tables = tables;
        this.aliases = aliases;
    }

    Map<String, TypedParam> user() { return Map.copyOf(user); }
    Map<String, Object> reserved() { return Collections.unmodifiableMap(reserved); }

    String column(String alias, FieldSpec field) {
        return alias + "." + dialect.quoteIdentifier(field.name());
    }

    Scan scan(DataSourceSpec source, String alias) {
        var tests = CatalogRules.validateSource(source, sources);
        var policy = source.rlsPolicy();
        var terms = new ArrayList<Expression>();
        if (policy.mode() == RlsMode.DIRECT_COLUMN) {
            var tenant = source.findField(policy.tenantColumn());
            reserved.put("sys_tenant_id", context.tenantId());
            terms.add(new Comparison(tenant, column(alias, tenant), FilterOp.EQ, List.of(dialect.parameterPlaceholder("sys_tenant_id", 1))));
        } else if (policy.mode() == RlsMode.JOIN_LOOKUP) {
            var target = sources.get(policy.lookupSourceId());
            var lookup = scan(target, "lk");
            var keys = new ArrayList<Equality>();
            keys.add(new Equality(column("lk", target.findField(policy.lookupKey())),
                    column(alias, source.findField(policy.localKey()))));
            if (policy.localTenantColumn() != null) {
                keys.add(new Equality(column("lk", target.findField(policy.tenantColumn())),
                        column(alias, source.findField(policy.localTenantColumn()))));
            }
            terms.add(new Exists(lookup, List.copyOf(keys)));
        }
        for (ClaimBinding claim : policy.claims()) {
            var values = context.rowScopeClaims().get(claim.claim());
            if (values == null || values.isEmpty() || values.size() > 100) throw new IllegalArgumentException();
            var field = source.findField(claim.column());
            var params = new ArrayList<String>();
            for (String value : values) {
                if (value.isBlank() || reserved.size() >= 512) throw new IllegalArgumentException();
                String name = "sys_claim_" + reserved.size();
                reserved.put(name, convert(field, value));
                params.add(dialect.parameterPlaceholder(name, reserved.size()));
            }
            terms.add(new Comparison(field, column(alias, field), FilterOp.IN, List.copyOf(params)));
        }
        for (var test : tests) {
            FilterOp op = switch (test.test()) {
                case NULL -> FilterOp.IS_NULL;
                case NOT_NULL -> FilterOp.IS_NOT_NULL;
                case TRUE, FALSE -> FilterOp.EQ;
            };
            terms.add(new Comparison(test.field(), column(alias, test.field()), op, List.of(test.test().name())));
        }
        return new Scan(source.id(), tables.get(source.id()), alias, List.copyOf(terms));
    }

    List<Expression> filters(StructuredQueryIntent intent) {
        var terms = new ArrayList<Expression>();
        for (var item : intent.filters()) terms.add(filter(intent.primarySourceId(), item));
        if (intent.where() != null) terms.add(group(intent.primarySourceId(), intent.where(), 1));
        return List.copyOf(terms);
    }

    private Junction group(String primary, FilterGroup group, int depth) {
        if (++nodes > 64 || depth > 6 || group.logic() == null
                || group.filters().isEmpty() && group.groups().isEmpty()) throw new IllegalArgumentException();
        var terms = new ArrayList<Expression>();
        for (var item : group.filters()) terms.add(filter(primary, item));
        for (var child : group.groups()) terms.add(group(primary, child, depth + 1));
        return new Junction(group.logic(), List.copyOf(terms));
    }

    private Comparison filter(String primary, FilterItem item) {
        if (++nodes > 64 || item.op() == null) throw new IllegalArgumentException();
        String id = item.sourceId() == null || item.sourceId().isBlank() ? primary : item.sourceId();
        if (!aliases.containsKey(id)) throw new IllegalArgumentException();
        var field = sources.get(id).findField(item.column());
        if (field == null) throw new IllegalArgumentException();
        if (field.accessPolicy() != AccessPolicy.PUBLIC) throw new SecurityException();
        FilterOp op = item.op();
        Object value = item.value();
        if (value == null) {
            op = switch (op) {
                case EQ, IS_NULL -> FilterOp.IS_NULL;
                case NEQ, IS_NOT_NULL -> FilterOp.IS_NOT_NULL;
                default -> throw new IllegalArgumentException();
            };
            return new Comparison(field, column(aliases.get(id), field), op, List.of());
        }
        if (op == FilterOp.IS_NULL || op == FilterOp.IS_NOT_NULL) throw new IllegalArgumentException();
        List<?> values;
        if (op == FilterOp.IN) {
            if (value instanceof Object[] array) value = Arrays.asList(array);
            if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 100) throw new IllegalArgumentException();
            values = list;
        } else {
            values = List.of(value);
        }
        var operands = new ArrayList<String>();
        for (Object element : values) {
            if (user.size() >= 512) throw new IllegalArgumentException();
            String name = "p_" + (user.size() + 1);
            user.put(name, new TypedParam(field.logicalType(), convert(field, element)));
            operands.add(dialect.parameterPlaceholder(name, user.size()));
        }
        return new Comparison(field, column(aliases.get(id), field), op, List.copyOf(operands));
    }

    private static Object convert(FieldSpec field, Object value) {
        if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) throw new IllegalArgumentException();
        String text = value.toString();
        String nativeType = field.nativeType().toLowerCase(Locale.ROOT);
        try {
            return switch (field.logicalType()) {
                case "STRING" -> {
                    if (!(value instanceof String) || text.indexOf(0) >= 0) throw new IllegalArgumentException();
                    yield text;
                }
                case "NUMBER" -> {
                    BigDecimal number = new BigDecimal(text);
                    if (number.precision() > 1000 || Math.abs((long) number.scale()) > 1000) throw new IllegalArgumentException();
                    yield switch (nativeType) {
                        case "smallint", "int2" -> number.shortValueExact();
                        case "integer", "int", "int4" -> number.intValueExact();
                        case "bigint", "int8" -> number.longValueExact();
                        default -> number;
                    };
                }
                case "BOOLEAN" -> {
                    if (!"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) throw new IllegalArgumentException();
                    yield Boolean.valueOf(text);
                }
                case "DATE" -> LocalDate.parse(text);
                case "TIMESTAMP" -> switch (nativeType) {
                    case "date" -> LocalDate.parse(text);
                    case "timestamptz", "timestamp with time zone" -> OffsetDateTime.parse(text);
                    default -> LocalDateTime.parse(text);
                };
                default -> throw new IllegalArgumentException();
            };
        } catch (DateTimeParseException | ArithmeticException ex) {
            throw new IllegalArgumentException("Incompatible field value");
        }
    }
}
