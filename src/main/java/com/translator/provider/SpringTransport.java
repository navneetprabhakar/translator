package com.translator.provider;

import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.*;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Scoped Spring AI adapters. Provider SDK retries are disabled to preserve the shared attempt cap.
 * @author navneet.prabhakar
 */
@Component
public final class SpringTransport implements ProviderGateway.Transport {
    public ProviderGateway.Reply call(ProviderPolicy.Route route, Prompt prompt, String input, Duration timeout) {
        String key=System.getenv(route.credential().substring(4));
        if (key==null || key.isBlank()) throw ProviderPolicy.denied();
        if (input!=null) {
            var options=OpenAiEmbeddingOptions.builder().apiKey(key).baseUrl(route.endpoint()).model(route.model())
                    .dimensions(route.dimensions()).timeout(timeout).maxRetries(0).build();
            var result=OpenAiEmbeddingModel.builder().options(options).build().embedForResponse(java.util.List.of(input));
            return new ProviderGateway.Reply(null,result.getResult().getOutput(),result.getMetadata().getUsage().getTotalTokens());
        }
        ChatModel model=switch (route.provider()) {
            case "OPENAI" -> OpenAiChatModel.builder().options(OpenAiChatOptions.builder().apiKey(key)
                    .baseUrl(route.endpoint()).model(route.model()).timeout(timeout).maxRetries(0).maxTokens(2048).build()).build();
            case "ANTHROPIC" -> AnthropicChatModel.builder().options(AnthropicChatOptions.builder().apiKey(key)
                    .baseUrl(route.endpoint()).model(route.model()).timeout(timeout).maxRetries(0).maxTokens(2048).build()).build();
            default -> throw ProviderPolicy.denied();
        };
        var result=model.call(prompt);
        return new ProviderGateway.Reply(result,null,result.getMetadata().getUsage().getTotalTokens());
    }
}
