package com.translator.onboarding;

import com.translator.ContentHash;
import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.WarehouseConnector.DiscoveredColumn;
import com.translator.connector.WarehouseConnector.DiscoveredTable;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Tenant-private observations never edit workspace documents.
 *
 * @author navneet.prabhakar
 */
@Service
public class CatalogSyncService {

    private final DestinationConnectionRegistry destinationRegistry;
    private final CatalogAuthoringRepository authoringRepo;
    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;
    private final ObjectMapper objectMapper;

    public CatalogSyncService(
            DestinationConnectionRegistry destinationRegistry,
            CatalogAuthoringRepository authoringRepo,
            JdbcClient jdbcClient,
            ScopedTransactionExecutor tx,
            ObjectMapper objectMapper
    ) {
        this.destinationRegistry = destinationRegistry;
        this.authoringRepo = authoringRepo;
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.objectMapper = objectMapper;
    }

    public SyncSummary syncSchema(RequestSecurityContext ctx, String connectionId, String schemaPattern) {
        String syncId = "sync_" + UUID.randomUUID();
        tx.inTenantScope(ctx, false, () -> jdbcClient.sql("""
                INSERT INTO schema_sync_runs(workspace_id,tenant_id,sync_id,connection_id,requested_schema,
                    source_fingerprint,coverage,status)
                VALUES (?,?,?,?,?,'PENDING','PARTIAL','RUNNING')
                """).param(ctx.workspaceId()).param(ctx.tenantId()).param(syncId).param(connectionId)
                .param(schemaPattern).update());
        try {
            var result = destinationRegistry.discover(ctx, connectionId, schemaPattern);
            return tx.inTenantScope(ctx, false, () -> {
                var observations = new TreeMap<String, DiscoveredTable>();
                result.tables().forEach(t -> observations.put(t.objectName().toString(), t));
                result.missing().forEach(name -> observations.put(name, null));
                var previous = jdbcClient.sql("""
                        SELECT fqn,object_hash FROM latest_observations WHERE connection_id=? AND fqn=ANY(?)
                        """).param(connectionId).param(observations.keySet().toArray(String[]::new))
                        .query(rs -> {
                            var hashes = new HashMap<String,String>();
                            while (rs.next()) hashes.put(rs.getString(1),rs.getString(2));
                            return hashes;
                        });
                int changed = 0;
                var ids = new ArrayList<String>();
                for (var entry : observations.entrySet()) {
                    String name = entry.getKey();
                    var table = entry.getValue();
                    String id = "obs_" + ContentHash.sha256Hex(objectMapper.writeValueAsString(List.of(
                            ctx.workspaceId(), ctx.tenantId(), connectionId, name)));
                    String payload = objectMapper.writeValueAsString(table);
                    // Accessibility of related objects may vary by steward. Fingerprint the table contract only.
                    String hash = ContentHash.sha256Hex(table==null ? "dropped" :
                            objectMapper.writeValueAsString(new TableContract(table.schema(),table.tableName(),table.tableType(),table.columns())));
                    if (previous.containsKey(name) && !hash.equals(previous.get(name))) changed++;
                    jdbcClient.sql("""
                            INSERT INTO schema_observations(workspace_id,tenant_id,sync_id,source_id,fqn,
                                object_kind,payload,object_hash,dropped)
                            VALUES (?,?,?,?,?,?,?::jsonb,?,?)
                            """).param(ctx.workspaceId()).param(ctx.tenantId()).param(syncId).param(id).param(name)
                            .param(table != null && "VIEW".equals(table.tableType()) ? "VIEW" : "TABLE")
                            .param(payload).param(hash).param(table == null).update();
                    if (table != null) ids.add(id);
                }
                String coverage = observations.keySet().containsAll(result.requested()) ? "FULL" : "PARTIAL";
                jdbcClient.sql("""
                        UPDATE schema_sync_runs SET status='SUCCEEDED',coverage=?,source_fingerprint=?,
                            endpoint_hash=?,requested_objects=? WHERE sync_id=?
                        """).param(coverage).param(ContentHash.sha256Hex(objectMapper.writeValueAsString(observations)))
                        .param(result.endpointHash()).param(result.requested().toArray(String[]::new)).param(syncId).update();
                return new SyncSummary(syncId, ids.size(), changed, List.copyOf(ids), coverage,
                        List.copyOf(result.tables()), result.missing());
            });
        } catch (RuntimeException ex) {
            tx.inTenantScope(ctx, false, () -> jdbcClient.sql("""
                    UPDATE schema_sync_runs SET status='FAILED',failure_code='SYNC_FAILED' WHERE sync_id=?
                    """).param(syncId).update());
            throw ex;
        }
    }

    // Preserve the V7 JSON fingerprint across upgrades and changes to index visibility.
    private record TableContract(String schema,String tableName,String tableType,List<DiscoveredColumn> columns) {}

    public record BindingRequest(int expectedVersion, String catalogRevision, Map<String,String> mappings) {}

    public record BindingState(int version, String status, String catalogRevision, JsonNode mappings) {}

    public BindingState binding(RequestSecurityContext ctx, String connection) {
        return tx.inTenantScope(ctx,true, () -> jdbcClient.sql("""
                SELECT binding_version,
                    CASE WHEN status='ACTIVE' AND (SELECT count(*) FROM current_source_bindings c
                        WHERE c.connection_id=b.connection_id AND c.binding_version=b.binding_version)
                        <> (SELECT count(*) FROM jsonb_each(b.table_mappings)) THEN 'DRIFTED' ELSE status END,
                    catalog_revision,table_mappings::text
                FROM customer_connection_bindings b WHERE connection_id=? ORDER BY binding_version DESC LIMIT 1
                """).param(connection).query((rs,n) -> new BindingState(rs.getInt(1),rs.getString(2),rs.getString(3),
                        objectMapper.readTree(rs.getString(4)))).optional()
                .orElse(new BindingState(0,"UNBOUND",null,objectMapper.createObjectNode())));
    }

    public int bind(RequestSecurityContext ctx, String connection, BindingRequest request) {
        if (request.mappings() == null || request.mappings().size()>500) throw CatalogAuthoringRepository.conflict();
        var sources = request.mappings().isEmpty() ? Map.<String,DataSourceSpec>of()
                : authoringRepo.loadActiveSnapshot(ctx.workspaceId())
                .filter(c -> c.catalogRevision().equals(request.catalogRevision()))
                .orElseThrow(CatalogAuthoringRepository::conflict).sources();
        return tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("SELECT connection_id FROM connection_profiles WHERE connection_id=? FOR UPDATE")
                    .param(connection).query(String.class).optional().orElseThrow(CatalogAuthoringRepository::conflict);
            int current = jdbcClient.sql("""
                    SELECT coalesce(max(binding_version),0) FROM customer_connection_bindings WHERE connection_id=?
                    """).param(connection).query(Integer.class).single();
            if (current != request.expectedVersion()) throw CatalogAuthoringRepository.conflict();
            if (request.mappings().isEmpty()) {
                jdbcClient.sql("""
                        INSERT INTO customer_connection_bindings(workspace_id,tenant_id,connection_id,binding_version,
                            schema_fingerprint,status)
                        VALUES (?,?,?,?,'REVOKED','REVOKED')
                        """).param(ctx.workspaceId()).param(ctx.tenantId()).param(connection).param(current+1).update();
                return current+1;
            }
            record Observation(String hash, DiscoveredTable table) {}
            var observed = jdbcClient.sql("""
                    SELECT o.fqn,o.object_hash,o.payload::text FROM latest_observations o
                    JOIN connection_profiles p USING(workspace_id,connection_id)
                    WHERE o.connection_id=? AND o.fqn=ANY(?) AND NOT dropped AND object_kind='TABLE'
                      AND o.endpoint_hash=encode(sha256(convert_to(p.endpoint_uri,'UTF8')),'hex')
                      AND p.status='ACTIVE' AND (p.allowed_objects='[]'::jsonb OR p.allowed_objects @> jsonb_build_array(o.fqn))
                    """).param(connection).param(request.mappings().values().toArray(String[]::new)).query(rs -> {
                        var tables = new HashMap<String,Observation>();
                        while (rs.next()) tables.put(rs.getString(1),new Observation(rs.getString(2),
                                objectMapper.readValue(rs.getString(3),DiscoveredTable.class)));
                        return tables;
                    });
            var hashes = new TreeMap<String,String>();
            for (var mapping : request.mappings().entrySet()) {
                var source = sources.get(mapping.getKey());
                var row = observed.get(mapping.getValue());
                if (source == null || row == null || !compatible(source,row.table())) throw CatalogAuthoringRepository.conflict();
                hashes.put(mapping.getKey(),row.hash());
            }
            String json = objectMapper.writeValueAsString(hashes);
            int written = jdbcClient.sql("""
                    INSERT INTO customer_connection_bindings(workspace_id,tenant_id,connection_id,binding_version,
                        schema_fingerprint,table_mappings,status,object_hashes,catalog_revision)
                    SELECT workspace_id,?,?,?,?,?::jsonb,?,?::jsonb,active_revision FROM valid_catalog_head
                    WHERE active_revision=?
                    """).param(ctx.tenantId()).param(connection).param(current+1).param(ContentHash.sha256Hex(json))
                    .param(objectMapper.writeValueAsString(request.mappings())).param("ACTIVE")
                    .param(json).param(request.catalogRevision()).update();
            if (written != 1) throw CatalogAuthoringRepository.conflict();
            return current + 1;
        });
    }

    static boolean compatible(DataSourceSpec source, DiscoveredTable table) {
        if (!"TABLE".equals(source.objectKind()) || !"BASE TABLE".equals(table.tableType())) return false;
        if (source.fields().stream().filter(FieldSpec::primaryKey).count() !=
                table.columns().stream().filter(DiscoveredColumn::primaryKey).count()) return false;
        var columns = table.columns().stream().collect(Collectors.toMap(DiscoveredColumn::name,c -> c));
        return source.fields().stream().allMatch(field -> {
            var column = columns.get(field.name());
            return column != null && field.nativeType().equals(column.nativeType())
                    && field.logicalType().equals(mapLogicalType(column.nativeType()))
                    && field.primaryKey() == column.primaryKey() && field.nullable() == column.nullable();
        });
    }

    public static DataSourceSpec mergeWithHumanOverlays(
            String sourceId,
            String fqn,
            DiscoveredTable discovered,
            DataSourceSpec existing
    ) {
        Map<String, FieldSpec> existingFields = existing == null
                ? Map.of()
                : existing.fields().stream().collect(Collectors.toMap(
                        FieldSpec::name,
                        f -> f,
                        (a, b) -> a
                ));

        List<FieldSpec> mergedFields = discovered.columns().stream()
                .map(col -> mergeField(col, existingFields.get(col.name())))
                .toList();

        RlsPolicySpec preservedRls = existing != null ? existing.rlsPolicy() : null;
        String preservedPredicate = existing != null ? existing.mandatoryPredicate() : null;
        List<String> preservedPartitions = existing != null ? existing.partitionFields() : List.of();
        String preservedEventTime = existing != null ? existing.eventTimeField() : null;

        return new DataSourceSpec(
                sourceId,
                fqn,
                "TABLE",
                mergedFields,
                preservedRls,
                preservedPredicate,
                preservedPartitions,
                preservedEventTime
        );
    }

    static boolean hasDroppedColumns(DataSourceSpec existing, DiscoveredTable discovered) {
        Set<String> newColumns = discovered.columns().stream()
                .map(c -> c.name().toLowerCase())
                .collect(Collectors.toSet());
        return existing.fields().stream()
                .anyMatch(f -> !newColumns.contains(f.name().toLowerCase()));
    }

    private static FieldSpec mergeField(DiscoveredColumn col, FieldSpec existing) {
        AccessPolicy policy = existing != null && existing.nativeType().equals(col.nativeType())
                && existing.primaryKey()==col.primaryKey() && existing.nullable()==col.nullable()
                ? existing.accessPolicy() : AccessPolicy.FORBIDDEN;
        String label = existing != null ? existing.displayLabel() : col.name();
        return new FieldSpec(
                col.name(),
                col.nativeType(),
                mapLogicalType(col.nativeType()),
                col.nullable(),
                col.primaryKey(),
                policy,
                label
        );
    }

    private static String mapLogicalType(String nativeType) {
        return switch (nativeType == null ? "" : nativeType.toLowerCase(java.util.Locale.ROOT)) {
            case "smallint", "integer", "bigint", "int2", "int4", "int8", "real", "double precision",
                    "numeric", "decimal" -> "NUMBER";
            case "timestamp", "timestamptz", "timestamp with time zone", "timestamp without time zone" -> "TIMESTAMP";
            case "date" -> "DATE";
            case "boolean", "bool" -> "BOOLEAN";
            case "text", "character", "character varying", "varchar", "char" -> "STRING";
            default -> "UNKNOWN";
        };
    }

    public record SyncSummary(String syncId, int tablesSynced, int driftedSources, List<String> observationIds, String coverage,
                              List<DiscoveredTable> tables, List<String> missing) {
    }
}
