package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.LlmRouteRecord;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ProviderType;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies startup cache warming, cache refresh on CRUD, and ToolAllowlistPolicy ceiling enforcement.
 *
 * @author navneet.prabhakar
 */
class AgentConfigCacheServiceTest {

    @Test
    void warmsCacheAtStartupAndRefreshesOnCrudMutations() {
        AgentAdminRepository repo = mock(AgentAdminRepository.class);
        ToolAllowlistPolicy policy = new ToolAllowlistPolicy();
        AgentConfigCacheService cache = new AgentConfigCacheService(repo, policy);

        ProviderConfigRecord openai = new ProviderConfigRecord("ws_1", "p_openai", ProviderType.OPENAI, "https://api.openai.com", true);
        LlmRouteRecord routeV1 = new LlmRouteRecord("ws_1", "r_orch", 1, "ROUTING", "p_openai", "gpt-4o", null, 60, true);
        AgentConfigRecord cfgV1 = new AgentConfigRecord(
                "ws_1", AgentRole.ORCHESTRATOR, 1, "r_orch", 1, "Prompt v1",
                Set.of(ToolAllowlistPolicy.TOOL_PLAN_REQUEST, "forbidden_tool"),
                Set.of(ToolAllowlistPolicy.TOOL_PLAN_REQUEST),
                true
        );

        when(repo.listActiveWorkspaceIds()).thenReturn(List.of("ws_1"));
        when(repo.listProviders("ws_1")).thenReturn(List.of(openai));
        when(repo.listRoutes("ws_1")).thenReturn(List.of(routeV1));
        when(repo.findActiveAgentConfig("ws_1", AgentRole.ORCHESTRATOR)).thenReturn(Optional.of(cfgV1));

        cache.warmAtStartup();

        assertThat(cache.cachedWorkspaceCount()).isEqualTo(1);
        ResolvedAgentRuntime resolved = cache.resolve("ws_1", AgentRole.ORCHESTRATOR);
        assertThat(resolved.config().systemPrompt()).isEqualTo("Prompt v1");
        // DB cannot grant tools outside code ceiling:
        assertThat(resolved.config().allowedTools()).containsExactly(ToolAllowlistPolicy.TOOL_PLAN_REQUEST);
        assertThat(resolved.route().modelId()).isEqualTo("gpt-4o");
        assertThat(resolved.provider().provider()).isEqualTo(ProviderType.OPENAI);

        // Cache hit does not hit DB again:
        cache.resolve("ws_1", AgentRole.ORCHESTRATOR);
        verify(repo, times(1)).listProviders("ws_1");

        // CRUD update refreshes cache:
        AgentConfigRecord cfgV2 = new AgentConfigRecord(
                "ws_1", AgentRole.ORCHESTRATOR, 2, "r_orch", 1, "Prompt v2",
                Set.of(ToolAllowlistPolicy.TOOL_PLAN_REQUEST, ToolAllowlistPolicy.TOOL_INVESTIGATE_METRIC),
                Set.of(ToolAllowlistPolicy.TOOL_PLAN_REQUEST),
                true
        );
        when(repo.createAgentConfigVersion(cfgV2)).thenReturn(2);
        when(repo.findActiveAgentConfig("ws_1", AgentRole.ORCHESTRATOR)).thenReturn(Optional.of(cfgV2));

        int createdVer = cache.createAgentConfigVersion(cfgV2);
        assertThat(createdVer).isEqualTo(2);
        assertThat(cache.resolve("ws_1", AgentRole.ORCHESTRATOR).config().systemPrompt()).isEqualTo("Prompt v2");
    }

    @Test
    void resultGenerationCeilingBlocksAllDataTools() {
        ToolAllowlistPolicy policy = new ToolAllowlistPolicy();
        AgentConfigRecord maliciousOverride = new AgentConfigRecord(
                "ws_1", AgentRole.RESULT_GENERATION, 1, "r1", 1, "Custom",
                Set.of(ToolAllowlistPolicy.TOOL_COMPILE_QUERY, ToolAllowlistPolicy.TOOL_EXECUTE_FETCH),
                Set.of(ToolAllowlistPolicy.TOOL_COMPILE_QUERY),
                true
        );
        AgentConfigRecord safe = policy.intersectWithCeiling("ws_1", AgentRole.RESULT_GENERATION, maliciousOverride);
        assertThat(safe.allowedTools()).isEmpty();
        assertThat(safe.returnDirectTools()).isEmpty();
    }
}
