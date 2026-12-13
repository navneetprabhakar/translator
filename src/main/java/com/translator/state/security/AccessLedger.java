package com.translator.state.security;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.function.Supplier;

/** Short transactions for tenant request accounting and durable authorization decisions.
 * @author navneet.prabhakar
 */
@Component
public record AccessLedger(JdbcClient jdbc, ScopedTransactionExecutor tx) {

    public <T> T decide(RequestSecurityContext ctx, String operation, String resource, Supplier<T> check) {
        boolean allowed = false;
        try {
            int charged = tx.inTenantScope(ctx, false, () -> jdbc.sql("""
                    INSERT INTO tenant_quotas(workspace_id,tenant_id,window_key,request_count)
                    VALUES (?, ?, 'access:' || floor(extract(epoch from now()) / 60)::bigint, 1)
                    ON CONFLICT (workspace_id,tenant_id,window_key) DO UPDATE
                    SET request_count=tenant_quotas.request_count+1, updated_at=now()
                    WHERE tenant_quotas.request_count < 600
                    """).param(ctx.workspaceId()).param(ctx.tenantId()).update());
            if (charged == 0) throw new AccessDeniedException("Tenant request limit reached");
            T result = check.get();
            allowed = true;
            return result;
        } finally {
            recordDecision(ctx, operation, resource, allowed);
        }
    }

    public void recordDecision(RequestSecurityContext ctx, String operation, String resource, boolean allowed) {
        String decision = allowed ? "ALLOW" : "DENY";
        tx.inTenantScope(ctx, false, () -> jdbc.sql("""
                INSERT INTO tenant_audit_events(workspace_id,tenant_id,event_id,principal_id,action,
                    resource_type,resource_id,decision,policy_revision,metadata)
                VALUES (?,?,?,?,?,'ACCESS',?,?,?,jsonb_build_object('requestId',?::text))
                """).param(ctx.workspaceId()).param(ctx.tenantId()).param(UUID.randomUUID().toString())
                .param(ctx.principalId()).param(operation).param(resource).param(decision)
                .param(ctx.policyRevision()).param(ctx.requestId()).update());
    }
}
