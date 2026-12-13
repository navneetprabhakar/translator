package com.translator.connector;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * PostgreSQL P1 discovery and non-executing EXPLAIN adapter.
 * Rejects multi-statement inputs, EXPLAIN ANALYZE, and non-SELECT statements.
 *
 * @author navneet.prabhakar
 */
public class PostgresReadOnlyConnector implements WarehouseConnector {

    private static final Pattern FORBIDDEN_SQL_PATTERN = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|MERGE|DROP|ALTER|CREATE|TRUNCATE|GRANT|REVOKE|COPY|CALL|DO|EXECUTE)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final JdbcClient jdbcClient;
    private final PostgresWarehouseDialect dialect;

    public PostgresReadOnlyConnector(javax.sql.DataSource dataSource, PostgresWarehouseDialect dialect, int timeoutSeconds) {
        var template = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        template.setQueryTimeout(Math.clamp(timeoutSeconds, 1, 15));
        this.jdbcClient = JdbcClient.create(template);
        this.dialect = dialect;
    }

    @Override
    public WarehouseDialect dialect() {
        return dialect;
    }

    @Override
    public List<DiscoveredTable> introspectSchema(String schemaPattern) {
        return introspectAllowed(schemaPattern, List.of());
    }

    List<DiscoveredTable> introspectAllowed(String schemaPattern, List<String> names) {
        String effectivePattern = (schemaPattern == null || schemaPattern.isBlank()) ? "public" : schemaPattern;
        var allowed=names.stream().map(ObjectName::parse).toList();
        List<ColumnRow> rows = jdbcClient.sql("""
                SELECT
                    t.table_schema,
                    t.table_name,
                    t.table_type,
                    c.column_name,
                    c.data_type,
                    (c.is_nullable = 'YES') AS is_nullable,
                    format_type(a.atttypid,a.atttypmod) AS declared_type,
                    col_description(a.attrelid,a.attnum) AS native_description,
                    (SELECT k.ordinality::int FROM pg_index i
                        CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS k(num,ordinality)
                        WHERE i.indisprimary AND i.indrelid=a.attrelid AND k.num=a.attnum
                          AND k.ordinality<=i.indnkeyatts) AS key_position
                FROM information_schema.tables t
                JOIN information_schema.columns c
                  ON t.table_schema = c.table_schema
                 AND t.table_name = c.table_name
                JOIN pg_catalog.pg_attribute a
                  ON a.attrelid=to_regclass(format('%I.%I',t.table_schema,t.table_name)) AND a.attname=c.column_name
                WHERE (? OR t.table_schema LIKE ?)
                  AND has_table_privilege(format('%I.%I',t.table_schema,t.table_name),'SELECT')
                  AND has_schema_privilege(t.table_schema,'USAGE')
                  AND (? OR (t.table_schema,t.table_name) IN
                      (SELECT * FROM unnest(?::text[],?::text[])))
                  AND t.table_schema NOT IN ('pg_catalog', 'information_schema')
                ORDER BY t.table_schema, t.table_name, c.ordinal_position
                """)
                .param(!names.isEmpty()).param(effectivePattern).param(names.isEmpty())
                .param(allowed.stream().map(ObjectName::schema).toArray(String[]::new))
                .param(allowed.stream().map(ObjectName::name).toArray(String[]::new))
                .query((rs, rowNum) -> new ColumnRow(
                        rs.getString("table_schema"),
                        rs.getString("table_name"),
                        rs.getString("table_type"),
                        rs.getString("column_name"),
                        rs.getString("data_type"),
                        rs.getBoolean("is_nullable"),
                        rs.getString("declared_type"), rs.getObject("key_position",Integer.class), rs.getString("native_description")
                ))
                .list();

        Map<ObjectName, TableAcc> grouped = new LinkedHashMap<>();
        for (ColumnRow row : rows) {
            var key = new ObjectName(row.schema(),row.tableName());
            TableAcc acc = grouped.computeIfAbsent(key, ignored ->
                    new TableAcc(row.schema(), row.tableName(), row.tableType(), new ArrayList<>()));
            acc.columns().add(new DiscoveredColumn(row.columnName(), row.dataType(), row.nullable(), row.keyPosition()!=null,
                    row.declaredType(),row.keyPosition(),row.nativeDescription()));
        }
        if (grouped.isEmpty()) return List.of();
        String[] schemas=grouped.keySet().stream().map(ObjectName::schema).toArray(String[]::new);
        String[] tables=grouped.keySet().stream().map(ObjectName::name).toArray(String[]::new);
        String visible="""
                WITH visible AS (SELECT c.oid,n.nspname,c.relname FROM pg_class c
                    JOIN pg_namespace n ON n.oid=c.relnamespace
                    WHERE (n.nspname,c.relname) IN (SELECT * FROM unnest(?::text[],?::text[])))
                """;
        var indexes=jdbcClient.sql(visible+"""
                SELECT v.nspname,v.relname,i.relname FROM visible v JOIN pg_index x ON x.indrelid=v.oid
                JOIN pg_class i ON i.oid=x.indexrelid WHERE x.indisvalid ORDER BY i.relname
                """).param(schemas).param(tables).query(rs -> {
                    Map<ObjectName,List<String>> result=new LinkedHashMap<>();
                    while (rs.next()) result.computeIfAbsent(new ObjectName(rs.getString(1),rs.getString(2)),
                            ignored -> new ArrayList<>()).add(rs.getString(3));
                    return result;
                });
        var keys=jdbcClient.sql(visible+"""
                SELECT l.nspname,l.relname,f.conname,r.nspname,r.relname,f.convalidated,
                  array_agg(a.attname::text ORDER BY k.pos),array_agg(b.attname::text ORDER BY k.pos),
                  (SELECT count(*)>0 AND bool_and(t.tgenabled IN ('O','A')) FROM pg_trigger t
                   WHERE t.tgconstraint=f.oid)
                FROM pg_constraint f JOIN visible l ON l.oid=f.conrelid JOIN visible r ON r.oid=f.confrelid
                CROSS JOIN LATERAL unnest(f.conkey,f.confkey) WITH ORDINALITY k(src,dst,pos)
                JOIN pg_attribute a ON a.attrelid=l.oid AND a.attnum=k.src
                JOIN pg_attribute b ON b.attrelid=r.oid AND b.attnum=k.dst
                WHERE f.contype='f' GROUP BY 1,2,3,4,5,6,f.oid ORDER BY 1,2,3
                """).param(schemas).param(tables).query(rs -> {
                    Map<ObjectName,List<ForeignKey>> result=new LinkedHashMap<>();
                    while (rs.next()) {
                        var fk=new ForeignKey(rs.getString(3),new ObjectName(rs.getString(4),rs.getString(5)),
                                List.of((String[])rs.getArray(7).getArray()),List.of((String[])rs.getArray(8).getArray()),
                                rs.getBoolean(6),rs.getBoolean(9));
                        result.computeIfAbsent(new ObjectName(rs.getString(1),rs.getString(2)),ignored -> new ArrayList<>()).add(fk);
                    }
                    return result;
                });
        return grouped.entrySet().stream().map(entry -> {
            var acc=entry.getValue();
            return new DiscoveredTable(acc.schema(),acc.tableName(),acc.tableType(),List.copyOf(acc.columns()),
                    indexes.getOrDefault(entry.getKey(),List.of()),keys.getOrDefault(entry.getKey(),List.of()));
        }).toList();
    }

    // An object hidden from information_schema is not evidence of a drop.
    List<String> confirmedMissing(List<String> requested) {
        var names=requested.stream().map(ObjectName::parse).toList();
        return jdbcClient.sql("""
                SELECT s,t FROM unnest(?::text[],?::text[]) names(s,t)
                WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n
                    ON n.oid=c.relnamespace WHERE n.nspname=s AND c.relname=t)
                """).param(names.stream().map(ObjectName::schema).toArray(String[]::new))
                .param(names.stream().map(ObjectName::name).toArray(String[]::new))
                .query((rs,n) -> new ObjectName(rs.getString(1),rs.getString(2)).toString()).list();
    }

    @Override
    public ExplainResult dryRunExplain(String selectSql) {
        return dryRunExplain(selectSql, Map.of());
    }

    @Override
    public ExplainResult dryRunExplain(String selectSql, Map<String, Object> namedParams) {
        String normalized = validateSelectOnly(selectSql);
        try {
            JdbcClient.StatementSpec spec = jdbcClient.sql("EXPLAIN (FORMAT JSON) " + normalized);
            if (namedParams != null) {
                for (Map.Entry<String, Object> entry : namedParams.entrySet()) {
                    spec = spec.param(entry.getKey(), entry.getValue());
                }
            }
            String planJson = spec.query(String.class).single();
            return new ExplainResult(true, planJson, null);
        } catch (org.springframework.dao.DataAccessException ex) {
            String code = "INSPECTION_UNAVAILABLE";
            if (ex.getMostSpecificCause() instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
                String state = sql.getSQLState();
                if (state.equals("57014")) code = "INSPECTION_TIMEOUT";
                else if (state.startsWith("22") || state.startsWith("42") && !state.equals("42501")) code = "INVALID_PLAN";
            }
            return new ExplainResult(false, null, code);
        }
    }

    static String validateSelectOnly(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL must not be blank");
        }
        String trimmed = sql.trim();
        if (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (trimmed.contains(";")) {
            throw new IllegalArgumentException("Multi-statement SQL is not allowed");
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("SELECT ") && !upper.startsWith("WITH ")) {
            throw new IllegalArgumentException("Only SELECT or WITH queries are permitted for EXPLAIN");
        }
        if (FORBIDDEN_SQL_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException("Disallowed SQL keyword detected in EXPLAIN input");
        }
        return trimmed;
    }

    private record ColumnRow(
            String schema,
            String tableName,
            String tableType,
            String columnName,
            String dataType,
            boolean nullable,
            String declaredType, Integer keyPosition, String nativeDescription
    ) {
    }

    private record TableAcc(
            String schema,
            String tableName,
            String tableType,
            List<DiscoveredColumn> columns
    ) {
    }
}
