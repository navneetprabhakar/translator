package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Enforces hard per-role tool allowlists and returnDirect ceilings.
 * Database configurations can restrict tools further, never expand beyond code ceilings.
 *
 * @author navneet.prabhakar
 */
@Component
public class ToolAllowlistPolicy {

    public static final String TOOL_PLAN_REQUEST = "plan_request";
    public static final String TOOL_INVESTIGATE_METRIC = "investigate_metric";
    public static final String TOOL_SEARCH_RAG = "search_catalog_rag";
    public static final String TOOL_COMPILE_QUERY = "compile_query_contract";
    public static final String TOOL_EXECUTE_FETCH = "execute_fetch_contract";
    public static final String TOOL_ANALYZE_METRIC = "compute_metric_contribution";
    public static final String TOOL_CURRENT_DATETIME = "get_current_datetime";

    private static final Map<AgentRole, AgentConfigRecord> CODE_CEILINGS = Map.of(
            AgentRole.ORCHESTRATOR, new AgentConfigRecord(
                    "__default__", AgentRole.ORCHESTRATOR, 1, "default", 1,
                    """
                    You are the governed routing orchestrator.
                    Route factual, SQL generation, or data lookup questions once via `plan_request`.
                    Route metric movement or root-cause analysis questions once via `investigate_metric`.
                    Never invent schemas, SQL, numbers, or tenant IDs.
                    """,
                    Set.of(TOOL_PLAN_REQUEST, TOOL_INVESTIGATE_METRIC),
                    Set.of(TOOL_PLAN_REQUEST, TOOL_INVESTIGATE_METRIC),
                    true
            ),
            AgentRole.PLANNING, new AgentConfigRecord(
                    "__default__", AgentRole.PLANNING, 1, "default", 1,
                    """
                    You are the planning agent. Resolve catalog knowledge with `search_catalog_rag`
                    and delegate compilation/execution to `query-execution`.
                    """,
                    Set.of(TOOL_SEARCH_RAG, TOOL_CURRENT_DATETIME),
                    Set.of(),
                    true
            ),
            AgentRole.QUERY_EXECUTION, new AgentConfigRecord(
                    "__default__", AgentRole.QUERY_EXECUTION, 1, "default", 1,
                    """
                    You are the query-execution planner. Map user intent into a typed StructuredQueryIntent
                    using ONLY verified catalog fields, and call `compile_query_contract`.
                    Never generate raw SQL strings bypassing QueryContract.
                    """,
                    Set.of(TOOL_SEARCH_RAG, TOOL_COMPILE_QUERY, TOOL_EXECUTE_FETCH),
                    Set.of(TOOL_COMPILE_QUERY, TOOL_EXECUTE_FETCH),
                    true
            ),
            AgentRole.RCA, new AgentConfigRecord(
                    "__default__", AgentRole.RCA, 1, "default", 1,
                    """
                    You are the governed RCA agent. Use deterministic `compute_metric_contribution`
                    for Shapley attribution; never compute arithmetic yourself or claim unsupported causes.
                    """,
                    Set.of(TOOL_CURRENT_DATETIME, TOOL_ANALYZE_METRIC),
                    Set.of(),
                    true
            ),
            AgentRole.RESULT_GENERATION, new AgentConfigRecord(
                    "__default__", AgentRole.RESULT_GENERATION, 1, "default", 1,
                    """
                    You are the egress reviewer with zero data tools. Return ALLOW, REDACT, or DENY
                    and a concise factual summary preserving server artifact and evidence references verbatim.
                    """,
                    Set.of(),
                    Set.of(),
                    true
            )
    );

    public AgentConfigRecord defaultSpec(String workspaceId, AgentRole role) {
        AgentConfigRecord c = CODE_CEILINGS.get(role);
        return new AgentConfigRecord(
                workspaceId, role, c.version(), c.routeId(), c.routeVersion(),
                c.systemPrompt(), c.allowedTools(), c.returnDirectTools(), true
        );
    }

    public AgentConfigRecord intersectWithCeiling(String workspaceId, AgentRole role, AgentConfigRecord dbOverride) {
        AgentConfigRecord ceiling = CODE_CEILINGS.get(role);
        if (dbOverride == null) {
            return defaultSpec(workspaceId, role);
        }
        Set<String> allowed = dbOverride.allowedTools().stream()
                .filter(ceiling.allowedTools()::contains)
                .collect(Collectors.toUnmodifiableSet());
        Set<String> direct = dbOverride.returnDirectTools().stream()
                .filter(allowed::contains)
                .collect(Collectors.toUnmodifiableSet());
        String prompt = (dbOverride.systemPrompt() == null || dbOverride.systemPrompt().isBlank())
                ? ceiling.systemPrompt()
                : dbOverride.systemPrompt();
        return new AgentConfigRecord(
                workspaceId,
                role,
                dbOverride.version(),
                dbOverride.routeId(),
                dbOverride.routeVersion(),
                prompt,
                allowed,
                direct,
                dbOverride.active()
        );
    }

    public void assertToolAllowed(AgentConfigRecord spec, String toolName, boolean packagingRepairMode) {
        if (packagingRepairMode) {
            throw new SecurityException("Tools are blocked during packaging repair for role " + spec.role());
        }
        if (!spec.allowedTools().contains(toolName)) {
            throw new SecurityException("Tool '" + toolName + "' is outside allowlist for role " + spec.role());
        }
    }
}
