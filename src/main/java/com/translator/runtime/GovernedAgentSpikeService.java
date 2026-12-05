package com.translator.runtime;

import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Pre-P1 Spring AI 2.1.0 verification helper proving:
 * 1. Out-of-band RequestSecurityContext injection via ToolContext (never LLM tool arguments).
 * 2. ToolMetadata returnDirect=true behavior bypassing second-hop LLM restatement.
 * 3. Structured JSON entity conversion via ChatClient.
 *
 * @author navneet.prabhakar
 */
public class GovernedAgentSpikeService {

    public static final String SECURITY_CONTEXT_KEY = "securityContext";

    private final ChatClient chatClient;

    public GovernedAgentSpikeService(ChatModel chatModel) {
        this.chatClient = ChatClient.builder(chatModel).build();
    }

    public String invokeWithDirectReturnTool(
            RequestSecurityContext securityContext,
            String userPrompt,
            BiFunction<QueryLookupInput, RequestSecurityContext, QueryLookupPacket> handler
    ) {
        ToolCallback callback = FunctionToolCallback.builder("lookup_governed_packet",
                        (QueryLookupInput input, ToolContext toolContext) -> {
                            RequestSecurityContext bound = (RequestSecurityContext) toolContext.getContext().get(SECURITY_CONTEXT_KEY);
                            if (bound == null) {
                                throw new SecurityException("Missing out-of-band RequestSecurityContext");
                            }
                            return handler.apply(input, bound);
                        })
                .description("Builds a governed query packet using out-of-band server security scope.")
                .inputType(QueryLookupInput.class)
                .toolMetadata(ToolMetadata.builder().returnDirect(true).build())
                .build();

        return chatClient.prompt()
                .user(userPrompt)
                .tools(callback)
                .toolContext(Map.of(SECURITY_CONTEXT_KEY, securityContext))
                .call()
                .content();
    }

    public StructuredIntent resolveStructuredIntent(String userPrompt) {
        return chatClient.prompt()
                .system("Extract target table, requested aggregations, and filters. Never invent schema names.")
                .user(userPrompt)
                .call()
                .entity(StructuredIntent.class);
    }

    public record QueryLookupInput(String question) {
    }

    public record QueryLookupPacket(String workspaceId, String tenantId, String status) {
    }

    public record StructuredIntent(String targetHint, List<String> aggregations, boolean clarificationNeeded) {
    }
}
