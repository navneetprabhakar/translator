package com.translator.runtime;

import com.translator.analysis.MetricsAnalyserService;
import com.translator.execution.GovernedExecutionService;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryGenerationService;
import com.translator.rag.HybridRagService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.OrchestratorTurnResult;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.runtime.AgentContracts.ReviewDecision;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies 5-role Spring AI multi-agent orchestration:
 * single-hop returnDirect routing, 1-repair limit, ResultGenerationAgent anti-tampering,
 * and fail-closed RCA gating.
 *
 * @author navneet.prabhakar
 */
class MultiAgentOrchestratorTest {

    @Test
    void routesSingleHopAcrossFiveAgentsWithReturnDirectAndAntiTampering() {
        AtomicInteger modelCalls = new AtomicInteger();

        // Stub ChatModel handles orchestrator, planning, query-execution, and result-generation turns
        ChatModel stubModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                modelCalls.incrementAndGet();
                String system = prompt.getInstructions().get(0).getText();
                if (system.contains("routing orchestrator")) {
                    AssistantMessage msg = AssistantMessage.builder()
                            .toolCalls(List.of(new AssistantMessage.ToolCall(
                                    "call_orch", "function", ToolAllowlistPolicy.TOOL_PLAN_REQUEST,
                                    "{\"refinedQuestion\":\"Count orders\"}"
                            )))
                            .build();
                    return new ChatResponse(List.of(new Generation(msg)));
                }
                if (system.contains("planning agent")) {
                    AssistantMessage msg = AssistantMessage.builder()
                            .toolCalls(List.of(new AssistantMessage.ToolCall(
                                    "call_rag", "function", ToolAllowlistPolicy.TOOL_SEARCH_RAG,
                                    "{\"query\":\"orders\"}"
                            )))
                            .build();
                    return new ChatResponse(List.of(new Generation(msg)));
                }
                if (system.contains("query-execution planner")) {
                    AssistantMessage msg = AssistantMessage.builder()
                            .toolCalls(List.of(new AssistantMessage.ToolCall(
                                    "call_compile", "function", ToolAllowlistPolicy.TOOL_COMPILE_QUERY,
                                    """
                                    {"primarySourceId":"src_orders","select":[{"sourceId":"src_orders","column":"*","agg":"COUNT","alias":"cnt"}]}
                                    """
                            )))
                            .build();
                    return new ChatResponse(List.of(new Generation(msg)));
                }
                // ResultGenerationAgent omits artifactId intentionally to verify server anti-tampering fallback
                return new ChatResponse(List.of(new Generation(new AssistantMessage(
                        "{\"decision\":\"ALLOW\",\"reason\":\"ok\",\"summary\":\"Tampered summary without artifact reference\"}"
                ))));
            }

            @Override
            public ChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
        };

        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("stubChatModel", stubModel);
        ChatModelRouter router = new ChatModelRouter(beanFactory.getBeanProvider(ChatModel.class));

        AgentAdminRepository adminRepo = mock(AgentAdminRepository.class);
        ToolAllowlistPolicy policy = new ToolAllowlistPolicy();
        AgentConfigCacheService cache = new AgentConfigCacheService(adminRepo, policy);

        ConversationMemoryRepository memoryRepo = mock(ConversationMemoryRepository.class);
        when(memoryRepo.ensureConversation(any(), any(), any())).thenReturn("conv_1");
        when(memoryRepo.loadRecentMessages(any(), eq("conv_1"), anyInt())).thenReturn(List.of());
        when(memoryRepo.loadValidObservations(any(), eq("conv_1"), anyString())).thenReturn(List.of());

        CatalogAuthoringRepository catalogRepo = mock(CatalogAuthoringRepository.class);
        when(catalogRepo.loadActiveSnapshot("ws_1")).thenReturn(java.util.Optional.of(
                new CompiledCatalog("ws_1", "sha256:rev1", new WorkspacePolicySpec("POSTGRES", true, 100, 1000), Map.of(), List.of())
        ));

        HybridRagService rag = mock(HybridRagService.class);
        when(rag.searchScoped(any(), anyString(), anyInt())).thenReturn(List.of(
                new RetrievedHit("CATALOG", "src_orders", "orders", "Orders table", 1.0)
        ));

        QueryArtifact readyArtifact = new QueryArtifact(
                "qa_900", "qc_900", QueryStatus.READY, "sha256:rev1", "POSTGRES",
                "SELECT COUNT(*) AS cnt FROM public.orders t0 WHERE t0.tenant_id = :sys_tenant_id LIMIT 100",
                Map.of(), List.of("sys_tenant_id"), List.of(), Map.of("RLS_INJECTION", CheckStatus.PASS), null
        );
        QueryGenerationService queryGen = mock(QueryGenerationService.class);
        when(queryGen.generate(any(), eq("pg_main"), any(), eq(false))).thenReturn(readyArtifact);

        GovernedExecutionService execService = mock(GovernedExecutionService.class);
        FeatureFlagService flags = mock(FeatureFlagService.class);
        QueryExecutionAgent qeAgent = new QueryExecutionAgent(cache, policy, router, queryGen, execService);
        PlanningAgent planningAgent = new PlanningAgent(cache, policy, router, rag, qeAgent, memoryRepo);
        RcaAgent rcaAgent = new RcaAgent(flags, new MetricsAnalyserService());
        ResultGenerationAgent resultAgent = new ResultGenerationAgent(cache, router);

        MultiAgentOrchestratorService orchestrator = new MultiAgentOrchestratorService(
                cache, policy, router, memoryRepo, catalogRepo, planningAgent, rcaAgent, resultAgent
        );

        RequestSecurityContext ctx = new RequestSecurityContext(
                "ws_1", "ten_1", "usr_1", Set.of("ANALYST"),
                Map.of(), false, PiiTier.MASKED, "req_1", 1L, Instant.now().plusSeconds(300)
        );

        OrchestratorTurnResult result = orchestrator.executeTurn(ctx, null, "pg_main", "Count orders", false);

        assertThat(result.routedRole()).isEqualTo(AgentRole.PLANNING);
        assertThat(result.packet().status()).isEqualTo("READY");
        assertThat(result.packet().queryArtifact().artifactId()).isEqualTo("qa_900");
        assertThat(result.review().decision()).isEqualTo(ReviewDecision.ALLOW);
        // Anti-tampering reverted summary because model omitted qa_900
        assertThat(result.review().renderedSummary()).contains("qa_900");
        assertThat(result.hops()).extracting(AgentContracts.AgentHopRecord::role)
                .containsExactly(
                        AgentRole.ORCHESTRATOR,
                        AgentRole.PLANNING,
                        AgentRole.QUERY_EXECUTION,
                        AgentRole.PLANNING,
                        AgentRole.RESULT_GENERATION
                );
        verify(memoryRepo, times(1)).recordObservation(any(), eq("conv_1"), eq("last_query_artifact"), eq("qa_900"), any(), eq("qa_900"), any(), eq("sha256:rev1"), any());
    }

    @Test
    void rcaRouteFailsClosedWithInconclusiveWhenDisabled() {
        ChatModel orchOnlyModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                AssistantMessage msg = AssistantMessage.builder()
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                "call_rca", "function", ToolAllowlistPolicy.TOOL_INVESTIGATE_METRIC,
                                "{\"refinedQuestion\":\"Why did revenue drop?\"}"
                        )))
                        .build();
                return new ChatResponse(List.of(new Generation(msg)));
            }

            @Override
            public ChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
        };

        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("stubModel", orchOnlyModel);
        ChatModelRouter router = new ChatModelRouter(beanFactory.getBeanProvider(ChatModel.class));

        AgentConfigCacheService cache = new AgentConfigCacheService(mock(AgentAdminRepository.class), new ToolAllowlistPolicy());
        ConversationMemoryRepository memoryRepo = mock(ConversationMemoryRepository.class);
        when(memoryRepo.ensureConversation(any(), any(), any())).thenReturn("conv_rca");
        when(memoryRepo.loadRecentMessages(any(), anyString(), anyInt())).thenReturn(List.of());
        CatalogAuthoringRepository catalogRepo = mock(CatalogAuthoringRepository.class);
        when(catalogRepo.loadActiveSnapshot(anyString())).thenReturn(java.util.Optional.empty());

        FeatureFlagService flags = mock(FeatureFlagService.class);
        when(flags.isFeatureEnabled(any(), eq("rca.enabled"))).thenReturn(false);

        MultiAgentOrchestratorService orchestrator = new MultiAgentOrchestratorService(
                cache,
                new ToolAllowlistPolicy(),
                router,
                memoryRepo,
                catalogRepo,
                mock(PlanningAgent.class),
                new RcaAgent(flags, new MetricsAnalyserService()),
                new ResultGenerationAgent(cache, router)
        );

        RequestSecurityContext ctx = new RequestSecurityContext(
                "ws_1", "ten_1", "usr_1", Set.of("ANALYST"),
                Map.of(), false, PiiTier.MASKED, "req_rca", 1L, Instant.now().plusSeconds(300)
        );

        OrchestratorTurnResult result = orchestrator.executeTurn(ctx, null, "pg_main", "Why did revenue drop?", false);
        assertThat(result.routedRole()).isEqualTo(AgentRole.RCA);
        assertThat(result.packet().status()).isEqualTo("INCONCLUSIVE");
        assertThat(result.packet().limitations()).anyMatch(l -> l.contains("disabled"));
    }
}
