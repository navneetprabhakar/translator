package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.LlmRouteRecord;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ResolvedAgentRuntime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Startup-warmed, per-workspace in-memory cache for agent_configs, llm_routes, and provider_configs.
 * Enforces ToolAllowlistPolicy ceilings and evicts/refreshes workspace entries on CRUD mutations.
 *
 * @author navneet.prabhakar
 */
@Service
public class AgentConfigCacheService {

    private static final Logger log = LoggerFactory.getLogger(AgentConfigCacheService.class);

    private final AgentAdminRepository adminRepo;
    private final ToolAllowlistPolicy allowlistPolicy;
    private final ConcurrentHashMap<String, WorkspaceRuntimeBundle> cache = new ConcurrentHashMap<>();

    public AgentConfigCacheService(AgentAdminRepository adminRepo, ToolAllowlistPolicy allowlistPolicy) {
        this.adminRepo = adminRepo;
        this.allowlistPolicy = allowlistPolicy;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmAtStartup() {
        try {
            List<String> workspaceIds = adminRepo.listActiveWorkspaceIds();
            for (String workspaceId : workspaceIds) {
                refreshWorkspace(workspaceId);
            }
            log.info("Warmed agent configuration cache for {} active workspace(s)", workspaceIds.size());
        } catch (Exception ex) {
            log.warn("Skipping startup agent cache warm-up (database unavailable or unmigrated): {}", ex.getMessage());
        }
    }

    public ResolvedAgentRuntime resolve(String workspaceId, AgentRole role) {
        WorkspaceRuntimeBundle bundle = cache.computeIfAbsent(workspaceId, this::loadWorkspaceBundle);
        return bundle.agents().getOrDefault(role, new ResolvedAgentRuntime(
                allowlistPolicy.defaultSpec(workspaceId, role), null, null
        ));
    }

    public void evictWorkspace(String workspaceId) {
        cache.remove(workspaceId);
    }

    public WorkspaceRuntimeBundle refreshWorkspace(String workspaceId) {
        WorkspaceRuntimeBundle loaded = loadWorkspaceBundle(workspaceId);
        cache.put(workspaceId, loaded);
        return loaded;
    }

    public int cachedWorkspaceCount() {
        return cache.size();
    }

    // --- Cached CRUD Facade ---

    public List<ProviderConfigRecord> listProviders(String workspaceId) {
        return adminRepo.listProviders(workspaceId);
    }

    public void upsertProvider(ProviderConfigRecord record) {
        adminRepo.upsertProvider(record);
        refreshWorkspace(record.workspaceId());
    }

    public void disableProvider(String workspaceId, String providerId) {
        adminRepo.disableProvider(workspaceId, providerId);
        refreshWorkspace(workspaceId);
    }

    public List<LlmRouteRecord> listRoutes(String workspaceId) {
        return adminRepo.listRoutes(workspaceId);
    }

    public int createRouteVersion(LlmRouteRecord record) {
        int ver = adminRepo.createRouteVersion(record);
        refreshWorkspace(record.workspaceId());
        return ver;
    }

    public void activateRoute(String workspaceId, String routeId, int version) {
        adminRepo.activateRoute(workspaceId, routeId, version);
        refreshWorkspace(workspaceId);
    }

    public void retireRoute(String workspaceId, String routeId, int version) {
        adminRepo.retireRoute(workspaceId, routeId, version);
        refreshWorkspace(workspaceId);
    }

    public List<AgentConfigRecord> listAgentConfigs(String workspaceId) {
        return adminRepo.listAgentConfigs(workspaceId);
    }

    public int createAgentConfigVersion(AgentConfigRecord record) {
        int ver = adminRepo.createAgentConfigVersion(record);
        refreshWorkspace(record.workspaceId());
        return ver;
    }

    public void activateAgentConfig(String workspaceId, AgentRole role, int version) {
        adminRepo.activateAgentConfig(workspaceId, role, version);
        refreshWorkspace(workspaceId);
    }

    public void retireAgentConfig(String workspaceId, AgentRole role, int version) {
        adminRepo.retireAgentConfig(workspaceId, role, version);
        refreshWorkspace(workspaceId);
    }

    private WorkspaceRuntimeBundle loadWorkspaceBundle(String workspaceId) {
        Map<String, ProviderConfigRecord> providersById = adminRepo.listProviders(workspaceId).stream()
                .collect(Collectors.toMap(ProviderConfigRecord::providerId, p -> p, (a, b) -> b));

        Map<String, LlmRouteRecord> routesByKey = adminRepo.listRoutes(workspaceId).stream()
                .collect(Collectors.toMap(
                        r -> r.routeId() + ":" + r.version(),
                        r -> r,
                        (a, b) -> b
                ));

        Map<AgentRole, ResolvedAgentRuntime> resolved = new EnumMap<>(AgentRole.class);
        for (AgentRole role : AgentRole.values()) {
            AgentConfigRecord dbRecord = adminRepo.findActiveAgentConfig(workspaceId, role).orElse(null);
            AgentConfigRecord safeConfig = allowlistPolicy.intersectWithCeiling(workspaceId, role, dbRecord);
            LlmRouteRecord route = dbRecord != null
                    ? routesByKey.get(dbRecord.routeId() + ":" + dbRecord.routeVersion())
                    : null;
            ProviderConfigRecord provider = route != null
                    ? providersById.get(route.providerId())
                    : null;
            resolved.put(role, new ResolvedAgentRuntime(safeConfig, route, provider));
        }

        return new WorkspaceRuntimeBundle(workspaceId, Map.copyOf(resolved));
    }

    public record WorkspaceRuntimeBundle(
            String workspaceId,
            Map<AgentRole, ResolvedAgentRuntime> agents
    ) {
    }
}
