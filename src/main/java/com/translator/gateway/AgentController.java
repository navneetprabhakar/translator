package com.translator.gateway;

import com.translator.execution.EvidenceStoreService.CsvExportResult;
import com.translator.execution.EvidenceStoreService.EvidencePageResult;
import com.translator.execution.EvidenceStoreService;
import com.translator.runtime.AgentContracts.ConversationMessageRecord;
import com.translator.runtime.AgentContracts.OrchestratorTurnResult;
import com.translator.runtime.ConversationMemoryRepository;
import com.translator.runtime.MultiAgentOrchestratorService;
import com.translator.state.security.RequestSecurityContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Host gateway endpoints for multi-agent turns (REST + SSE), scoped conversation history,
 * and host-only EvidenceStore pagination and CSV export.
 *
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}")
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "translator.analytics.enabled", havingValue = "true")
public class AgentController {

    private final SecurityContextResolver contextResolver;
    private final MultiAgentOrchestratorService orchestrator;
    private final ConversationMemoryRepository memoryRepo;
    private final EvidenceStoreService evidenceStore;

    public AgentController(
            SecurityContextResolver contextResolver,
            MultiAgentOrchestratorService orchestrator,
            ConversationMemoryRepository memoryRepo,
            EvidenceStoreService evidenceStore
    ) {
        this.contextResolver = contextResolver;
        this.orchestrator = orchestrator;
        this.memoryRepo = memoryRepo;
        this.evidenceStore = evidenceStore;
    }

    @PostMapping("/agent/turns")
    public OrchestratorTurnResult runTurn(
            @PathVariable String workspaceId,
            @Valid @RequestBody AgentTurnRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        return orchestrator.executeTurn(
                ctx,
                request.conversationId(),
                request.connectionId(),
                request.question(),
                Boolean.TRUE.equals(request.inspectEngine())
        );
    }

    @PostMapping(path = "/agent/turns/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTurn(
            @PathVariable String workspaceId,
            @Valid @RequestBody AgentTurnRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        SseEmitter emitter = new SseEmitter(60_000L);

        CompletableFuture.runAsync(() -> {
            try {
                OrchestratorTurnResult result = orchestrator.executeTurnWithProgress(
                        ctx,
                        request.conversationId(),
                        request.connectionId(),
                        request.question(),
                        Boolean.TRUE.equals(request.inspectEngine()),
                        null,
                        event -> sendEvent(emitter, "progress", event)
                );
                sendEvent(emitter, "final_result", result);
                emitter.complete();
            } catch (Exception ex) {
                emitter.completeWithError(ex);
            }
        });

        return emitter;
    }

    @GetMapping("/conversations/{conversationId}/messages")
    public List<ConversationMessageRecord> listMessages(
            @PathVariable String workspaceId,
            @PathVariable String conversationId,
            @RequestParam(defaultValue = "20") int limit,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        if (!memoryRepo.conversationExists(ctx, conversationId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found");
        }
        return memoryRepo.loadRecentMessages(ctx, conversationId, limit);
    }

    @GetMapping("/evidence/{evidenceId}/pages/{pageNo}")
    public EvidencePageResult readEvidencePage(
            @PathVariable String workspaceId,
            @PathVariable String evidenceId,
            @PathVariable int pageNo,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        try {
            return evidenceStore.readPage(ctx, evidenceId, pageNo);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage());
        }
    }

    @GetMapping("/evidence/{evidenceId}/export")
    public ResponseEntity<String> exportEvidenceCsv(
            @PathVariable String workspaceId,
            @PathVariable String evidenceId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        try {
            CsvExportResult result = evidenceStore.exportCsv(ctx, evidenceId);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + evidenceId + ".csv\"")
                    .header("X-Evidence-Completeness", result.evidenceCompleteness())
                    .header("X-Export-Capped", String.valueOf(result.exportCapped()))
                    .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                    .body(result.csvContent());
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage());
        }
    }

    private RequestSecurityContext requireWorkspaceAccess(Authentication authentication, String workspaceId) {
        RequestSecurityContext ctx = contextResolver.resolve(authentication);
        if (!ctx.workspaceId().equals(workspaceId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workspace not found");
        }
        return ctx;
    }

    private static void sendEvent(SseEmitter emitter, String name, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(name).data(payload));
        } catch (IOException ignored) {
        }
    }

    public record AgentTurnRequest(
            String conversationId,
            @NotBlank String connectionId,
            @NotBlank String question,
            Boolean inspectEngine
    ) {
    }
}
