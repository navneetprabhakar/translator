package com.translator.state.security;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;

import java.util.HashSet;
import java.util.Set;

/** Resolves verified issuer identities under both RLS settings.
 * @author navneet.prabhakar
 */
@Repository
public class PrincipalDirectory {
    private final JdbcClient jdbc;
    private final ScopedTransactionExecutor tx;

    public PrincipalDirectory(JdbcClient jdbc, ScopedTransactionExecutor tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public record Member(String id, Set<String> roles, boolean unmasked) {}

    public Member lookup(String issuer, String subject, String workspace, String tenant, long revision) {
        return tx.inIdentityScope(workspace, tenant, () -> jdbc.sql("""
                SELECT p.principal_id, tm.role, wm.role AS workspace_role, tm.pii_tier
                FROM principals p
                JOIN tenant_memberships tm USING (principal_id)
                JOIN workspace_tenants t USING (workspace_id, tenant_id)
                JOIN workspaces w USING (workspace_id)
                LEFT JOIN workspace_memberships wm ON wm.workspace_id=w.workspace_id
                    AND wm.principal_id=p.principal_id AND wm.status='ACTIVE'
                WHERE p.issuer=? AND p.subject=? AND tm.workspace_id=? AND tm.tenant_id=?
                  AND tm.status='ACTIVE' AND t.status='ACTIVE' AND w.status='ACTIVE' AND t.policy_revision=?
                """).param(issuer).param(subject).param(workspace).param(tenant).param(revision)
                .query(rs -> {
                    if (!rs.next()) throw new AccessDeniedException("No current membership");
                    String id = rs.getString("principal_id");
                    var roles = new HashSet<String>();
                    boolean unmasked = false;
                    do {
                        roles.add(rs.getString("role"));
                        if (rs.getString("workspace_role") != null) roles.add(rs.getString("workspace_role"));
                        unmasked |= "UNMASKED".equals(rs.getString("pii_tier"));
                    } while (rs.next());
                    return new Member(id, Set.copyOf(roles), unmasked);
                }));
    }
}
