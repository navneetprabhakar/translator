package com.translator.connector;

import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

/** Explicit offline observations for binding tests.
 * @author navneet.prabhakar
 */
public final class WarehouseFixture {
    public static void approve(com.translator.onboarding.CatalogAuthoringRepository repo,String workspace,
                               com.translator.onboarding.CatalogSpecModels.DocKind kind,String id,Object spec,String actor) {
        int revision = repo.draft(workspace,kind,id,0,tools.jackson.databind.json.JsonMapper.builder().build().valueToTree(spec),actor);
        repo.review(workspace,kind,id,revision,actor,com.translator.onboarding.CatalogAuthoringRepository.Decision.APPROVE,null);
    }

    public static WarehouseConnector tenantConnector(DestinationConnectionRegistry registry,
                                                     RequestSecurityContext ctx, String id) {
        return registry.resolveForTenant(ctx, id);
    }

    public static void observe(JdbcClient jdbc, ScopedTransactionExecutor tx, RequestSecurityContext ctx, String connection,
                        String fingerprint, String... tables) {
        String workspace = ctx.workspaceId();
        tx.inTenantScope(ctx, false, () -> {
            if ("restricted".equals(connection)) {
                jdbc.sql("""
                        INSERT INTO catalog_snapshots(workspace_id,catalog_revision,manifest,compiled_graph,compiler_version)
                        VALUES ('ws_1','fixture','{"documents":[]}','{}','fixture');
                        INSERT INTO workspace_catalog_head(workspace_id,active_revision) VALUES ('ws_1','fixture')
                        ON CONFLICT DO NOTHING
                        """).update();
            }
            String id = UUID.randomUUID().toString();
            jdbc.sql("""
                    INSERT INTO schema_sync_runs(workspace_id,tenant_id,sync_id,connection_id,source_fingerprint,endpoint_hash,coverage,status)
                    SELECT workspace_id,?,?,connection_id,?,encode(sha256(convert_to(endpoint_uri,'UTF8')),'hex'),'PARTIAL','SUCCEEDED'
                    FROM connection_profiles WHERE workspace_id=? AND connection_id=?
                    """).param(ctx.tenantId()).param(id).param(fingerprint).param(workspace).param(connection).update();
            for (String table : tables) {
                jdbc.sql("""
                        INSERT INTO schema_observations(workspace_id,tenant_id,object_hash,sync_id,source_id,fqn,object_kind,payload)
                        VALUES (?,?,?,?,?,?,'TABLE','{}')
                        """).param(workspace).param(ctx.tenantId()).param(fingerprint).param(id).param(table).param(table).update();
            }
            jdbc.sql("""
                    UPDATE customer_connection_bindings b SET catalog_revision=h.active_revision,
                      object_hashes=(SELECT jsonb_object_agg(key,?::text) FROM jsonb_each(b.table_mappings))
                    FROM valid_catalog_head h WHERE connection_id=? AND b.catalog_revision IS NULL
                    """).param(fingerprint).param(connection).update();
            return null;
        });
    }
}
