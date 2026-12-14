package com.translator.runtime;

import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.ConversationMessageRecord;
import com.translator.runtime.AgentContracts.ObservationEntry;
import com.translator.runtime.AgentContracts.OrchestratorTurnResult;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import com.translator.runtime.AgentContracts.ReviewAgentResponse;
import com.translator.runtime.ChatModelRouter.RoutedClient;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Single-hop 5-role Spring AI Multi-Agent Orchestrator.
 * Routes turns once via returnDirect tools (`plan_request`, `investigate_metric`),
 * enforces cached workspace policies and allowlists, and persists turn state in PostgreSQL.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class MultiAgentOrchestratorService {

    private final AgentConfigCacheService configCache;
    private final ToolAllowlistPolicy allowlistPolicy;
    private final ChatModelRouter modelRouter;
    private final ConversationMemoryRepository memoryRepo;
    private final CatalogAuthoringRepository catalogRepo;
    private final PlanningAgent planningAgent;
    private final RcaAgent rcaAgent;
    private final ResultGenerationAgent resultAgent;

    public MultiAgentOrchestratorService(
            AgentConfigCacheService configCache,
            ToolAllowlistPolicy allowlistPolicy,
            ChatModelRouter modelRouter,
            ConversationMemoryRepository memoryRepo,
            CatalogAuthoringRepository catalogRepo,
            PlanningAgent planningAgent,
            RcaAgent rcaAgent,
            ResultGenerationAgent resultAgent
    ) {
        this.configCache = configCache;
        this.allowlistPolicy = allowlistPolicy;
        this.modelRouter = modelRouter;
        this.memoryRepo = memoryRepo;
        this.catalogRepo = catalogRepo;
        this.planningAgent = planningAgent;
        this.rcaAgent = rcaAgent;
        this.resultAgent = resultAgent;
    }

    public OrchestratorTurnResult executeTurn(
            RequestSecurityContext ctx,
            String requestedConversationId,
            String connectionId,
            String question,
            boolean inspectEngine
    ) {
        return executeTurnWithProgress(ctx, requestedConversationId, connectionId, question, inspectEngine, null, e -> {
        });
    }

    public OrchestratorTurnResult executeTurnWithProgress(
            RequestSecurityContext ctx,
            String requestedConversationId,
            String connectionId,
            String question,
            boolean inspectEngine,
            DuckDbReadOnlyConnector optionalDuckDb,
            Consumer<TurnProgressEvent> progressSink
    ) {
        long turnStart = System.currentTimeMillis();
        String turnId = "turn_" + UUID.randomUUID();
        String conversationId = memoryRepo.ensureConversation(ctx, requestedConversationId, question);
        String activeRevision = catalogRepo.loadActiveSnapshot(ctx.workspaceId())
                .map(CompiledCatalog::catalogRevision)
                .orElse("NONE");

        progressSink.accept(new TurnProgressEvent("ROUTING", turnId, conversationId, "Loading scoped history and agent cache"));

        List<ConversationMessageRecord> history = memoryRepo.loadRecentMessages(ctx, conversationId, 6);
        List<ObservationEntry> observations = "NONE".equals(activeRevision)
                ? List.of()
                : memoryRepo.loadValidObservations(ctx, conversationId, activeRevision);

        memoryRepo.appendMessage(ctx, conversationId, "USER", AgentRole.ORCHESTRATOR, question, List.of(), activeRevision);

        ResolvedAgentRuntime runtime = configCache.resolve(ctx.workspaceId(), AgentRole.ORCHESTRATOR);
        AgentConfigRecord config = runtime.config();
        RoutedClient routed = modelRouter.resolveClient(ctx,runtime);

        List<AgentHopRecord> hops = new ArrayList<>();
        AtomicReference<PlanningPacket> capturedPacket = new AtomicReference<>();
        AtomicReference<AgentRole> routedRole = new AtomicReference<>(AgentRole.ORCHESTRATOR);
        String scopeId = "orch_" + UUID.randomUUID();

        ToolCallback planTool = FunctionToolCallback.builder(
                        ToolAllowlistPolicy.TOOL_PLAN_REQUEST,
                        (RouteInput input, ToolContext toolContext) -> {
                            allowlistPolicy.assertToolAllowed(config, ToolAllowlistPolicy.TOOL_PLAN_REQUEST, false);
                            RequestSecurityContext bound = (RequestSecurityContext) toolContext.getContext()
                                    .get(PlanningToolAdvisor.CTX_SECURITY);
                            if (bound == null) {
                                throw new SecurityException("Missing server-bound RequestSecurityContext");
                            }
                            routedRole.set(AgentRole.PLANNING);
                            progressSink.accept(new TurnProgressEvent("PLANNING", turnId, conversationId, "Running planning and query-execution agents"));
                            String effectiveQuestion = isBlank(input.refinedQuestion()) ? question : input.refinedQuestion();
                            PlanningPacket packet = planningAgent.planAndExecute(
                                    bound, conversationId, connectionId, effectiveQuestion, inspectEngine, optionalDuckDb, hops
                            );
                            capturedPacket.set(packet);
                            return packet;
                        })
                .description("Routes SQL generation, catalog discovery, and data fetch questions to PlanningAgent.")
                .inputType(RouteInput.class)
                .toolMetadata(ToolMetadata.builder()
                        .returnDirect(config.returnDirectTools().contains(ToolAllowlistPolicy.TOOL_PLAN_REQUEST))
                        .build())
                .build();

        ToolCallback rcaTool = FunctionToolCallback.builder(
                        ToolAllowlistPolicy.TOOL_INVESTIGATE_METRIC,
                        (RouteInput input, ToolContext toolContext) -> {
                            allowlistPolicy.assertToolAllowed(config, ToolAllowlistPolicy.TOOL_INVESTIGATE_METRIC, false);
                            RequestSecurityContext bound = (RequestSecurityContext) toolContext.getContext()
                                    .get(PlanningToolAdvisor.CTX_SECURITY);
                            if (bound == null) {
                                throw new SecurityException("Missing server-bound RequestSecurityContext");
                            }
                            routedRole.set(AgentRole.RCA);
                            progressSink.accept(new TurnProgressEvent("RCA", turnId, conversationId, "Running governed RCA boundary"));
                            String effectiveQuestion = isBlank(input.refinedQuestion()) ? question : input.refinedQuestion();
                            PlanningPacket packet = rcaAgent.investigate(bound, connectionId, effectiveQuestion, hops);
                            capturedPacket.set(packet);
                            return packet;
                        })
                .description("Routes metric movement and root-cause analysis questions to RcaAgent.")
                .inputType(RouteInput.class)
                .toolMetadata(ToolMetadata.builder()
                        .returnDirect(config.returnDirectTools().contains(ToolAllowlistPolicy.TOOL_INVESTIGATE_METRIC))
                        .build())
                .build();

        String directText = routed.chatClient().prompt()
                .system(config.systemPrompt())
                .user(buildOrchestratorPrompt(question, history, observations))
                .advisors(new PlanningToolAdvisor(AgentRole.ORCHESTRATOR, ctx, scopeId, false))
                .tools(planTool, rcaTool)
                .toolContext(Map.of(
                        PlanningToolAdvisor.CTX_SECURITY, ctx,
                        PlanningToolAdvisor.CTX_SCOPE_ID, scopeId
                ))
                .call()
                .content();

        hops.add(0, new AgentHopRecord(
                AgentRole.ORCHESTRATOR,
                "route_turn",
                routedRole.get().name(),
                System.currentTimeMillis() - turnStart,
                "provider=" + routed.providerName() + ", returnDirect=" + (capturedPacket.get() != null)
        ));

        PlanningPacket packet = capturedPacket.get();
        if (packet == null) {
            packet = new PlanningPacket(
                    "CLARIFICATION_REQUIRED",
                    ctx.workspaceId() + "/" + ctx.tenantId(),
                    List.of(),
                    null,
                    null,
                    List.of(),
                    List.of(isBlank(directText) ? "Clarification required to route request" : directText)
            );
        }

        progressSink.accept(new TurnProgressEvent("REVIEWING", turnId, conversationId, "Running result-generation egress review"));
        ReviewAgentResponse review = resultAgent.review(ctx, packet, hops);

        if (review.decision() == AgentContracts.ReviewDecision.DENY) {
            packet = new PlanningPacket(
                    "DENIED",
                    packet.canonicalScope(),
                    List.of(),
                    null,
                    null,
                    List.of(),
                    List.of(review.reason() != null ? review.reason() : "Withheld by egress policy")
            );
        }

        String runStatus = switch (packet.status()) {
            case "READY" -> "COMPLETED";
            case "DENIED" -> "DENIED";
            case "CLARIFICATION_REQUIRED", "INCONCLUSIVE", "UNSUPPORTED" -> "CLARIFICATION_REQUIRED";
            default -> "FAILED";
        };

        List<String> packetRefs = new ArrayList<>();
        if (packet.queryArtifact() != null) {
            packetRefs.add(packet.queryArtifact().artifactId());
        }
        if (packet.evidencePreview() != null) {
            packetRefs.add(packet.evidencePreview().evidenceId());
        }

        memoryRepo.appendMessage(
                ctx, conversationId, "ASSISTANT", routedRole.get(), review.renderedSummary(), packetRefs, activeRevision
        );
        memoryRepo.recordTurnRun(ctx, turnId, conversationId, routedRole.get(), runStatus, packet, review, hops);

        progressSink.accept(new TurnProgressEvent("FINAL_PACKET", turnId, conversationId, review.renderedSummary()));
        return new OrchestratorTurnResult(turnId, conversationId, routedRole.get(), packet, review, hops);
    }

    private static String buildOrchestratorPrompt(
            String question,
            List<ConversationMessageRecord> history,
            List<ObservationEntry> observations
    ) {
        String historyText = history.isEmpty() ? "(none)" : history.stream()
                .map(m -> m.role() + ": " + m.content())
                .collect(Collectors.joining("\n"));
        String obsText = observations.isEmpty() ? "(none)" : observations.stream()
                .map(o -> o.obsKey() + "=" + o.obsValue() + " (rev=" + o.catalogRevision() + ")")
                .collect(Collectors.joining("\n"));
        return """
                PRIOR CONVERSATION:
                %s

                PRIOR COMPUTED OBSERVATIONS:
                %s

                USER QUESTION:
                %s
                """.formatted(historyText, obsText, question);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    public record RouteInput(String refinedQuestion) {
    }

    public record TurnProgressEvent(String stage, String turnId, String conversationId, String detail) {
    }
}
