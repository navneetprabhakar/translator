package com.translator.state.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.function.Supplier;

/**
 * Executes database work inside a short transaction with PostgreSQL transaction-local
 * workspace and tenant settings bound for forced Row-Level Security.
 *
 * @author navneet.prabhakar
 */
@Component
public class ScopedTransactionExecutor {

    private final JdbcClient jdbcClient;
    private final TransactionTemplate writeTemplate;
    private final TransactionTemplate readOnlyTemplate;
    private final Clock clock;

    @Autowired
    public ScopedTransactionExecutor(
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager
    ) {
        this(jdbcClient, transactionManager, Clock.systemUTC());
    }

    ScopedTransactionExecutor(
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;

        this.writeTemplate = new TransactionTemplate(transactionManager);
        this.writeTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        this.readOnlyTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readOnlyTemplate.setReadOnly(true);
    }

    public <T> T inWorkspaceScope(String workspaceId, boolean readOnly, Supplier<T> action) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("workspaceId must not be blank");
        }
        TransactionTemplate template = readOnly ? readOnlyTemplate : writeTemplate;
        return template.execute(status -> {
            setLocalConfig("app.workspace_id", workspaceId);
            // Clear any tenant GUC defensively within the new transaction.
            setLocalConfig("app.tenant_id", "");
            return action.get();
        });
    }

    public <T> T inTenantScope(RequestSecurityContext context, boolean readOnly, Supplier<T> action) {
        if (context == null) {
            throw new IllegalArgumentException("RequestSecurityContext is required");
        }
        context.assertNotExpired(clock.instant());

        TransactionTemplate template = readOnly ? readOnlyTemplate : writeTemplate;
        return template.execute(status -> {
            setLocalConfig("app.workspace_id", context.workspaceId());
            setLocalConfig("app.tenant_id", context.tenantId());
            return action.get();
        });
    }

    <T> T inIdentityScope(String workspace, String tenant, Supplier<T> lookup) {
        return readOnlyTemplate.execute(status -> {
            setLocalConfig("app.workspace_id", workspace);
            setLocalConfig("app.tenant_id", tenant);
            return lookup.get();
        });
    }

    private void setLocalConfig(String settingName, String value) {
        jdbcClient.sql("SELECT set_config(?, ?, true)")
                .param(settingName)
                .param(value)
                .query(String.class)
                .single();
    }
}
