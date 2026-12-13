package com.translator.connector;

import java.util.regex.Pattern;

/**
 * DuckDB SQL dialect implementation for embedded analytical execution fixtures and QA.
 *
 * @author navneet.prabhakar
 */
public class DuckDbWarehouseDialect implements WarehouseDialect {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");

    @Override
    public String dialectId() {
        return "DUCKDB";
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null || !SAFE_IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalArgumentException("Invalid DuckDB identifier: " + identifier);
        }
        return "\"" + identifier + "\"";
    }

    @Override
    public String qualifyTable(String schema, String tableName) {
        return quoteIdentifier(schema) + "." + quoteIdentifier(tableName);
    }

    @Override
    public String parameterPlaceholder(String paramName, int oneBasedPosition) {
        if (paramName == null || !SAFE_IDENTIFIER.matcher(paramName).matches()) {
            throw new IllegalArgumentException("Invalid parameter name: " + paramName);
        }
        return ":" + paramName;
    }

    @Override
    public String sha256HexExpr(String columnExpr) {
        return "sha256(CAST(" + columnExpr + " AS VARCHAR))";
    }
}
