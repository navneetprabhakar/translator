package com.translator.connector;

import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

/** Explicit offline observations for binding tests.
 * @author navneet.prabhakar
 */
public final class WarehouseFixture {
    public static WarehouseConnector tenantConnector(DestinationConnectionRegistry registry,
                                                     RequestSecurityContext ctx, String id) {
        return registry.resolveForTenant(ctx, id);
    }

    public static void observe(JdbcClient jdbc, ScopedTransactionExecutor tx, String workspace, String connection,
                        String fingerprint, String... tables) {
        tx.inWorkspaceScope(workspace, false, () -> {
            String id = UUID.randomUUID().toString();
            jdbc.sql("""
                    INSERT INTO schema_sync_runs(workspace_id,sync_id,connection_id,source_fingerprint,endpoint_hash,coverage,status)
                    SELECT workspace_id,?,connection_id,?,encode(sha256(convert_to(endpoint_uri,'UTF8')),'hex'),'PARTIAL','SUCCEEDED'
                    FROM connection_profiles WHERE workspace_id=? AND connection_id=?
                    """).param(id).param(fingerprint).param(workspace).param(connection).update();
            for (String table : tables) {
                jdbc.sql("""
                        INSERT INTO schema_observations(workspace_id,sync_id,source_id,fqn,object_kind,payload)
                        VALUES (?,?,?,?,'TABLE','{}')
                        """).param(workspace).param(id).param(table).param(table).update();
            }
            return null;
        });
    }
}
