package com.translator.runtime;

import com.translator.connector.DuckDbReadOnlyConnector;
import com.translator.execution.GovernedExecutionService;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryGenerationService;
import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.EvidencePreview;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Query-execution agent: compiles a typed StructuredQueryIntent via QueryGenerationService
 * (with at most one repair), optionally creates a FetchContract, and runs bounded execution
 * via GovernedExecutionService into EvidenceStore.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class QueryExecutionAgent {

    private final AgentConfigCacheService configCache;
    private final ToolAllowlistPolicy allowlistPolicy;
    private final QueryGenerationService queryGenerationService;
    private final GovernedExecutionService executionService;

    public QueryExecutionAgent(
            AgentConfigCacheService configCache,
            ToolAllowlistPolicy allowlistPolicy,
            QueryGenerationService queryGenerationService,
            GovernedExecutionService executionService
    ) {
        this.configCache = configCache;
        this.allowlistPolicy = allowlistPolicy;
        this.queryGenerationService = queryGenerationService;
        this.executionService = executionService;
    }

    public ExecutionOutcome execute(
            RequestSecurityContext ctx,
            String connectionId,
            String question,
            String scopeId,
            boolean inspectEngine,
            DuckDbReadOnlyConnector optionalDuckDb,
            List<AgentHopRecord> hops
    ) {
        long start = System.currentTimeMillis();
        ResolvedAgentRuntime runtime = configCache.resolve(ctx.workspaceId(), AgentRole.QUERY_EXECUTION);
        AgentConfigRecord config = runtime.config();

        allowlistPolicy.assertToolAllowed(config, ToolAllowlistPolicy.TOOL_COMPILE_QUERY, false);
        QueryArtifact finalArtifact = queryGenerationService.ask(ctx, connectionId, question, inspectEngine);
        hops.add(new AgentHopRecord(AgentRole.QUERY_EXECUTION, "compile_query_contract",
                finalArtifact.status().name(), System.currentTimeMillis() - start, "governed generation"));

        EvidencePreview preview = null;
        if (finalArtifact.status() == QueryStatus.READY && optionalDuckDb != null) {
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

    public record ExecutionOutcome(QueryArtifact artifact, EvidencePreview evidencePreview) {
    }
}
