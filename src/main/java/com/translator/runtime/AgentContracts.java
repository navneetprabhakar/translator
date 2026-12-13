package com.translator.runtime;

import com.translator.query.QueryContractModels.QueryArtifact;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable contracts, roles, configuration records, and packet schemas
 * for the Spring AI multi-agent orchestrator.
 *
 * @author navneet.prabhakar
 */
public final class AgentContracts {

    private AgentContracts() {
    }

    public enum AgentRole {
        ORCHESTRATOR("orchestrator"),
        PLANNING("planning"),
        QUERY_EXECUTION("query-execution"),
        RCA("rca"),
        RESULT_GENERATION("result-generation");

        private final String configKey;

        AgentRole(String configKey) {
            this.configKey = configKey;
        }

        public String configKey() {
            return configKey;
        }
    }

    public enum ProviderType {
        OPENAI, ANTHROPIC
    }

    public enum ReviewDecision {
        ALLOW, REDACT, DENY
    }

    public record ProviderConfigRecord(
            String workspaceId,
            String providerId,
            ProviderType provider,
            String endpointUrl,
            boolean enabled
    ) {
    }

    public record LlmRouteRecord(
            String workspaceId,
            String routeId,
            int version,
            String taskKind,
            String providerId,
            String modelId,
            String fallbackRoute,
            int deadlineSeconds,
            boolean active
    ) {
    }

    public record AgentConfigRecord(
            String workspaceId,
            AgentRole role,
            int version,
            String routeId,
            int routeVersion,
            String systemPrompt,
            Set<String> allowedTools,
            Set<String> returnDirectTools,
            boolean active
    ) {
        public AgentConfigRecord {
            allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
            returnDirectTools = returnDirectTools == null ? Set.of() : Set.copyOf(returnDirectTools);
        }
    }

    public record ResolvedAgentRuntime(
            AgentConfigRecord config,
            LlmRouteRecord route,
            ProviderConfigRecord provider
    ) {
    }

    public record EvidencePreview(
            String evidenceId,
            String executionRef,
            String completenessStatus,
            int fetchedRows,
            List<String> columns,
            List<Map<String, Object>> previewRows
    ) {
        public EvidencePreview {
            columns = columns == null ? List.of() : List.copyOf(columns);
            previewRows = previewRows == null ? List.of() : List.copyOf(previewRows);
        }
    }

    public record AgentHopRecord(
            AgentRole role,
            String action,
            String status,
            long durationMs,
            String detail
    ) {
    }

    public record PlanningPacket(
            String status,
            String canonicalScope,
            List<String> summaryFacts,
            QueryArtifact queryArtifact,
            EvidencePreview evidencePreview,
            List<String> reusableObservations,
            List<String> limitations
    ) {
        public PlanningPacket {
            summaryFacts = summaryFacts == null ? List.of() : List.copyOf(summaryFacts);
            reusableObservations = reusableObservations == null ? List.of() : List.copyOf(reusableObservations);
            limitations = limitations == null ? List.of() : List.copyOf(limitations);
        }
    }

    public record ReviewAgentResponse(
            ReviewDecision decision,
            boolean successful,
            String reason,
            String renderedSummary
    ) {
    }

    public record OrchestratorTurnResult(
            String turnId,
            String conversationId,
            AgentRole routedRole,
            PlanningPacket packet,
            ReviewAgentResponse review,
            List<AgentHopRecord> hops
    ) {
        public OrchestratorTurnResult {
            hops = hops == null ? List.of() : List.copyOf(hops);
        }
    }

    public record ConversationMessageRecord(
            String messageId,
            String role,
            String agentRole,
            String content,
            List<String> packetRefs,
            String catalogRevision,
            Instant createdAt
    ) {
        public ConversationMessageRecord {
            packetRefs = packetRefs == null ? List.of() : List.copyOf(packetRefs);
        }
    }

    public record ObservationEntry(
            String observationId,
            String obsKey,
            String obsValue,
            String unit,
            Instant asOf,
            String artifactId,
            String evidenceId,
            String catalogRevision,
            Instant expiresAt
    ) {
    }
}
