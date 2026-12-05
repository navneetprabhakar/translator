package com.translator.gateway;

import com.translator.query.NaturalLanguageQueryService;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryGenerationService;
import com.translator.state.security.RequestSecurityContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * P3 Query-Only Generation APIs (structured Query-IR compilation and natural-language ask).
 *
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/queries")
public class QueryController {

    private final SecurityContextResolver contextResolver;
    private final QueryGenerationService queryGenerationService;
    private final NaturalLanguageQueryService nlQueryService;

    public QueryController(
            SecurityContextResolver contextResolver,
            QueryGenerationService queryGenerationService,
            NaturalLanguageQueryService nlQueryService
    ) {
        this.contextResolver = contextResolver;
        this.queryGenerationService = queryGenerationService;
        this.nlQueryService = nlQueryService;
    }

    @PostMapping("/compile")
    public QueryArtifact compileQuery(
            @PathVariable String workspaceId,
            @Valid @RequestBody CompileQueryRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        return queryGenerationService.generate(
                ctx,
                request.connectionId(),
                request.intent(),
                Boolean.TRUE.equals(request.inspectEngine())
        );
    }

    @PostMapping("/ask")
    public QueryArtifact askQuestion(
            @PathVariable String workspaceId,
            @Valid @RequestBody AskQueryRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        return nlQueryService.ask(
                ctx,
                request.connectionId(),
                request.question(),
                Boolean.TRUE.equals(request.inspectEngine())
        );
    }

    private RequestSecurityContext requireWorkspaceAccess(Authentication authentication, String workspaceId) {
        RequestSecurityContext ctx = contextResolver.resolve(authentication);
        if (!ctx.workspaceId().equals(workspaceId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workspace not found");
        }
        return ctx;
    }

    public record CompileQueryRequest(
            @NotBlank String connectionId,
            @NotNull StructuredQueryIntent intent,
            Boolean inspectEngine
    ) {
    }

    public record AskQueryRequest(
            @NotBlank String connectionId,
            @NotBlank String question,
            Boolean inspectEngine
    ) {
    }
}
