package com.translator.connector;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * @author navneet.prabhakar
 */
@Component
public class PostgresWarehouseDialect implements WarehouseDialect {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");

    @Override
    public String dialectId() {
        return "POSTGRES";
    }

    public boolean validTableMapping(String name) {
        try {
            ObjectName.parse(name);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public boolean validOutputAlias(String alias) {
        // This dialect accepts ASCII only, so character and byte lengths coincide.
        return alias != null && alias.length() <= 63 && SAFE_IDENTIFIER.matcher(alias).matches();
    }

    @Override
    public String quoteIdentifier(String identifier) {
        if (identifier == null || identifier.isBlank() || !identifier.matches("[A-Za-z0-9_.$ ]{1,63}")) {
            throw new IllegalArgumentException("Invalid SQL identifier: " + identifier);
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
}
