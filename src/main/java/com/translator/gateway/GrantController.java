package com.translator.gateway;

import com.translator.connector.PostgresWarehouseDialect;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** Grant replacement in the caller's current tenant. An empty list revokes access.
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/connections/{connectionId}/grants")
public record GrantController(SecurityContextResolver resolver, AccessLedger ledger,
                              ScopedTransactionExecutor tx, JdbcClient jdbc, PostgresWarehouseDialect dialect) {
    public enum Operation { DISCOVER, GENERATE, INSPECT, UNMASK, EXECUTE, EXPORT }
    public record Grant(@NotNull @Size(max=500) List<@NotBlank String> objects) {}

    @PutMapping("/{principalId}/{operation}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void replace(@PathVariable String workspaceId, @PathVariable String connectionId,
                        @PathVariable String principalId, @PathVariable Operation operation,
                        @Valid @RequestBody Grant grant, Authentication authentication) {
        RequestSecurityContext ctx = resolver.resolve(authentication);
        if (!ctx.workspaceId().equals(workspaceId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        ledger.decide(ctx, "GRANT_" + operation, connectionId + "/" + principalId, () -> {
            if (!ctx.roles().contains("WORKSPACE_ADMIN")) throw new AccessDeniedException("Administrator required");
            if (operation == Operation.DISCOVER && !grant.objects().stream().allMatch(dialect::validTableMapping)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected exact schema.table names");
            }
            return tx.inTenantScope(ctx, false, () -> {
                if (grant.objects().isEmpty()) {
                    return jdbc.sql("""
                            DELETE FROM connection_grants WHERE workspace_id=? AND tenant_id=?
                              AND principal_id=? AND connection_id=? AND operation=?
                            """).param(workspaceId).param(ctx.tenantId()).param(principalId)
                            .param(connectionId).param(operation.name()).update();
                }
                int changed = jdbc.sql("""
                        INSERT INTO connection_grants(workspace_id,tenant_id,principal_id,connection_id,operation,object_scope)
                        SELECT workspace_id,tenant_id,principal_id,?,?,to_jsonb(?::text[])
                        FROM tenant_memberships WHERE workspace_id=? AND tenant_id=? AND principal_id=? AND status='ACTIVE'
                        LIMIT 1 ON CONFLICT(workspace_id,tenant_id,principal_id,connection_id,operation)
                        DO UPDATE SET object_scope=excluded.object_scope
                        """).param(connectionId).param(operation.name()).param(grant.objects().toArray(String[]::new))
                        .param(workspaceId).param(ctx.tenantId()).param(principalId).update();
                if (changed != 1) throw new AccessDeniedException("Active tenant membership required");
                return changed;
            });
        });
    }
}
