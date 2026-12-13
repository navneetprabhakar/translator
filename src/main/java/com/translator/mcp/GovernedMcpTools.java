package com.translator.mcp;

import com.translator.analysis.MetricsAnalyserService.DecompositionResult;
import com.translator.analysis.MetricsAnalyserService;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryGenerationService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.rag.HybridRagService;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Authenticated MCP Server tools exposed over WebMVC SSE for external MCP clients.
 * Workspace and tenant identifiers are bound out-of-band via McpSecurityContextExtractor
 * and are intentionally absent from every MCP tool parameter schema.
 *
 * @author navneet.prabhakar
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "spring.ai.mcp.server.enabled", havingValue = "true")
public class GovernedMcpTools {

    private final McpSecurityContextExtractor contextExtractor;
    private final HybridRagService ragService;
    private final QueryGenerationService queryGenerationService;
    private final MetricsAnalyserService metricsAnalyser;

    public GovernedMcpTools(
            McpSecurityContextExtractor contextExtractor,
            HybridRagService ragService,
            QueryGenerationService queryGenerationService,
            MetricsAnalyserService metricsAnalyser
    ) {
        this.contextExtractor = contextExtractor;
        this.ragService = ragService;
        this.queryGenerationService = queryGenerationService;
        this.metricsAnalyser = metricsAnalyser;
    }

    @McpTool(name = "kg_resolve_intent", description = "Search approved workspace catalog items and scoped RAG context.")
    public List<RetrievedHit> resolveIntent(
            @McpToolParam(description = "Natural language query or catalog term") String query,
            @McpToolParam(required = false, description = "Maximum number of hits") Integer maxResults
    ) {
        RequestSecurityContext ctx = contextExtractor.requireCurrentContext();
        int limit = maxResults != null ? maxResults : 10;
        return ragService.searchScoped(ctx, query, limit);
    }

    @McpTool(name = "compile_query_contract", description = "Compile a typed StructuredQueryIntent into a governed PostgreSQL QueryArtifact.")
    public QueryArtifact compileQueryContract(
            @McpToolParam(description = "Target connection profile ID") String connectionId,
            @McpToolParam(description = "Typed structured query intent") StructuredQueryIntent intent,
            @McpToolParam(required = false, description = "Run non-executing EXPLAIN check") Boolean inspectEngine
    ) {
        RequestSecurityContext ctx = contextExtractor.requireCurrentContext();
        return queryGenerationService.generate(ctx, connectionId, intent, Boolean.TRUE.equals(inspectEngine));
    }

    @McpTool(name = "kg_compute_metric_contribution", description = "Compute deterministic DECIMAL128 additive factor decomposition.")
    public DecompositionResult computeAdditiveContribution(
            @McpToolParam(description = "Factor coefficients") Map<String, BigDecimal> coefficients,
            @McpToolParam(required = false, description = "Optional constant term") BigDecimal constantTerm,
            @McpToolParam(description = "Baseline factor values") Map<String, BigDecimal> baseline,
            @McpToolParam(description = "Incident factor values") Map<String, BigDecimal> incident
    ) {
        contextExtractor.requireCurrentContext();
        return metricsAnalyser.decomposeAdditiveExact(coefficients, constantTerm, baseline, incident);
    }

    @McpTool(name = "get_current_datetime", description = "Return server UTC timestamp for temporal grounding.")
    public Map<String, String> currentDatetime() {
        contextExtractor.requireCurrentContext();
        Instant now = Instant.now();
        return Map.of(
                "utcNow", DateTimeFormatter.ISO_INSTANT.format(now),
                "utcDate", now.atOffset(ZoneOffset.UTC).toLocalDate().toString()
        );
    }
}
