package com.translator.execution;

import com.translator.runtime.AnalyticsEnabled;
import com.translator.ContentHash;
import com.translator.connector.DuckDbReadOnlyConnector.BoundedExecutionResult;
import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.TypedParam;
import com.translator.runtime.AgentContracts.EvidencePreview;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Governs P5 FetchContract creation and bounded read-only execution against PostgreSQL or DuckDB.
 * Server code injects verified tenantId into :sys_tenant_id and stores results in EvidenceStore.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class GovernedExecutionService {

    private final ArtifactAccess access;
    private final EvidenceStoreService evidenceStore;
    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;
    private final ObjectMapper objectMapper;

    public GovernedExecutionService(
            ArtifactAccess access,
            EvidenceStoreService evidenceStore,
            JdbcClient jdbcClient,
            ScopedTransactionExecutor tx,
            ObjectMapper objectMapper
    ) {
        this.access = access;
        this.evidenceStore = evidenceStore;
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.objectMapper = objectMapper;
    }

    public String createFetchContract(
            RequestSecurityContext ctx,
            QueryArtifact artifact,
            String scopeId,
            String connectionId,
            int ttlHours
    ) {
        access.requireEnabled(ctx, false);
        if (artifact == null || artifact.status() != QueryStatus.READY || artifact.queryText() == null) {
            throw new IllegalArgumentException("Only READY QueryArtifacts can create FetchContracts");
        }
        String fetchRef = "fc_" + UUID.randomUUID();
        String contractJson = objectMapper.writeValueAsString(artifact);
        Instant expiresAt = Instant.now().plus(Math.max(1, ttlHours), ChronoUnit.HOURS);

        // Hash the stored JSONB representation because PostgreSQL normalizes object key order.
        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO fetch_contracts (
                        workspace_id, tenant_id, fetch_ref, contract_id, scope_id, catalog_revision,
                        connection_id, fetch_type, contract_json, integrity_hash, expires_at
                    )
                    SELECT ?, ?, ?, ?, ?, ?, ?, 'ADHOC_QUERY', payload,
                           encode(sha256(convert_to(payload::text, 'UTF8')), 'hex'), ?
                    FROM (VALUES (CAST(? AS JSONB))) AS input(payload)
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(fetchRef)
                    .param(artifact.contractId())
                    .param(scopeId)
                    .param(artifact.catalogRevision())
                    .param(connectionId)
                    .param(Timestamp.from(expiresAt))
                    .param(contractJson)
                    .update();
            return null;
        });

        return fetchRef;
    }

    public EvidencePreview executeDuckDb(
            RequestSecurityContext ctx,
            DuckDbReadOnlyConnector duckDb,
            String fetchRef,
            QueryArtifact ignoredCallerArtifact,
            int maxRows
    ) {
        access.require(ctx, fetchRef, null, false);
        QueryArtifact storedArtifact = loadVerifiedFetchContract(ctx, fetchRef);
        String executionRef = "exec_" + UUID.randomUUID();
        Map<String, Object> boundParams = buildBoundParameters(ctx, storedArtifact);

        BoundedExecutionResult result = duckDb.executeReadOnly(storedArtifact.queryText(), boundParams, maxRows);
        EvidencePreview preview = evidenceStore.storeExecutionResult(
                ctx,
                fetchRef,
                executionRef,
                storedArtifact.catalogRevision(),
                result.columns(),
                result.rows(),
                result.truncated()
        );

        recordExecutionRun(ctx, executionRef, fetchRef, preview.evidenceId(), result.rows().size(), "SUCCEEDED", null);
        return preview;
    }

    private QueryArtifact loadVerifiedFetchContract(RequestSecurityContext ctx, String fetchRef) {
        return tx.inTenantScope(ctx, true, () -> jdbcClient.sql("""
                SELECT contract_json::text, integrity_hash, expires_at
                FROM fetch_contracts
                WHERE workspace_id = ? AND tenant_id = ? AND fetch_ref = ?
                """)
                .param(ctx.workspaceId())
                .param(ctx.tenantId())
                .param(fetchRef)
                .query((rs, rowNum) -> {
                    Instant expiresAt = rs.getTimestamp("expires_at").toInstant();
                    if (!expiresAt.isAfter(Instant.now())) {
                        throw new SecurityException("FetchContract is expired: " + fetchRef);
                    }
                    String json = rs.getString("contract_json");
                    QueryArtifact parsed = objectMapper.readValue(json, QueryArtifact.class);
                    String canonical = objectMapper.writeValueAsString(parsed);
                    String expectedHash = rs.getString("integrity_hash");
                    if (!ContentHash.sha256Hex(canonical).equals(expectedHash) && !ContentHash.sha256Hex(json).equals(expectedHash)) {
                        throw new SecurityException("FetchContract integrity hash mismatch: " + fetchRef);
                    }
                    return parsed;
                })
                .optional()
                .orElseThrow(() -> new SecurityException("FetchContract not found or unauthorized: " + fetchRef)));
    }

    static Map<String, Object> buildBoundParameters(RequestSecurityContext ctx, QueryArtifact artifact) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (artifact.reservedSecurityParameters().stream().anyMatch(key -> !"sys_tenant_id".equals(key))) {
            throw new SecurityException("Execution requires claim rebinding");
        }
        if (artifact.reservedSecurityParameters().contains("sys_tenant_id")) {
            params.put("sys_tenant_id", ctx.tenantId());
        }
        if (artifact.userParameters() != null) {
            for (Map.Entry<String, TypedParam> entry : artifact.userParameters().entrySet()) {
                if (entry.getKey().startsWith("sys_")) {
                    throw new SecurityException("User parameter cannot shadow sys_tenant_id");
                }
                params.put(entry.getKey(), entry.getValue().value());
            }
        }
        return params;
    }

    private void recordExecutionRun(
            RequestSecurityContext ctx,
            String executionRef,
            String fetchRef,
            String evidenceId,
            int rowsScanned,
            String status,
            String errorMessage
    ) {
        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO execution_runs (
                        workspace_id, tenant_id, execution_ref, fetch_ref, idempotency_key,
                        status, rows_scanned, evidence_id, error_message, completed_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, now())
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(executionRef)
                    .param(fetchRef)
                    .param(executionRef)
                    .param(status)
                    .param(rowsScanned)
                    .param(evidenceId)
                    .param(errorMessage)
                    .update();
            return null;
        });
    }
}
