package com.translator.runtime;

import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.rag.HybridRagService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.EvidencePreview;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import com.translator.runtime.ChatModelRouter.RoutedClient;
import com.translator.runtime.QueryExecutionAgent.ExecutionOutcome;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Planning agent: runs scoped catalog/RAG discovery via Spring AI ChatClient,
 * delegates compilation/execution to QueryExecutionAgent, validates the PlanningPacket,
 * and records ObservationLedger facts in server code.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class PlanningAgent {

    private final AgentConfigCacheService configCache;
    private final ToolAllowlistPolicy allowlistPolicy;
    private final ChatModelRouter modelRouter;
    private final HybridRagService ragService;
    private final QueryExecutionAgent queryExecutionAgent;
    private final ConversationMemoryRepository memoryRepo;

    public PlanningAgent(
            AgentConfigCacheService configCache,
            ToolAllowlistPolicy allowlistPolicy,
            ChatModelRouter modelRouter,
            HybridRagService ragService,
            QueryExecutionAgent queryExecutionAgent,
            ConversationMemoryRepository memoryRepo
    ) {
        this.configCache = configCache;
        this.allowlistPolicy = allowlistPolicy;
        this.modelRouter = modelRouter;
        this.ragService = ragService;
        this.queryExecutionAgent = queryExecutionAgent;
        this.memoryRepo = memoryRepo;
    }

    public PlanningPacket planAndExecute(
            RequestSecurityContext ctx,
            String conversationId,
            String connectionId,
            String question,
            boolean inspectEngine,
            DuckDbReadOnlyConnector optionalDuckDb,
            List<AgentHopRecord> hops
    ) {
        long start = System.currentTimeMillis();
        String scopeId = "pl_" + UUID.randomUUID();
        ResolvedAgentRuntime runtime = configCache.resolve(ctx.workspaceId(), AgentRole.PLANNING);
        AgentConfigRecord config = runtime.config();
        RoutedClient routed = modelRouter.resolveClient(ctx,runtime);

        List<RetrievedHit> collectedHits = new ArrayList<>();
        ToolCallback ragTool = FunctionToolCallback.builder(
                        ToolAllowlistPolicy.TOOL_SEARCH_RAG,
                        (SearchInput input, ToolContext toolContext) -> {
                            allowlistPolicy.assertToolAllowed(config, ToolAllowlistPolicy.TOOL_SEARCH_RAG, false);
                            RequestSecurityContext bound = (RequestSecurityContext) toolContext.getContext()
                                    .get(PlanningToolAdvisor.CTX_SECURITY);
                            List<RetrievedHit> hits = ragService.searchScoped(bound, input.query(), 8);
                            collectedHits.addAll(hits);
                            return hits;
                        })
                .description("Searches approved workspace catalog items and scoped RAG documents.")
                .inputType(SearchInput.class)
                .build();

        String planNote = routed.chatClient().prompt()
                .system(config.systemPrompt())
                .user("Plan discovery for question: " + question)
                .advisors(new PlanningToolAdvisor(AgentRole.PLANNING, ctx, scopeId, false))
                .tools(ragTool)
                .toolContext(Map.of(
                        PlanningToolAdvisor.CTX_SECURITY, ctx,
                        PlanningToolAdvisor.CTX_SCOPE_ID, scopeId
                ))
                .call()
                .content();

        if (collectedHits.isEmpty()) {
            collectedHits.addAll(ragService.searchScoped(ctx, question, 8));
        }

        hops.add(new AgentHopRecord(
                AgentRole.PLANNING,
                "plan_discovery",
                "READY",
                System.currentTimeMillis() - start,
                "provider=" + routed.providerName() + ", hits=" + collectedHits.size() + ", note=" + truncate(planNote)
        ));

        ExecutionOutcome outcome = queryExecutionAgent.execute(
                ctx, connectionId, question, scopeId, inspectEngine, optionalDuckDb, hops
        );

        return validateAndPackage(ctx, conversationId, connectionId, outcome, collectedHits, hops);
    }

    private PlanningPacket validateAndPackage(
            RequestSecurityContext ctx,
            String conversationId,
            String connectionId,
            ExecutionOutcome outcome,
            List<RetrievedHit> hits,
            List<AgentHopRecord> hops
    ) {
        long start = System.currentTimeMillis();
        String canonicalScope = ctx.workspaceId() + "/" + ctx.tenantId() + " (" + connectionId + ")";
        QueryArtifact artifact = outcome.artifact();
        EvidencePreview preview = outcome.evidencePreview();

        if (artifact == null) {
            hops.add(new AgentHopRecord(
                    AgentRole.PLANNING,
                    "validate_packet",
                    "CLARIFICATION_REQUIRED",
                    System.currentTimeMillis() - start,
                    "No QueryArtifact returned by query-execution"
            ));
            return new PlanningPacket(
                    "CLARIFICATION_REQUIRED",
                    canonicalScope,
                    List.of(),
                    null,
                    null,
                    List.of(),
                    List.of("Unable to resolve an approved QueryContract for this request")
            );
        }

        List<String> facts = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        List<String> observations = new ArrayList<>();

        if (artifact.status() == QueryStatus.READY) {
            facts.add("Compiled governed " + artifact.dialect() + " artifact " + artifact.artifactId());
            if (preview != null) {
                facts.add("Fetched " + preview.fetchedRows() + " rows into EvidenceStore " + preview.evidenceId()
                        + " (" + preview.completenessStatus() + ")");
            }
            for (RetrievedHit hit : hits) {
                observations.add(hit.scopeKind() + ":" + hit.itemId());
            }
            memoryRepo.recordObservation(
                    ctx,
                    conversationId,
                    "last_query_artifact",
                    artifact.artifactId(),
                    "ARTIFACT_REF",
                    artifact.artifactId(),
                    preview != null ? preview.evidenceId() : null,
                    artifact.catalogRevision(),
                    Instant.now().plus(24, ChronoUnit.HOURS)
            );
        } else {
            limitations.add(artifact.reason() != null ? artifact.reason() : "Status: " + artifact.status());
        }

        hops.add(new AgentHopRecord(
                AgentRole.PLANNING,
                "validate_packet",
                artifact.status().name(),
                System.currentTimeMillis() - start,
                "Validated artifact " + artifact.artifactId()
        ));

        return new PlanningPacket(
                artifact.status().name(),
                canonicalScope,
                facts,
                artifact,
                preview,
                observations,
                limitations
        );
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 60 ? s : s.substring(0, 60);
    }

    public record SearchInput(String query) {
    }
}
