package com.translator.connector;

import java.util.List;

/**
 * Warehouse SPI separating metadata inspection and non-executing EXPLAIN checks
 * from read-only data execution.
 *
 * @author navneet.prabhakar
 */
public interface WarehouseConnector {

    WarehouseDialect dialect();

    List<DiscoveredTable> introspectSchema(String schemaPattern);

    ExplainResult dryRunExplain(String selectSql);

    record DiscoveredTable(
            String schema,
            String tableName,
            String tableType,
            List<DiscoveredColumn> columns
    ) {
    }

    record DiscoveredColumn(
            String name,
            String nativeType,
            boolean nullable,
            boolean primaryKey
    ) {
    }

    record ExplainResult(
            boolean valid,
            String summary,
            String failureReason
    ) {
    }
}
