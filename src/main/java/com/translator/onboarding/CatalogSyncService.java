package com.translator.onboarding;

import com.translator.ContentHash;
import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.WarehouseConnector.DiscoveredColumn;
import com.translator.connector.WarehouseConnector.DiscoveredTable;
import com.translator.onboarding.CatalogSpecModels.AccessPolicy;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Stage 1 Schema Sync service: introspects warehouse metadata and updates DataSourceSpec
 * physical fields while preserving human RLS policies, mandatory predicates, and field access overlays.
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
        String workspaceId = ctx.workspaceId();
        String actorId = ctx.principalId();
        var discovery = destinationRegistry.discover(ctx, connectionId, schemaPattern);
        List<DiscoveredTable> tables = discovery.tables();
        String syncId = "sync_" + UUID.randomUUID();
        String fingerprint = ContentHash.sha256Hex(objectMapper.writeValueAsString(tables));

        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO schema_sync_runs (
                        workspace_id, sync_id, connection_id, source_fingerprint, endpoint_hash, requested_objects, coverage, status
                    ) VALUES (?, ?, ?, ?, ?, ?, 'PARTIAL', 'RUNNING')
                    """)
                    .param(workspaceId)
                    .param(syncId)
                    .param(connectionId)
                    .param(fingerprint).param(discovery.endpointHash()).param(discovery.requested().toArray(String[]::new))
                    .update();
            return null;
        });

        List<String> syncedIds = new ArrayList<>();
        int driftedCount = 0;

        for (DiscoveredTable table : tables) {
            String sourceId = "src_" + table.schema() + "_" + table.tableName();
            String fqn = table.schema() + "." + table.tableName();
            String payloadJson = objectMapper.writeValueAsString(table);

            tx.inWorkspaceScope(workspaceId, false, () -> {
                jdbcClient.sql("""
                        INSERT INTO schema_observations (
                            workspace_id, sync_id, source_id, fqn, object_kind, payload
                        ) VALUES (?, ?, ?, ?, 'TABLE', CAST(? AS JSONB))
                        """)
                        .param(workspaceId)
                        .param(syncId)
                        .param(sourceId)
                        .param(fqn)
                        .param(payloadJson)
                        .update();
                return null;
            });

            Optional<DataSourceSpec> existingOpt = authoringRepo.findLatestDataSource(workspaceId, sourceId);
            DataSourceSpec merged = mergeWithHumanOverlays(sourceId, fqn, table, existingOpt.orElse(null));
            DocStatus targetStatus = (existingOpt.isPresent() && merged.rlsPolicy() != null)
                    ? DocStatus.APPROVED
                    : DocStatus.DRAFT;
            int rev = authoringRepo.saveDocumentVersion(
                    workspaceId,
                    DocKind.DATA_SOURCE,
                    sourceId,
                    targetStatus,
                    merged,
                    actorId
            );

            if (existingOpt.isPresent() && hasDroppedColumns(existingOpt.get(), table)) {
                authoringRepo.markDrifted(workspaceId, DocKind.DATA_SOURCE, sourceId, rev, "Warehouse column dropped");
                driftedCount++;
            }
            syncedIds.add(sourceId);
        }

        tx.inWorkspaceScope(workspaceId, false, () -> jdbcClient.sql("""
                UPDATE schema_sync_runs SET status='SUCCEEDED' WHERE workspace_id=? AND sync_id=?
                """).param(workspaceId).param(syncId).update());
        return new SyncSummary(syncId, syncedIds.size(), driftedCount, List.copyOf(syncedIds));
    }

    static DataSourceSpec mergeWithHumanOverlays(
            String sourceId,
            String fqn,
            DiscoveredTable discovered,
            DataSourceSpec existing
    ) {
        Map<String, FieldSpec> existingFields = existing == null
                ? Map.of()
                : existing.fields().stream().collect(Collectors.toMap(
                        f -> f.name().toLowerCase(),
                        f -> f,
                        (a, b) -> a
                ));

        List<FieldSpec> mergedFields = discovered.columns().stream()
                .map(col -> mergeField(col, existingFields.get(col.name().toLowerCase())))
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
        AccessPolicy policy = existing != null ? existing.accessPolicy() : AccessPolicy.PUBLIC;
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

    public record SyncSummary(String syncId, int tablesSynced, int driftedSources, List<String> sourceIds) {
    }
}
