package com.translator.query;

import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.rag.HybridRagService;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Resolves natural-language questions against scoped RAG hits into a StructuredQueryIntent,
 * then compiles the query deterministically via QueryGenerationService.
 * Never allows raw model SQL to bypass QueryContract compilation.
 *
 * @author navneet.prabhakar
 */
@Service
public class NaturalLanguageQueryService {

    private final HybridRagService ragService;
    private final QueryGenerationService queryGenerationService;
    private final ChatClient chatClient;

    public NaturalLanguageQueryService(
            HybridRagService ragService,
            QueryGenerationService queryGenerationService,
            ObjectProvider<ChatModel> chatModelProvider
    ) {
        this.ragService = ragService;
        this.queryGenerationService = queryGenerationService;
        ChatModel model = chatModelProvider.orderedStream().findFirst().orElse(null);
        this.chatClient = model != null ? ChatClient.builder(model).build() : null;
    }

    public QueryArtifact ask(
            RequestSecurityContext context,
            String connectionId,
            String question,
            boolean inspectEngine
    ) {
        if (chatClient == null) {
            throw new IllegalStateException("No ChatModel configured for natural language intent extraction");
        }
        var pin = queryGenerationService.pin(context, connectionId, inspectEngine);
        List<RetrievedHit> hits = ragService.searchScoped(context, question, 8, pin.binding().mappings().keySet(), pin.catalog().catalogRevision());
        queryGenerationService.recheck(context, connectionId, pin);
        String groundedContext = hits.stream()
                .map(h -> "[" + h.scopeKind() + ":" + h.itemId() + "] " + h.title() + " -> " + h.snippet())
                .collect(Collectors.joining("\n"));

        StructuredQueryIntent intent = chatClient.prompt()
                .system("""
                        Convert the user question into a StructuredQueryIntent JSON using ONLY sources and columns present in the grounded catalog context.
                        Do not invent tables, joins, tenant filters, or SQL strings.
                        """)
                .user("Grounded catalog context:\n" + groundedContext + "\n\nQuestion: " + question)
                .call()
                .entity(StructuredQueryIntent.class);

        return queryGenerationService.generate(context, connectionId, intent, inspectEngine, pin);
    }
}
