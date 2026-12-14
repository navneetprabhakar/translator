package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.ConversationMessageRecord;
import com.translator.runtime.AgentContracts.ObservationEntry;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.runtime.AgentContracts.ReviewAgentResponse;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Tenant-scoped persistence for conversations, bounded message history,
 * server-extracted ObservationLedger entries, and multi-agent turn runs.
 *
 * @author navneet.prabhakar
 */
@Repository
@AnalyticsEnabled
public class ConversationMemoryRepository {

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;
    private final ObjectMapper objectMapper;

    public ConversationMemoryRepository(
            JdbcClient jdbcClient,
            ScopedTransactionExecutor tx,
            ObjectMapper objectMapper
    ) {
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.objectMapper = objectMapper;
    }

    public String ensureConversation(RequestSecurityContext ctx, String requestedConversationId, String titleHint) {
        String convId = (requestedConversationId == null || requestedConversationId.isBlank())
                ? "conv_" + UUID.randomUUID()
                : requestedConversationId;
        String title = (titleHint == null || titleHint.isBlank())
                ? "Analytical Session"
                : titleHint.substring(0, Math.min(titleHint.length(), 100));

        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO conversations (workspace_id, tenant_id, conversation_id, principal_id, title, status)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE')
                    ON CONFLICT (workspace_id, tenant_id, conversation_id) DO UPDATE SET
                        updated_at = now()
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(convId)
                    .param(ctx.principalId())
                    .param(title)
                    .update();
            return null;
        });
        return convId;
    }

    public boolean conversationExists(RequestSecurityContext ctx, String conversationId) {
        return Boolean.TRUE.equals(tx.inTenantScope(ctx, true, () -> jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM conversations
                    WHERE workspace_id = ? AND tenant_id = ? AND conversation_id = ?
                )
                """)
                .param(ctx.workspaceId())
                .param(ctx.tenantId())
                .param(conversationId)
                .query(Boolean.class)
                .single()));
    }

    public void appendMessage(
            RequestSecurityContext ctx,
            String conversationId,
            String role,
            AgentRole agentRole,
            String content,
            List<String> packetRefs,
            String catalogRevision
    ) {
        String refsJson = objectMapper.writeValueAsString(packetRefs == null ? List.of() : packetRefs);
        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO conversation_messages (
                        workspace_id, tenant_id, message_id, conversation_id, role, agent_role,
                        content, packet_refs, catalog_revision
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?)
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param("msg_" + UUID.randomUUID())
                    .param(conversationId)
                    .param(role)
                    .param(agentRole.name())
                    .param(content)
                    .param(refsJson)
                    .param(catalogRevision)
                    .update();
            return null;
        });
    }

    public List<ConversationMessageRecord> loadRecentMessages(RequestSecurityContext ctx, String conversationId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 50));
        return tx.inTenantScope(ctx, true, () -> jdbcClient.sql("""
                SELECT message_id, role, agent_role, content, packet_refs::text, catalog_revision, created_at
                FROM conversation_messages
                WHERE workspace_id = ? AND tenant_id = ? AND conversation_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """)
                .param(ctx.workspaceId())
                .param(ctx.tenantId())
                .param(conversationId)
                .param(bounded)
                .query((rs, rowNum) -> new ConversationMessageRecord(
                        rs.getString("message_id"),
                        rs.getString("role"),
                        rs.getString("agent_role"),
                        rs.getString("content"),
                        objectMapper.readValue(rs.getString("packet_refs"), new TypeReference<List<String>>() {}),
                        rs.getString("catalog_revision"),
                        rs.getTimestamp("created_at").toInstant()
                ))
                .list());
    }

    public void recordObservation(
            RequestSecurityContext ctx,
            String conversationId,
            String obsKey,
            String obsValue,
            String unit,
            String artifactId,
            String evidenceId,
            String catalogRevision,
            Instant expiresAt
    ) {
        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO observation_ledger (
                        workspace_id, tenant_id, observation_id, conversation_id, obs_key, obs_value,
                        unit, as_of, artifact_id, evidence_id, catalog_revision, expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, now(), ?, ?, ?, ?)
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param("obs_" + UUID.randomUUID())
                    .param(conversationId)
                    .param(obsKey)
                    .param(obsValue)
                    .param(unit)
                    .param(artifactId)
                    .param(evidenceId)
                    .param(catalogRevision)
                    .param(Timestamp.from(expiresAt))
                    .update();
            return null;
        });
    }

    public List<ObservationEntry> loadValidObservations(
            RequestSecurityContext ctx,
            String conversationId,
            String activeCatalogRevision
    ) {
        return tx.inTenantScope(ctx, true, () -> jdbcClient.sql("""
                SELECT observation_id, obs_key, obs_value, unit, as_of, artifact_id, evidence_id, catalog_revision, expires_at
                FROM observation_ledger
                WHERE workspace_id = ?
                  AND tenant_id = ?
                  AND conversation_id = ?
                  AND catalog_revision = ?
                  AND expires_at > now()
                ORDER BY created_at DESC
                LIMIT 20
                """)
                .param(ctx.workspaceId())
                .param(ctx.tenantId())
                .param(conversationId)
                .param(activeCatalogRevision)
                .query((rs, rowNum) -> new ObservationEntry(
                        rs.getString("observation_id"),
                        rs.getString("obs_key"),
                        rs.getString("obs_value"),
                        rs.getString("unit"),
                        rs.getTimestamp("as_of").toInstant(),
                        rs.getString("artifact_id"),
                        rs.getString("evidence_id"),
                        rs.getString("catalog_revision"),
                        rs.getTimestamp("expires_at").toInstant()
                ))
                .list());
    }

    public void recordTurnRun(
            RequestSecurityContext ctx,
            String turnId,
            String conversationId,
            AgentRole routedRole,
            String status,
            PlanningPacket packet,
            ReviewAgentResponse review,
            List<AgentHopRecord> hops
    ) {
        String packetJson = objectMapper.writeValueAsString(packet);
        String reviewJson = objectMapper.writeValueAsString(review);
        String hopsJson = objectMapper.writeValueAsString(hops);

        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO agent_turn_runs (
                        workspace_id, tenant_id, turn_id, conversation_id, request_id,
                        routed_role, status, packet_json, review_json, trace_hops
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB))
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(turnId)
                    .param(conversationId)
                    .param(ctx.requestId())
                    .param(routedRole.name())
                    .param(status)
                    .param(packetJson)
                    .param(reviewJson)
                    .param(hopsJson)
                    .update();
            return null;
        });
    }
}
