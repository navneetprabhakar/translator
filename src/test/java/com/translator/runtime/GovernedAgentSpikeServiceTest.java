package com.translator.runtime;

import com.translator.runtime.GovernedAgentSpikeService.QueryLookupPacket;
import com.translator.runtime.GovernedAgentSpikeService.StructuredIntent;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pre-P1 Spike 1 verification against Spring AI 2.1.0:
 * proves returnDirect skips second LLM call, tool schema excludes security scope,
 * and structured JSON entity binding succeeds.
 *
 * @author navneet.prabhakar
 */
class GovernedAgentSpikeServiceTest {

    @Test
    void returnDirectToolBypassesSecondModelCallAndReceivesOutOfBandScope() {
        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<Prompt> capturedPrompt = new AtomicReference<>();

        ChatModel stubChatModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                callCount.incrementAndGet();
                capturedPrompt.set(prompt);
                AssistantMessage toolCallMsg = AssistantMessage.builder()
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                "call_1",
                                "function",
                                "lookup_governed_packet",
                                "{\"question\":\"count orders\"}"
                        )))
                        .build();
                return new ChatResponse(List.of(new Generation(toolCallMsg)));
            }

            @Override
            public ChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
        };

        GovernedAgentSpikeService spike = new GovernedAgentSpikeService(stubChatModel);
        RequestSecurityContext ctx = new RequestSecurityContext(
                "ws_commerce", "ten_104", "usr_42", Set.of("ANALYST"),
                Map.of(), false, PiiTier.MASKED, "req_1", 1L, Instant.now().plusSeconds(300)
        );

        String directResult = spike.invokeWithDirectReturnTool(
                ctx,
                "Count orders",
                (input, boundScope) -> new QueryLookupPacket(boundScope.workspaceId(), boundScope.tenantId(), "READY")
        );

        assertThat(callCount.get()).isEqualTo(1);
        assertThat(directResult).contains("ws_commerce").contains("ten_104").contains("READY");

        ToolCallingChatOptions opts = (ToolCallingChatOptions) capturedPrompt.get().getOptions();
        assertThat(opts.getToolCallbacks()).hasSize(1);
        String schema = opts.getToolCallbacks().get(0).getToolDefinition().inputSchema();
        assertThat(schema).contains("question")
                .doesNotContain("workspaceId")
                .doesNotContain("tenantId");
    }

    @Test
    void parsesStructuredIntentOutput() {
        ChatModel stubChatModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage(
                        "{\"targetHint\":\"orders\",\"aggregations\":[\"COUNT\"],\"clarificationNeeded\":false}"
                ))));
            }

            @Override
            public ChatOptions getOptions() {
                return ChatOptions.builder().build();
            }
        };

        GovernedAgentSpikeService spike = new GovernedAgentSpikeService(stubChatModel);
        StructuredIntent intent = spike.resolveStructuredIntent("Count orders");

        assertThat(intent.targetHint()).isEqualTo("orders");
        assertThat(intent.aggregations()).containsExactly("COUNT");
        assertThat(intent.clarificationNeeded()).isFalse();
    }
}
