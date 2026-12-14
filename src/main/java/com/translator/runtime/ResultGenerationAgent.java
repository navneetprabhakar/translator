package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import com.translator.runtime.AgentContracts.ReviewAgentResponse;
import com.translator.runtime.AgentContracts.ReviewDecision;
import com.translator.runtime.ChatModelRouter.RoutedClient;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Egress result-generation gate with zero data tools.
 * Reviews finalized packets and guarantees model output never drops or alters
 * server-owned QueryArtifact or EvidenceStore references.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class ResultGenerationAgent {

    private final AgentConfigCacheService configCache;
    private final ChatModelRouter modelRouter;

    public ResultGenerationAgent(AgentConfigCacheService configCache, ChatModelRouter modelRouter) {
        this.configCache = configCache;
        this.modelRouter = modelRouter;
    }

    public ReviewAgentResponse review(
            RequestSecurityContext ctx,
            PlanningPacket packet,
            List<AgentHopRecord> hops
    ) {
        long start = System.currentTimeMillis();
        ResolvedAgentRuntime runtime = configCache.resolve(ctx.workspaceId(), AgentRole.RESULT_GENERATION);
        AgentConfigRecord config = runtime.config();
        String deterministicSummary = buildDeterministicSummary(packet);

        if ("INCONCLUSIVE".equals(packet.status()) || "CLARIFICATION_REQUIRED".equals(packet.status())) {
            hops.add(new AgentHopRecord(
                    AgentRole.RESULT_GENERATION,
                    "egress_review",
                    "ALLOW",
                    System.currentTimeMillis() - start,
                    "Deterministic egress pass"
            ));
            return new ReviewAgentResponse(ReviewDecision.ALLOW, true, "Deterministic egress pass", deterministicSummary);
        }

        try {
            RoutedClient routed = modelRouter.resolveClient(ctx,runtime);
            ReviewOutput output = routed.chatClient().prompt()
                    .system(config.systemPrompt())
                    .user("""
                            Status: %s
                            Scope: %s
                            Facts: %s
                            ArtifactId: %s
                            EvidenceId: %s
                            """.formatted(
                            packet.status(),
                            packet.canonicalScope(),
                            packet.summaryFacts(),
                            packet.queryArtifact() != null ? packet.queryArtifact().artifactId() : "NONE",
                            packet.evidencePreview() != null ? packet.evidencePreview().evidenceId() : "NONE"
                    ))
                    .call()
                    .entity(ReviewOutput.class);

            if (output == null || output.decision() == null) {
                return fallbackAllow(hops, start, deterministicSummary, "Null model review output");
            }
            if (output.decision() == ReviewDecision.DENY) {
                hops.add(new AgentHopRecord(
                        AgentRole.RESULT_GENERATION,
                        "egress_review",
                        "DENY",
                        System.currentTimeMillis() - start,
                        output.reason()
                ));
                return new ReviewAgentResponse(ReviewDecision.DENY, true, output.reason(), "Blocked by egress policy.");
            }
            String safeSummary = validatePreservedReferences(packet, output.summary(), deterministicSummary);
            hops.add(new AgentHopRecord(
                    AgentRole.RESULT_GENERATION,
                    "egress_review",
                    output.decision().name(),
                    System.currentTimeMillis() - start,
                    output.reason()
            ));
            return new ReviewAgentResponse(output.decision(), true, output.reason(), safeSummary);
        } catch (Exception ex) {
            return fallbackAllow(hops, start, deterministicSummary, "Fallback deterministic review: " + ex.getMessage());
        }
    }

    static String validatePreservedReferences(PlanningPacket packet, String candidate, String fallback) {
        if (candidate == null || candidate.isBlank()) {
            return fallback;
        }
        if (packet.queryArtifact() != null && !candidate.contains(packet.queryArtifact().artifactId())) {
            return fallback;
        }
        if (packet.evidencePreview() != null && !candidate.contains(packet.evidencePreview().evidenceId())) {
            return fallback;
        }
        return candidate;
    }

    static String buildDeterministicSummary(PlanningPacket packet) {
        StringBuilder sb = new StringBuilder("Status=").append(packet.status());
        if (packet.queryArtifact() != null) {
            sb.append(" | Artifact=").append(packet.queryArtifact().artifactId());
        }
        if (packet.evidencePreview() != null) {
            sb.append(" | Evidence=").append(packet.evidencePreview().evidenceId())
                    .append(" (rows=").append(packet.evidencePreview().fetchedRows()).append(")");
        }
        if (!packet.limitations().isEmpty()) {
            sb.append(" | ").append(String.join("; ", packet.limitations()));
        }
        return sb.toString();
    }

    private static ReviewAgentResponse fallbackAllow(
            List<AgentHopRecord> hops,
            long start,
            String summary,
            String reason
    ) {
        hops.add(new AgentHopRecord(
                AgentRole.RESULT_GENERATION,
                "egress_review",
                "ALLOW",
                System.currentTimeMillis() - start,
                reason
        ));
        return new ReviewAgentResponse(ReviewDecision.ALLOW, true, reason, summary);
    }

    public record ReviewOutput(ReviewDecision decision, String reason, String summary) {
    }
}
