package com.translator.provider;

import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Resolves the latest route and tenant policy on every attempt. No credentials are cached.
 * @author navneet.prabhakar
 */
@Service
public record ProviderPolicy(JdbcClient jdbc, ScopedTransactionExecutor tx, FeatureFlagService flags, ObjectMapper mapper,
        @Value("${translator.analytics.enabled:false}") boolean analyticsEnabled) {
    public enum Task { INTENT, DESCRIPTION, EMBEDDING, ANALYTICS }

    public record Route(String id, int version, String providerId, String provider, String endpoint, String model,
                        String fallback, int seconds, String credential, String profile, int dimensions) {
        @Override public String toString() { return id + "@" + version; }
    }

    static AccessDeniedException denied() { return new AccessDeniedException("Provider route unavailable"); }

    public Route resolve(RequestSecurityContext ctx, Task task, String id) {
        if (task==Task.ANALYTICS && !analyticsEnabled) throw denied();
        ctx.assertNotExpired(Instant.now());
        if (!flags.isFeatureEnabled(ctx,"ai." + task.name().toLowerCase(Locale.ROOT))) throw denied();
        var routes = tx.inTenantScope(ctx,true, () -> jdbc.sql("""
                SELECT r.version,r.provider_id,p.provider,p.endpoint_url,r.model_id,r.fallback_route,
                       r.deadline_seconds,c.secret_ref,e.profile_id,e.version,e.dimensions,e.normalization
                FROM llm_routes r JOIN provider_configs p USING(workspace_id,provider_id)
                JOIN tenant_provider_credentials c USING(workspace_id,provider_id)
                JOIN workspace_tenants t USING(workspace_id,tenant_id)
                JOIN workspaces w USING(workspace_id)
                LEFT JOIN embedding_profiles e ON r.task_kind='EMBEDDING' AND e.workspace_id=r.workspace_id AND e.active
                     AND e.provider_id=r.provider_id AND e.model_id=r.model_id
                WHERE r.route_id=? AND r.task_kind=? AND r.active AND p.enabled AND c.enabled
                  AND t.status='ACTIVE' AND w.status='ACTIVE' AND t.policy_revision=?
                  AND r.version=(SELECT max(version) FROM llm_routes WHERE route_id=r.route_id)
                  AND EXISTS (SELECT FROM tenant_memberships WHERE principal_id=? AND status='ACTIVE')
                """).param(id).param(task.name()).param(ctx.policyRevision()).param(ctx.principalId())
                .query((rs,n) -> new Route(id,rs.getInt(1),rs.getString(2),rs.getString(3),rs.getString(4),
                        rs.getString(5),rs.getString(6),rs.getInt(7),rs.getString(8),
                        "L2".equals(rs.getString(12)) ? rs.getString(9)+"@"+rs.getInt(10) : null,rs.getInt(11))).list());
        if (routes.size()!=1) throw denied();
        var r = routes.getFirst();
        String endpoint = switch (r.provider()) {
            case "OPENAI" -> "https://api.openai.com/v1";
            case "ANTHROPIC" -> "https://api.anthropic.com";
            default -> throw denied();
        };
        if (!endpoint.equals(r.endpoint()) || r.model().isBlank() || r.seconds()<1 || r.seconds()>60
                || !r.credential().matches("env:TRANSLATOR_AI_[A-Z0-9_]+")
                || !flags.isFeatureEnabled(ctx,"ai."+r.provider().toLowerCase(Locale.ROOT))) throw denied();
        if (task==Task.EMBEDDING && (!r.provider().equals("OPENAI") || r.profile()==null
                || r.dimensions()<1 || r.dimensions()>3072 || r.fallback()!=null)) throw denied();
        return r;
    }

    String reserve(RequestSecurityContext ctx, int tokens) {
        return tx.inTenantScope(ctx,false, () -> {
            jdbc.sql("SELECT tenant_id FROM workspace_tenants WHERE tenant_id=? FOR UPDATE").param(ctx.tenantId()).query(String.class).single();
            jdbc.sql("""
                    UPDATE quota_reservations SET status='EXPIRED' WHERE operation='MODEL'
                    AND status='RESERVED' AND lease_expires_at<=now()
                    """).update();
            String id = UUID.randomUUID().toString();
            int count = jdbc.sql("""
                    INSERT INTO quota_reservations(workspace_id,tenant_id,reservation_id,operation,window_key,
                        estimated_tokens,status,lease_expires_at)
                    SELECT ?,?,?,'MODEL',date_trunc('hour',now())::text,?,'RESERVED',now()+interval '65 seconds'
                    WHERE (SELECT count(*) FROM quota_reservations WHERE operation='MODEL' AND status='RESERVED')
                        < coalesce((SELECT max_concurrent_queries FROM tenant_quota_policies),2)
                      AND ? + coalesce((SELECT sum(coalesce(settled_tokens,estimated_tokens))
                        FROM quota_reservations WHERE operation='MODEL' AND created_at>=date_trunc('hour',now())),0)
                        <= coalesce((SELECT max_llm_tokens_per_hour FROM tenant_quota_policies),200000)
                    """).param(ctx.workspaceId()).param(ctx.tenantId()).param(id).param(tokens).param(tokens).update();
            if (count!=1) throw new AccessDeniedException("Provider budget exceeded");
            return id;
        });
    }

    void finish(RequestSecurityContext ctx, String id, Route route, Task task, String promptVersion,
                String contextHash, long elapsedMs, int used, boolean success) {
        tx.inTenantScope(ctx,false, () -> {
            jdbc.sql("""
                    UPDATE quota_reservations SET status=?,settled_tokens=? WHERE reservation_id=? AND status='RESERVED'
                    """).param(success ? "SETTLED" : "RELEASED").param(used).param(id).update();
            var metadata = Map.of("request",ctx.requestId(),"provider",route.providerId(),"model",route.model(),
                    "task",task,"prompt",promptVersion,"contextHash",contextHash,"elapsedMs",elapsedMs,"tokens",used);
            return jdbc.sql("""
                    INSERT INTO tenant_audit_events(workspace_id,tenant_id,event_id,principal_id,action,
                        resource_type,resource_id,decision,policy_revision,metadata)
                    VALUES (?,?,?,?,'MODEL','ROUTE',?,?,?,?::jsonb)
                    """).param(ctx.workspaceId()).param(ctx.tenantId()).param(id).param(ctx.principalId())
                    .param(route.toString()).param(success ? "ALLOW" : "DENY").param(ctx.policyRevision())
                    .param(mapper.writeValueAsString(metadata)).update();
        });
    }
}
