package com.translator.runtime;

import com.translator.runtime.AgentContracts.LlmRouteRecord;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ProviderType;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.Map;

/**
 * Selects the Spring AI ChatModel bean and model ID dynamically from workspace
 * llm_routes and provider_configs using application-configured provider keys.
 *
 * @author navneet.prabhakar
 */
@Service
public class ChatModelRouter {

    private final Map<ProviderType, ChatModel> modelsByProvider = new EnumMap<>(ProviderType.class);
    private final ChatModel fallbackModel;

    public ChatModelRouter(ObjectProvider<ChatModel> chatModels) {
        ChatModel first = null;
        for (ChatModel model : chatModels) {
            if (first == null) {
                first = model;
            }
            String className = model.getClass().getSimpleName().toLowerCase();
            if (className.contains("openai")) {
                modelsByProvider.putIfAbsent(ProviderType.OPENAI, model);
            } else if (className.contains("anthropic")) {
                modelsByProvider.putIfAbsent(ProviderType.ANTHROPIC, model);
            }
        }
        this.fallbackModel = first;
    }

    public RoutedClient resolveClient(ResolvedAgentRuntime runtime) {
        LlmRouteRecord route = runtime != null ? runtime.route() : null;
        ProviderConfigRecord provider = runtime != null ? runtime.provider() : null;

        ChatModel selectedModel = null;
        if (provider != null) {
            if (!provider.enabled()) {
                throw new IllegalStateException("Provider " + provider.providerId() + " is disabled");
            }
            selectedModel = modelsByProvider.get(provider.provider());
        }
        if (selectedModel == null) {
            selectedModel = fallbackModel;
        }
        if (selectedModel == null) {
            throw new IllegalStateException("No Spring AI ChatModel bean is available");
        }

        ChatClient.Builder builder = ChatClient.builder(selectedModel);
        if (route != null && route.modelId() != null && !route.modelId().isBlank()) {
            builder.defaultOptions(ChatOptions.builder().model(route.modelId()));
        }
        return new RoutedClient(
                builder.build(),
                provider != null ? provider.provider().name() : "DEFAULT",
                route != null ? route.modelId() : "default"
        );
    }

    public record RoutedClient(
            ChatClient chatClient,
            String providerName,
            String modelId
    ) {
    }
}
