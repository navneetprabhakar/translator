package com.translator.gateway;

import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSyncService.SyncSummary;
import com.translator.onboarding.CatalogSyncService;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.rag.DocumentIngestionService.IngestResult;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.HybridRagService;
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
import java.util.Map;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.JsonNode;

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
        return syncService.syncSchema(ctx, connectionId, schemaPattern);
    }

    public record Draft(int expectedRevision, @NotNull JsonNode spec) {}
    public record Review(@NotNull CatalogAuthoringRepository.Decision decision, String reason) {}

    @GetMapping("/catalog/head")
    public CatalogAuthoringRepository.Head head(@PathVariable String workspaceId, Authentication authentication) {
        requireStewardOrAdmin(authentication,workspaceId);
        return authoringRepo.head(workspaceId);
    }

    @GetMapping("/catalog/builds")
    public List<Map<String,Object>> builds(@PathVariable String workspaceId, Authentication authentication) {
        requireStewardOrAdmin(authentication,workspaceId);
        return authoringRepo.builds(workspaceId);
    }

    @GetMapping({"/catalog/documents","/catalog/documents/{kind}/{id}"})
    public List<CatalogAuthoringRepository.Document> documents(@PathVariable String workspaceId,
            @PathVariable(required=false) DocKind kind, @PathVariable(required=false) String id, Authentication authentication) {
        requireStewardOrAdmin(authentication,workspaceId);
        return authoringRepo.documents(workspaceId,kind,id);
    }

    @PutMapping("/catalog/documents/{kind}/{id}")
    public int draft(@PathVariable String workspaceId, @PathVariable DocKind kind, @PathVariable String id,
                     @Valid @RequestBody Draft request, Authentication authentication) {
        var ctx = requireStewardOrAdmin(authentication,workspaceId);
        try {
            return authoringRepo.draft(workspaceId,kind,id,request.expectedRevision(),request.spec(),ctx.principalId());
        } catch (tools.jackson.core.JacksonException invalidSpec) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid catalog document");
        }
    }

    @PostMapping("/catalog/documents/{kind}/{id}/{revision}/review")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void review(@PathVariable String workspaceId, @PathVariable DocKind kind, @PathVariable String id,
                       @PathVariable int revision, @Valid @RequestBody Review request, Authentication authentication) {
        var ctx = requireStewardOrAdmin(authentication,workspaceId);
        authoringRepo.review(workspaceId,kind,id,revision,ctx.principalId(),request.decision(),request.reason());
    }

    @PostMapping("/catalog/publish")
    public CompilationResult publishCatalog(@PathVariable String workspaceId, @RequestParam(required=false) Long expectedVersion,
                                            Authentication authentication) {
        requireStewardOrAdmin(authentication,workspaceId);
        if (expectedVersion==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"expectedVersion required");
        return authoringRepo.publishSnapshot(workspaceId,expectedVersion);
    }

    @GetMapping("/connections/{connectionId}/binding")
    public CatalogSyncService.BindingState binding(@PathVariable String workspaceId, @PathVariable String connectionId,
                                                    Authentication authentication) {
        var ctx = requireWorkspaceAccess(authentication,workspaceId);
        if (!ctx.roles().contains("WORKSPACE_ADMIN")) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return syncService.binding(ctx,connectionId);
    }

    @PutMapping("/connections/{connectionId}/binding")
    public int bind(@PathVariable String workspaceId, @PathVariable String connectionId,
                    @RequestBody CatalogSyncService.BindingRequest request, Authentication authentication) {
        var ctx = requireWorkspaceAccess(authentication,workspaceId);
        if (!ctx.roles().contains("WORKSPACE_ADMIN")) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return syncService.bind(ctx,connectionId,request);
    }

    @PostMapping("/tenant/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public IngestResult uploadTenantDocument(@PathVariable String workspaceId, @Valid @RequestBody UploadDocumentRequest request,
                                             Authentication authentication) {
        var ctx = requireStewardOrAdmin(authentication,workspaceId);
        return ingestionService.ingestTenantDocument(ctx,request.documentId(),request.title(),request.mediaType(),request.text());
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
    public HybridRagService.Search searchScoped(
            @PathVariable String workspaceId,
            @Valid @RequestBody SearchRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        int limit = request.limit() != null ? request.limit() : 10;
        return ragService.search(ctx, request.query(), limit,null,null,com.translator.provider.ProviderGateway.deadline());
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
