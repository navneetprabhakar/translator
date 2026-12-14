package com.translator.runtime;

import com.translator.provider.ProviderGateway;
import com.translator.provider.ProviderPolicy.Task;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Cached agent configuration can select a route only while its live policy still agrees.
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public record ChatModelRouter(ProviderGateway gateway) {
    public RoutedClient resolveClient(RequestSecurityContext ctx, ResolvedAgentRuntime runtime) {
        var cached=runtime.route();
        if (cached==null || !cached.active() || !ctx.workspaceId().equals(cached.workspaceId()))
            throw new AccessDeniedException("Missing active agent route");
        var route=gateway.policy().resolve(ctx,Task.ANALYTICS,cached.routeId());
        if (route.version()!=cached.version() || !route.providerId().equals(cached.providerId())
                || !route.model().equals(cached.modelId()) || route.fallback()!=null)
            throw new AccessDeniedException("Stale agent route");
        var model=new ChatModel() {
            public ChatOptions getOptions() { return ToolCallingChatOptions.builder().build(); }
            public ChatResponse call(Prompt prompt) { return gateway.analytics(ctx,route,prompt); }
        };
        return new RoutedClient(ChatClient.builder(model).build(),route.provider(),route.model());
    }

    public record RoutedClient(ChatClient chatClient, String providerName, String modelId) {}
}
