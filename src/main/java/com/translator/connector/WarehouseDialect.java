package com.translator.connector;

/**
 * Target SQL/query dialect formatting contract isolated from core governance logic.
 *
 * @author navneet.prabhakar
 */
public interface WarehouseDialect {

    String dialectId();

    String quoteIdentifier(String identifier);

    String qualifyTable(String schema, String tableName);

    String parameterPlaceholder(String paramName, int oneBasedPosition);
}
