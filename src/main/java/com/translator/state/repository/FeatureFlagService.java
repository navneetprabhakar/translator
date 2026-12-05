package com.translator.state.repository;

import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * Evaluates effective feature availability by intersecting global emergency/default flags,
 * workspace enablement, and customer restrictions. Lower layers cannot override higher denials.
 *
 * @author navneet.prabhakar
 */
@Service
public class FeatureFlagService {

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;

    public FeatureFlagService(JdbcClient jdbcClient, ScopedTransactionExecutor tx) {
        this.jdbcClient = jdbcClient;
        this.tx = tx;
    }

    public boolean isFeatureEnabled(RequestSecurityContext context, String featureKey) {
        if (featureKey == null || featureKey.isBlank()) {
            throw new IllegalArgumentException("featureKey is required");
        }
        return Boolean.TRUE.equals(tx.inTenantScope(context, true, () -> {
            Optional<GlobalFlag> global = jdbcClient.sql("""
                    SELECT default_enabled, emergency_disabled
                    FROM feature_definitions
                    WHERE feature_key = ?
                    """)
                    .param(featureKey)
                    .query((rs, rowNum) -> new GlobalFlag(
                            rs.getBoolean("default_enabled"),
                            rs.getBoolean("emergency_disabled")
                    ))
                    .optional();

            if (global.isEmpty() || global.get().emergencyDisabled()) {
                return false;
            }

            Optional<Boolean> workspaceEnabled = jdbcClient.sql("""
                    SELECT enabled
                    FROM workspace_features
                    WHERE workspace_id = ? AND feature_key = ?
                    """)
                    .param(context.workspaceId())
                    .param(featureKey)
                    .query(Boolean.class)
                    .optional();

            boolean effectiveWorkspace = workspaceEnabled.orElse(global.get().defaultEnabled());
            if (!effectiveWorkspace) {
                return false;
            }

            Optional<Boolean> tenantEnabled = jdbcClient.sql("""
                    SELECT enabled
                    FROM tenant_features
                    WHERE workspace_id = ? AND tenant_id = ? AND feature_key = ?
                    """)
                    .param(context.workspaceId())
                    .param(context.tenantId())
                    .param(featureKey)
                    .query(Boolean.class)
                    .optional();

            return tenantEnabled.orElse(true);
        }));
    }

    private record GlobalFlag(boolean defaultEnabled, boolean emergencyDisabled) {
    }
}
