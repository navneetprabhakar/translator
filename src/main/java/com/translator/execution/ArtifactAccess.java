package com.translator.execution;

import com.translator.runtime.AnalyticsEnabled;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Recheck artifact ownership, binding and operation grants before every evidence operation.
 * @author navneet.prabhakar
 */
@Component
@AnalyticsEnabled
public record ArtifactAccess(JdbcClient jdbc, ScopedTransactionExecutor tx, FeatureFlagService flags, AccessLedger ledger) {
    void requireEnabled(RequestSecurityContext ctx, boolean export) {
        if (!flags.isFeatureEnabled(ctx, "execution.enabled") || !flags.isFeatureEnabled(ctx, "connector.postgres")
                || !flags.isFeatureEnabled(ctx, "query.generation")
                || export && !flags.isFeatureEnabled(ctx, "evidence.export")) {
            throw new SecurityException("Operation disabled");
        }
    }

    public void require(RequestSecurityContext ctx, String fetch, String evidence, boolean export) {
        String operation = export ? "EXPORT" : "EXECUTE";
        ledger.decide(ctx, operation, export ? evidence : (fetch == null ? evidence : fetch), () -> {
            requireEnabled(ctx, export);
            boolean allowed = tx.inTenantScope(ctx, true, () -> jdbc.sql("""
                    SELECT EXISTS (
                        SELECT 1 FROM fetch_contracts f
                        JOIN query_contracts q USING(workspace_id,tenant_id,contract_id,connection_id)
                        JOIN request_scopes r ON r.workspace_id=q.workspace_id AND r.tenant_id=q.tenant_id AND r.scope_id=q.scope_id
                        JOIN query_artifacts a ON a.workspace_id=q.workspace_id AND a.tenant_id=q.tenant_id
                            AND a.status='READY' AND a.contract_id=q.contract_id AND a.artifact_id=f.contract_json->>'artifactId'
                        WHERE f.workspace_id=:ws AND f.tenant_id=:tenant AND r.principal_id=:principal
                          AND r.policy_revision=:rev AND f.expires_at>now()
                          AND a.query_text=f.contract_json->>'queryText' AND a.query_text<>''
                          AND a.user_parameters=f.contract_json->'userParameters'
                          AND a.reserved_security_parameters=f.contract_json->'reservedSecurityParameters'
                          AND f.fetch_ref=coalesce(:fetch, (SELECT e.fetch_ref FROM evidence_headers e
                              WHERE e.workspace_id=:ws AND e.tenant_id=:tenant AND e.evidence_id=:evidence))
                          AND EXISTS (SELECT 1 FROM tenant_memberships tm WHERE tm.workspace_id=:ws
                              AND tm.tenant_id=:tenant AND tm.principal_id=:principal AND tm.status='ACTIVE')
                          AND (cardinality(q.unmasked_sources)=0 OR (:raw AND EXISTS (
                              SELECT 1 FROM connection_grants u
                              JOIN tenant_memberships tm USING(workspace_id,tenant_id,principal_id)
                              WHERE u.workspace_id=:ws AND u.tenant_id=:tenant AND u.principal_id=:principal
                                AND u.connection_id=q.connection_id AND u.operation='UNMASK'
                                AND tm.status='ACTIVE' AND tm.pii_tier='UNMASKED'
                                AND u.object_scope @> to_jsonb(q.unmasked_sources))))
                          AND jsonb_array_length(q.contract_json->'sourceIds')>0
                          AND NOT EXISTS (
                              SELECT 1 FROM jsonb_array_elements_text(q.contract_json->'sourceIds') s(id)
                              WHERE NOT EXISTS (
                                  SELECT 1 FROM current_source_bindings b
                                  JOIN connection_grants g USING(workspace_id,tenant_id,connection_id)
                                  WHERE b.workspace_id=:ws AND b.tenant_id=:tenant AND b.connection_id=q.connection_id
                                    AND b.source_id=s.id AND b.policy_revision=:rev AND b.binding_version=q.binding_version
                                    AND g.principal_id=:principal AND g.operation IN ('GENERATE',:op)
                                    AND g.object_scope @> jsonb_build_array(s.id)
                                  HAVING count(*)=2)))
                    """).param("ws", ctx.workspaceId()).param("tenant", ctx.tenantId()).param("principal", ctx.principalId())
                    .param("raw", ctx.piiTier() == com.translator.state.security.PiiTier.UNMASKED)
                    .param("rev", ctx.policyRevision()).param("op", operation)
                    .param("fetch", fetch).param("evidence", evidence).query(Boolean.class).single());
            if (!allowed) throw new SecurityException("Artifact permission denied");
            return true;
        });
    }
}
