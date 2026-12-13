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

    default ExplainResult dryRunExplain(String selectSql, java.util.Map<String, Object> namedParams) {
        return dryRunExplain(selectSql);
    }

    record DiscoveredTable(
            String schema,
            String tableName,
            String tableType,
            List<DiscoveredColumn> columns,
            List<String> indexes,
            List<ForeignKey> foreignKeys
    ) {
        public DiscoveredTable(String schema,String tableName,String tableType,List<DiscoveredColumn> columns) {
            this(schema,tableName,tableType,columns,List.of(),List.of());
        }
        public ObjectName objectName() { return new ObjectName(schema,tableName); }
    }

    record ForeignKey(String constraintName, ObjectName target, List<String> localColumns,
                      List<String> targetColumns, boolean validated, boolean enforced) {
    }

    record DiscoveredColumn(
            String name,
            String nativeType,
            boolean nullable,
            boolean primaryKey,
            String declaredType,
            Integer keyPosition,
            String nativeDescription
    ) {
        public DiscoveredColumn(String name, String nativeType, boolean nullable, boolean primaryKey) {
            this(name,nativeType,nullable,primaryKey,nativeType,null,null);
        }
    }

    record ExplainResult(
            boolean valid,
            String summary,
            String failureReason
    ) {
    }
}
