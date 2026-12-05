package com.translator.gateway;

import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSyncService;
import com.translator.onboarding.CatalogSyncService.SyncSummary;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.DocumentIngestionService.IngestResult;
import com.translator.rag.HybridRagService;
import com.translator.rag.HybridRagService.RetrievedHit;
import com.translator.state.security.RequestSecurityContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * P2 Catalog Onboarding, Snapshot Compilation, and Scoped RAG APIs.
 *
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}")
public class CatalogController {

    private final SecurityContextResolver contextResolver;
    private final CatalogSyncService syncService;
    private final CatalogAuthoringRepository authoringRepo;
    private final DocumentIngestionService ingestionService;
    private final HybridRagService ragService;

    public CatalogController(
            SecurityContextResolver contextResolver,
            CatalogSyncService syncService,
            CatalogAuthoringRepository authoringRepo,
            DocumentIngestionService ingestionService,
            HybridRagService ragService
    ) {
        this.contextResolver = contextResolver;
        this.syncService = syncService;
        this.authoringRepo = authoringRepo;
        this.ingestionService = ingestionService;
        this.ragService = ragService;
    }

    @PostMapping("/connections/{connectionId}/sync")
    public SyncSummary syncConnection(
            @PathVariable String workspaceId,
            @PathVariable String connectionId,
            @RequestParam(defaultValue = "public") String schemaPattern,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireStewardOrAdmin(authentication, workspaceId);
        return syncService.syncSchema(ctx.workspaceId(), connectionId, schemaPattern, ctx.principalId());
    }

    @PostMapping("/catalog/publish")
    public CompilationResult publishCatalog(
            @PathVariable String workspaceId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireStewardOrAdmin(authentication, workspaceId);
        return authoringRepo.publishSnapshot(ctx.workspaceId());
    }

    @PostMapping("/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public IngestResult uploadWorkspaceDocument(
            @PathVariable String workspaceId,
            @Valid @RequestBody UploadDocumentRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireStewardOrAdmin(authentication, workspaceId);
        return ingestionService.ingestWorkspaceDocument(
                ctx.workspaceId(),
                ctx.principalId(),
                request.documentId(),
                request.title(),
                request.mediaType(),
                request.text()
        );
    }

    @PostMapping("/rag/search")
    public List<RetrievedHit> searchScoped(
            @PathVariable String workspaceId,
            @Valid @RequestBody SearchRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        int limit = request.limit() != null ? request.limit() : 10;
        return ragService.searchScoped(ctx, request.query(), limit);
    }

    private RequestSecurityContext requireStewardOrAdmin(Authentication authentication, String workspaceId) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        if (!ctx.roles().contains("WORKSPACE_ADMIN") && !ctx.roles().contains("STEWARD")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "WORKSPACE_ADMIN or STEWARD role required");
        }
        return ctx;
    }

    private RequestSecurityContext requireWorkspaceAccess(Authentication authentication, String workspaceId) {
        RequestSecurityContext ctx = contextResolver.resolve(authentication);
        if (!ctx.workspaceId().equals(workspaceId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workspace not found");
        }
        return ctx;
    }

    public record UploadDocumentRequest(
            @NotBlank String documentId,
            @NotBlank String title,
            @NotBlank String mediaType,
            @NotBlank String text
    ) {
    }

    public record SearchRequest(
            @NotBlank String query,
            Integer limit
    ) {
    }
}
