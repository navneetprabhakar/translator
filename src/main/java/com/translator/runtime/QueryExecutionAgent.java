package com.translator.runtime;

import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.execution.GovernedExecutionService;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryGenerationService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.EvidencePreview;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import com.translator.runtime.ChatModelRouter.RoutedClient;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Query-execution agent: compiles a typed StructuredQueryIntent via QueryGenerationService
 * (with at most one repair), optionally creates a FetchContract, and runs bounded execution
 * via GovernedExecutionService into EvidenceStore.
 *
 * @author navneet.prabhakar
 */
@Service
public class QueryExecutionAgent {

    private final AgentConfigCacheService configCache;
    private final ToolAllowlistPolicy allowlistPolicy;
    private final ChatModelRouter modelRouter;
    private final QueryGenerationService queryGenerationService;
    private final GovernedExecutionService executionService;

    public QueryExecutionAgent(
            AgentConfigCacheService configCache,
            ToolAllowlistPolicy allowlistPolicy,
            ChatModelRouter modelRouter,
            QueryGenerationService queryGenerationService,
            GovernedExecutionService executionService
    ) {
        this.configCache = configCache;
        this.allowlistPolicy = allowlistPolicy;
        this.modelRouter = modelRouter;
        this.queryGenerationService = queryGenerationService;
        this.executionService = executionService;
    }

    public ExecutionOutcome execute(
            RequestSecurityContext ctx,
            String connectionId,
            String question,
            List<RetrievedHit> ragHits,
            String scopeId,
            boolean inspectEngine,
            DuckDbReadOnlyConnector optionalDuckDb,
            List<AgentHopRecord> hops
    ) {
        long start = System.currentTimeMillis();
        ResolvedAgentRuntime runtime = configCache.resolve(ctx.workspaceId(), AgentRole.QUERY_EXECUTION);
        AgentConfigRecord config = runtime.config();
        RoutedClient routed = modelRouter.resolveClient(ctx,runtime);

        String ragContext = ragHits.stream()
                .map(h -> "[" + h.scopeKind() + ":" + h.itemId() + "] " + h.title() + " -> " + h.snippet())
                .collect(Collectors.joining("\n"));

        AtomicReference<QueryArtifact> compiledRef = new AtomicReference<>();
        QueryArtifact firstAttempt = runCompileAttempt(
                routed, ctx, config, connectionId, question, ragContext, scopeId, inspectEngine, null, compiledRef
        );

        hops.add(new AgentHopRecord(
                AgentRole.QUERY_EXECUTION,
                "compile_query_contract",
                firstAttempt != null ? firstAttempt.status().name() : "NO_TOOL_CALL",
                System.currentTimeMillis() - start,
                "provider=" + routed.providerName() + ", model=" + routed.modelId()
        ));

        QueryArtifact finalArtifact = firstAttempt;
        if (firstAttempt != null && firstAttempt.status() == QueryStatus.CLARIFICATION_REQUIRED && firstAttempt.reason() != null) {
            long repairStart = System.currentTimeMillis();
            compiledRef.set(null);
            QueryArtifact repaired = runCompileAttempt(
                    routed, ctx, config, connectionId, question, ragContext, scopeId, inspectEngine,
                    "Previous compile failed: " + firstAttempt.reason() + ". Fix the StructuredQueryIntent.",
                    compiledRef
            );
            hops.add(new AgentHopRecord(
                    AgentRole.QUERY_EXECUTION,
                    "compile_query_contract_repair",
                    repaired != null ? repaired.status().name() : "NO_TOOL_CALL",
                    System.currentTimeMillis() - repairStart,
                    repaired != null ? repaired.reason() : "No repair output"
            ));
            if (repaired != null) {
                finalArtifact = repaired;
            }
        }

        EvidencePreview preview = null;
        if (finalArtifact != null && finalArtifact.status() == QueryStatus.READY && optionalDuckDb != null) {
            long execStart = System.currentTimeMillis();
            String fetchRef = executionService.createFetchContract(ctx, finalArtifact, scopeId, connectionId, 24);
            preview = executionService.executeDuckDb(ctx, optionalDuckDb, fetchRef, finalArtifact, 1000);
            hops.add(new AgentHopRecord(
                    AgentRole.QUERY_EXECUTION,
                    "execute_fetch_contract",
                    preview.completenessStatus(),
                    System.currentTimeMillis() - execStart,
                    "evidenceId=" + preview.evidenceId() + ", rows=" + preview.fetchedRows()
            ));
        }

        return new ExecutionOutcome(finalArtifact, preview);
    }

    private QueryArtifact runCompileAttempt(
            RoutedClient routed,
            RequestSecurityContext ctx,
            AgentConfigRecord config,
            String connectionId,
            String question,
            String ragContext,
            String scopeId,
            boolean inspectEngine,
            String repairNote,
            AtomicReference<QueryArtifact> capture
    ) {
        ToolCallback compileTool = FunctionToolCallback.builder(
                        ToolAllowlistPolicy.TOOL_COMPILE_QUERY,
                        (StructuredQueryIntent intent, ToolContext toolContext) -> {
                            allowlistPolicy.assertToolAllowed(config, ToolAllowlistPolicy.TOOL_COMPILE_QUERY, false);
                            RequestSecurityContext bound = (RequestSecurityContext) toolContext.getContext()
                                    .get(PlanningToolAdvisor.CTX_SECURITY);
                            if (bound == null) {
                                throw new SecurityException("Missing out-of-band RequestSecurityContext");
                            }
                            QueryArtifact artifact = queryGenerationService.generate(bound, connectionId, intent, inspectEngine);
                            capture.set(artifact);
                            return artifact;
                        })
                .description("Compiles a typed StructuredQueryIntent against the active CatalogSnapshot and returns a QueryArtifact.")
                .inputType(StructuredQueryIntent.class)
                .toolMetadata(ToolMetadata.builder()
                        .returnDirect(config.returnDirectTools().contains(ToolAllowlistPolicy.TOOL_COMPILE_QUERY))
                        .build())
                .build();

        StringBuilder prompt = new StringBuilder()
                .append("Grounded catalog context:\n")
                .append(ragContext.isEmpty() ? "(none)" : ragContext)
                .append("\n\nQuestion: ")
                .append(question);
        if (repairNote != null) {
            prompt.append("\n\nRepair instruction: ").append(repairNote);
        }

        routed.chatClient().prompt()
                .system(config.systemPrompt())
                .user(prompt.toString())
                .advisors(new PlanningToolAdvisor(AgentRole.QUERY_EXECUTION, ctx, scopeId, false))
                .tools(compileTool)
                .toolContext(Map.of(
                        PlanningToolAdvisor.CTX_SECURITY, ctx,
                        PlanningToolAdvisor.CTX_SCOPE_ID, scopeId
                ))
                .call()
                .content();

        return capture.get();
    }

    public record ExecutionOutcome(QueryArtifact artifact, EvidencePreview evidencePreview) {
    }
}
