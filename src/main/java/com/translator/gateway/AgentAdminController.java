package com.translator.gateway;

import com.translator.runtime.AgentConfigCacheService;
import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.LlmRouteRecord;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ProviderType;
import com.translator.state.security.RequestSecurityContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Workspace-admin CRUD endpoints for provider_configs, llm_routes, and agent_configs.
 * All mutations automatically refresh the startup-warmed AgentConfigCacheService.
 *
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/admin")
public class AgentAdminController {

    private final SecurityContextResolver contextResolver;
    private final AgentConfigCacheService cacheService;

    public AgentAdminController(SecurityContextResolver contextResolver, AgentConfigCacheService cacheService) {
        this.contextResolver = contextResolver;
        this.cacheService = cacheService;
    }

    // --- Providers ---

    @GetMapping("/providers")
    public List<ProviderConfigRecord> listProviders(
            @PathVariable String workspaceId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        return cacheService.listProviders(ctx.workspaceId());
    }

    @PostMapping("/providers")
    @ResponseStatus(HttpStatus.CREATED)
    public ProviderConfigRecord upsertProvider(
            @PathVariable String workspaceId,
            @Valid @RequestBody ProviderRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        ProviderConfigRecord record = new ProviderConfigRecord(
                ctx.workspaceId(),
                request.providerId(),
                request.provider(),
                request.endpointUrl(),
                request.enabled() == null || request.enabled()
        );
        cacheService.upsertProvider(record);
        return record;
    }

    @DeleteMapping("/providers/{providerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disableProvider(
            @PathVariable String workspaceId,
            @PathVariable String providerId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        cacheService.disableProvider(ctx.workspaceId(), providerId);
    }

    // --- LLM Routes ---

    @GetMapping("/llm-routes")
    public List<LlmRouteRecord> listRoutes(
            @PathVariable String workspaceId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        return cacheService.listRoutes(ctx.workspaceId());
    }

    @PostMapping("/llm-routes")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createRoute(
            @PathVariable String workspaceId,
            @Valid @RequestBody LlmRouteRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        LlmRouteRecord record = new LlmRouteRecord(
                ctx.workspaceId(),
                request.routeId(),
                0,
                request.taskKind(),
                request.providerId(),
                request.modelId(),
                request.fallbackRoute(),
                request.deadlineSeconds() != null ? request.deadlineSeconds() : 60,
                Boolean.TRUE.equals(request.active())
        );
        int version = cacheService.createRouteVersion(record);
        return Map.of("routeId", request.routeId(), "version", version);
    }

    @PostMapping("/llm-routes/{routeId}/versions/{version}/activate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void activateRoute(
            @PathVariable String workspaceId,
            @PathVariable String routeId,
            @PathVariable int version,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        cacheService.activateRoute(ctx.workspaceId(), routeId, version);
    }

    @DeleteMapping("/llm-routes/{routeId}/versions/{version}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void retireRoute(
            @PathVariable String workspaceId,
            @PathVariable String routeId,
            @PathVariable int version,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        cacheService.retireRoute(ctx.workspaceId(), routeId, version);
    }

    // --- Agent Configs ---

    @GetMapping("/agent-configs")
    public List<AgentConfigRecord> listAgentConfigs(
            @PathVariable String workspaceId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        return cacheService.listAgentConfigs(ctx.workspaceId());
    }

    @PostMapping("/agent-configs")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createAgentConfig(
            @PathVariable String workspaceId,
            @Valid @RequestBody AgentConfigRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        AgentConfigRecord record = new AgentConfigRecord(
                ctx.workspaceId(),
                request.role(),
                0,
                request.routeId(),
                request.routeVersion(),
                request.systemPrompt(),
                request.allowedTools(),
                request.returnDirectTools(),
                Boolean.TRUE.equals(request.active())
        );
        int version = cacheService.createAgentConfigVersion(record);
        return Map.of("role", request.role(), "version", version);
    }

    @PostMapping("/agent-configs/{role}/versions/{version}/activate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void activateAgentConfig(
            @PathVariable String workspaceId,
            @PathVariable AgentRole role,
            @PathVariable int version,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        cacheService.activateAgentConfig(ctx.workspaceId(), role, version);
    }

    @DeleteMapping("/agent-configs/{role}/versions/{version}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void retireAgentConfig(
            @PathVariable String workspaceId,
            @PathVariable AgentRole role,
            @PathVariable int version,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireAdmin(authentication, workspaceId);
        cacheService.retireAgentConfig(ctx.workspaceId(), role, version);
    }

    private RequestSecurityContext requireAdmin(Authentication authentication, String workspaceId) {
        RequestSecurityContext ctx = contextResolver.resolve(authentication);
        if (!ctx.workspaceId().equals(workspaceId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workspace not found");
        }
        if (!ctx.roles().contains("WORKSPACE_ADMIN")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "WORKSPACE_ADMIN role required");
        }
        return ctx;
    }

    public record ProviderRequest(
            @NotBlank String providerId,
            @NotNull ProviderType provider,
            @NotBlank String endpointUrl,
            Boolean enabled
    ) {
    }

    public record LlmRouteRequest(
            @NotBlank String routeId,
            @NotBlank String taskKind,
            @NotBlank String providerId,
            @NotBlank String modelId,
            String fallbackRoute,
            Integer deadlineSeconds,
            Boolean active
    ) {
    }

    public record AgentConfigRequest(
            @NotNull AgentRole role,
            @NotBlank String routeId,
            int routeVersion,
            @NotBlank String systemPrompt,
            Set<String> allowedTools,
            Set<String> returnDirectTools,
            Boolean active
    ) {
    }
}
