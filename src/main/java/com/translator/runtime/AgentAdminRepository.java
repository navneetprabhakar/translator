package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentConfigRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.LlmRouteRecord;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ProviderType;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * CRUD repository for workspace-scoped provider_configs, llm_routes, and agent_configs,
 * plus global active-workspace discovery for startup cache warming.
 *
 * @author navneet.prabhakar
 */
@Repository
public class AgentAdminRepository {

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;

    public AgentAdminRepository(JdbcClient jdbcClient, ScopedTransactionExecutor tx) {
        this.jdbcClient = jdbcClient;
        this.tx = tx;
    }

    public List<String> listActiveWorkspaceIds() {
        return jdbcClient.sql("SELECT workspace_id FROM workspaces WHERE status = 'ACTIVE' ORDER BY workspace_id")
                .query(String.class)
                .list();
    }

    // --- Provider Config CRUD (W-scoped) ---

    public List<ProviderConfigRecord> listProviders(String workspaceId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT workspace_id, provider_id, provider, endpoint_url, enabled
                FROM provider_configs
                WHERE workspace_id = ?
                ORDER BY provider_id
                """)
                .param(workspaceId)
                .query((rs, rowNum) -> new ProviderConfigRecord(
                        rs.getString("workspace_id"),
                        rs.getString("provider_id"),
                        ProviderType.valueOf(rs.getString("provider")),
                        rs.getString("endpoint_url"),
                        rs.getBoolean("enabled")
                ))
                .list());
    }

    public void upsertProvider(ProviderConfigRecord record) {
        tx.inWorkspaceScope(record.workspaceId(), false, () -> {
            jdbcClient.sql("""
                    INSERT INTO provider_configs (workspace_id, provider_id, provider, endpoint_url, enabled)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (workspace_id, provider_id) DO UPDATE SET
                        provider = EXCLUDED.provider,
                        endpoint_url = EXCLUDED.endpoint_url,
                        enabled = EXCLUDED.enabled
                    """)
                    .param(record.workspaceId())
                    .param(record.providerId())
                    .param(record.provider().name())
                    .param(record.endpointUrl())
                    .param(record.enabled())
                    .update();
            return null;
        });
    }

    public void disableProvider(String workspaceId, String providerId) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    UPDATE provider_configs SET enabled = false
                    WHERE workspace_id = ? AND provider_id = ?
                    """)
                    .param(workspaceId)
                    .param(providerId)
                    .update();
            return null;
        });
    }

    // --- LLM Route CRUD (W-scoped) ---

    public List<LlmRouteRecord> listRoutes(String workspaceId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT workspace_id, route_id, version, task_kind, provider_id, model_id,
                       fallback_route, deadline_seconds, active
                FROM llm_routes
                WHERE workspace_id = ?
                ORDER BY route_id, version DESC
                """)
                .param(workspaceId)
                .query((rs, rowNum) -> new LlmRouteRecord(
                        rs.getString("workspace_id"),
                        rs.getString("route_id"),
                        rs.getInt("version"),
                        rs.getString("task_kind"),
                        rs.getString("provider_id"),
                        rs.getString("model_id"),
                        rs.getString("fallback_route"),
                        rs.getInt("deadline_seconds"),
                        rs.getBoolean("active")
                ))
                .list());
    }

    public int createRouteVersion(LlmRouteRecord record) {
        return tx.inWorkspaceScope(record.workspaceId(), false, () -> {
            Integer maxVer = jdbcClient.sql("""
                    SELECT COALESCE(MAX(version), 0)
                    FROM llm_routes
                    WHERE workspace_id = ? AND route_id = ?
                    """)
                    .param(record.workspaceId())
                    .param(record.routeId())
                    .query(Integer.class)
                    .single();
            int nextVer = (maxVer != null ? maxVer : 0) + 1;

            if (record.active()) {
                jdbcClient.sql("UPDATE llm_routes SET active = false WHERE workspace_id = ? AND route_id = ?")
                        .param(record.workspaceId())
                        .param(record.routeId())
                        .update();
            }

            jdbcClient.sql("""
                    INSERT INTO llm_routes (
                        workspace_id, route_id, version, task_kind, provider_id,
                        model_id, fallback_route, deadline_seconds, active
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)
                    .param(record.workspaceId())
                    .param(record.routeId())
                    .param(nextVer)
                    .param(record.taskKind())
                    .param(record.providerId())
                    .param(record.modelId())
                    .param(record.fallbackRoute())
                    .param(record.deadlineSeconds() > 0 ? record.deadlineSeconds() : 60)
                    .param(record.active())
                    .update();
            return nextVer;
        });
    }

    public void activateRoute(String workspaceId, String routeId, int version) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("UPDATE llm_routes SET active = false WHERE workspace_id = ? AND route_id = ?")
                    .param(workspaceId).param(routeId).update();
            int updated = jdbcClient.sql("""
                    UPDATE llm_routes SET active = true
                    WHERE workspace_id = ? AND route_id = ? AND version = ?
                    """)
                    .param(workspaceId).param(routeId).param(version).update();
            if (updated == 0) {
                throw new IllegalArgumentException("Route version not found: " + routeId + " v" + version);
            }
            return null;
        });
    }

    public void retireRoute(String workspaceId, String routeId, int version) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    UPDATE llm_routes SET active = false
                    WHERE workspace_id = ? AND route_id = ? AND version = ?
                    """)
                    .param(workspaceId).param(routeId).param(version).update();
            return null;
        });
    }

    // --- Agent Config CRUD (W-scoped) ---

    public List<AgentConfigRecord> listAgentConfigs(String workspaceId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT workspace_id, agent_name, version, route_id, route_version,
                       system_prompt, allowed_tools, return_direct_tools, active
                FROM agent_configs
                WHERE workspace_id = ?
                ORDER BY agent_name, version DESC
                """)
                .param(workspaceId)
                .query((rs, rowNum) -> new AgentConfigRecord(
                        rs.getString("workspace_id"),
                        roleFromKey(rs.getString("agent_name")),
                        rs.getInt("version"),
                        rs.getString("route_id"),
                        rs.getInt("route_version"),
                        rs.getString("system_prompt"),
                        toSet(rs.getArray("allowed_tools")),
                        toSet(rs.getArray("return_direct_tools")),
                        rs.getBoolean("active")
                ))
                .list());
    }

    public Optional<AgentConfigRecord> findActiveAgentConfig(String workspaceId, AgentRole role) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT workspace_id, agent_name, version, route_id, route_version,
                       system_prompt, allowed_tools, return_direct_tools, active
                FROM agent_configs
                WHERE workspace_id = ? AND agent_name = ? AND active = true
                ORDER BY version DESC
                LIMIT 1
                """)
                .param(workspaceId)
                .param(role.configKey())
                .query((rs, rowNum) -> new AgentConfigRecord(
                        rs.getString("workspace_id"),
                        role,
                        rs.getInt("version"),
                        rs.getString("route_id"),
                        rs.getInt("route_version"),
                        rs.getString("system_prompt"),
                        toSet(rs.getArray("allowed_tools")),
                        toSet(rs.getArray("return_direct_tools")),
                        rs.getBoolean("active")
                ))
                .optional());
    }

    public int createAgentConfigVersion(AgentConfigRecord record) {
        return tx.inWorkspaceScope(record.workspaceId(), false, () -> {
            Integer maxVer = jdbcClient.sql("""
                    SELECT COALESCE(MAX(version), 0)
                    FROM agent_configs
                    WHERE workspace_id = ? AND agent_name = ?
                    """)
                    .param(record.workspaceId())
                    .param(record.role().configKey())
                    .query(Integer.class)
                    .single();
            int nextVer = (maxVer != null ? maxVer : 0) + 1;

            if (record.active()) {
                jdbcClient.sql("UPDATE agent_configs SET active = false WHERE workspace_id = ? AND agent_name = ?")
                        .param(record.workspaceId())
                        .param(record.role().configKey())
                        .update();
            }

            jdbcClient.sql("""
                    INSERT INTO agent_configs (
                        workspace_id, agent_name, version, route_id, route_version,
                        system_prompt, allowed_tools, return_direct_tools, active
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)
                    .param(record.workspaceId())
                    .param(record.role().configKey())
                    .param(nextVer)
                    .param(record.routeId())
                    .param(record.routeVersion())
                    .param(record.systemPrompt())
                    .param(record.allowedTools().toArray(String[]::new))
                    .param(record.returnDirectTools().toArray(String[]::new))
                    .param(record.active())
                    .update();
            return nextVer;
        });
    }

    public void activateAgentConfig(String workspaceId, AgentRole role, int version) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("UPDATE agent_configs SET active = false WHERE workspace_id = ? AND agent_name = ?")
                    .param(workspaceId).param(role.configKey()).update();
            int updated = jdbcClient.sql("""
                    UPDATE agent_configs SET active = true
                    WHERE workspace_id = ? AND agent_name = ? AND version = ?
                    """)
                    .param(workspaceId).param(role.configKey()).param(version).update();
            if (updated == 0) {
                throw new IllegalArgumentException("Agent config version not found: " + role.configKey() + " v" + version);
            }
            return null;
        });
    }

    public void retireAgentConfig(String workspaceId, AgentRole role, int version) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    UPDATE agent_configs SET active = false
                    WHERE workspace_id = ? AND agent_name = ? AND version = ?
                    """)
                    .param(workspaceId).param(role.configKey()).param(version).update();
            return null;
        });
    }

    private static AgentRole roleFromKey(String key) {
        for (AgentRole role : AgentRole.values()) {
            if (role.configKey().equalsIgnoreCase(key) || role.name().equalsIgnoreCase(key)) {
                return role;
            }
        }
        throw new IllegalArgumentException("Unknown agent role key: " + key);
    }

    private static Set<String> toSet(Array sqlArray) throws SQLException {
        if (sqlArray == null) {
            return Set.of();
        }
        String[] values = (String[]) sqlArray.getArray();
        return values == null ? Set.of() : Set.copyOf(Arrays.asList(values));
    }
}
