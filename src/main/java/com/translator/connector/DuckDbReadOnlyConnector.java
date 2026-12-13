package com.translator.connector;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Embedded DuckDB connector supporting schema discovery, non-executing EXPLAIN,
 * and bounded parameterized read-only execution for analytical fixtures.
 *
 * @author navneet.prabhakar
 */
public class DuckDbReadOnlyConnector implements WarehouseConnector, AutoCloseable {

    private final DuckDbWarehouseDialect dialect = new DuckDbWarehouseDialect();
    private final Connection connection;
    private final DataSource dataSource;
    private final NamedParameterJdbcTemplate jdbcTemplate;

    public DuckDbReadOnlyConnector(String jdbcUrl) {
        try {
            this.connection = DriverManager.getConnection(jdbcUrl);
            this.dataSource = new SingleConnectionDataSource(connection, true);
            this.jdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to open DuckDB connection: " + jdbcUrl, e);
        }
    }

    public static DuckDbReadOnlyConnector inMemory() {
        return new DuckDbReadOnlyConnector("jdbc:duckdb:");
    }

    @Override
    public WarehouseDialect dialect() {
        return dialect;
    }

    public void executeFixtureDdl(String ddl) {
        try (var stmt = connection.createStatement()) {
            stmt.execute(ddl);
        } catch (SQLException e) {
            throw new IllegalStateException("DuckDB fixture setup failed", e);
        }
    }

    @Override
    public List<DiscoveredTable> introspectSchema(String schemaPattern) {
        String effectiveSchema = (schemaPattern == null || schemaPattern.isBlank()) ? "main" : schemaPattern;
        List<ColumnRow> rows = jdbcTemplate.getJdbcTemplate().query("""
                SELECT table_schema, table_name, table_type, column_name, data_type,
                       (is_nullable = 'YES') AS is_nullable
                FROM information_schema.columns c
                JOIN information_schema.tables t USING (table_schema, table_name)
                WHERE table_schema LIKE ?
                ORDER BY table_schema, table_name, ordinal_position
                """,
                (rs, rowNum) -> new ColumnRow(
                        rs.getString("table_schema"),
                        rs.getString("table_name"),
                        rs.getString("table_type"),
                        rs.getString("column_name"),
                        rs.getString("data_type"),
                        rs.getBoolean("is_nullable")
                ),
                effectiveSchema
        );

        Map<String, TableAcc> grouped = new LinkedHashMap<>();
        for (ColumnRow row : rows) {
            String key = row.schema() + "." + row.tableName();
            TableAcc acc = grouped.computeIfAbsent(key, k -> new TableAcc(row.schema(), row.tableName(), row.tableType(), new ArrayList<>()));
            acc.columns().add(new DiscoveredColumn(row.columnName(), row.dataType(), row.nullable(), false));
        }
        return grouped.values().stream()
                .map(a -> new DiscoveredTable(a.schema(), a.tableName(), a.tableType(), List.copyOf(a.columns())))
                .toList();
    }

    @Override
    public ExplainResult dryRunExplain(String selectSql) {
        String normalized = PostgresReadOnlyConnector.validateSelectOnly(selectSql);
        try {
            List<String> plan = jdbcTemplate.getJdbcTemplate().query(
                    "EXPLAIN " + normalized,
                    (rs, rowNum) -> rs.getString(2)
            );
            return new ExplainResult(true, String.join("\n", plan), null);
        } catch (Exception ex) {
            return new ExplainResult(false, null, ex.getMessage());
        }
    }

    public BoundedExecutionResult executeReadOnly(
            String selectSql,
            Map<String, Object> namedParams,
            int maxRows
    ) {
        String normalized = PostgresReadOnlyConnector.validateSelectOnly(selectSql);
        MapSqlParameterSource paramSource = new MapSqlParameterSource();
        if (namedParams != null) {
            namedParams.forEach(paramSource::addValue);
        }

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean[] truncated = {false};

        jdbcTemplate.query(normalized, paramSource, rs -> {
            ResultSetMetaData meta = rs.getMetaData();
            if (columns.isEmpty()) {
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    columns.add(meta.getColumnLabel(i));
                }
            }
            if (rows.size() >= maxRows) {
                truncated[0] = true;
                return;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                row.put(columns.get(i - 1), rs.getObject(i));
            }
            rows.add(row);
        });

        return new BoundedExecutionResult(List.copyOf(columns), List.copyOf(rows), truncated[0]);
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException ignored) {
        }
    }

    public record BoundedExecutionResult(
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean truncated
    ) {
    }

    private record ColumnRow(
            String schema,
            String tableName,
            String tableType,
            String columnName,
            String dataType,
            boolean nullable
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
