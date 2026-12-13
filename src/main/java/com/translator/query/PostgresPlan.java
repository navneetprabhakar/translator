package com.translator.query;

import com.translator.onboarding.CatalogSpecModels.Cardinality;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.query.QueryContractModels.FilterOp;
import com.translator.query.QueryContractModels.Logic;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Validated plan. Expressions contain qualified references and named placeholders, never request values.
 * @author navneet.prabhakar
 */
record PostgresPlan(Scan root, List<Join> joins, List<String> projections, List<Expression> filters,
                    List<String> groups, List<String> ordering, int limit) {
    record Scan(String sourceId, String table, String alias, List<Expression> policy) {
        String from() { return table + " " + alias; }
    }

    record Join(Scan target, boolean left, Cardinality direction, List<Equality> keys) {}

    sealed interface Expression permits Comparison, Junction, Equality, Exists {
        String render();
    }

    record Equality(String left, String right) implements Expression {
        public String render() { return left + " = " + right; }
    }

    record Comparison(FieldSpec field, String column, FilterOp op, List<String> operands) implements Expression {
        public String render() {
            return column + switch (op) {
                case EQ -> " = " + operands.getFirst();
                case NEQ -> " <> " + operands.getFirst();
                case GT -> " > " + operands.getFirst();
                case GTE -> " >= " + operands.getFirst();
                case LT -> " < " + operands.getFirst();
                case LTE -> " <= " + operands.getFirst();
                case IN -> " IN (" + String.join(", ", operands) + ")";
                case IS_NULL -> " IS NULL";
                case IS_NOT_NULL -> " IS NOT NULL";
            };
        }
    }

    record Junction(Logic logic, List<Expression> children) implements Expression {
        public String render() {
            return children.stream().map(Expression::render).collect(Collectors.joining(" " + logic + " ", "(", ")"));
        }
    }

    record Exists(Scan lookup, List<Equality> correlation) implements Expression {
        public String render() {
            var terms = new ArrayList<Expression>(correlation);
            terms.addAll(lookup.policy());
            return "EXISTS (SELECT 1 FROM " + lookup.from() + " WHERE " + and(terms) + ")";
        }
    }

    private static String and(List<Expression> terms) {
        return terms.stream().map(Expression::render).collect(Collectors.joining(" AND "));
    }

    String render() {
        var sql = new StringBuilder("SELECT ").append(String.join(", ", projections)).append(" FROM ").append(root.from());
        for (Join join : joins) {
            var on = new ArrayList<Expression>(join.keys());
            on.addAll(join.target().policy());
            sql.append(join.left() ? " LEFT JOIN " : " INNER JOIN ").append(join.target().from()).append(" ON ").append(and(on));
        }
        var where = new ArrayList<>(root.policy());
        where.addAll(filters);
        if (!where.isEmpty()) sql.append(" WHERE ").append(and(where));
        if (!groups.isEmpty()) sql.append(" GROUP BY ").append(String.join(", ", groups));
        if (!ordering.isEmpty()) sql.append(" ORDER BY ").append(String.join(", ", ordering));
        return sql.append(" LIMIT ").append(limit).toString();
    }
}
