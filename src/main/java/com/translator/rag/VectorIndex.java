package com.translator.rag;

import com.translator.ContentHash;
import com.translator.provider.ProviderGateway;
import com.translator.provider.ProviderPolicy.Route;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;

/** Bounded exact pgvector search. Indexing never keeps a JDBC transaction open during model I/O.
 * @author navneet.prabhakar
 */
@Service
public record VectorIndex(JdbcClient jdbc, ScopedTransactionExecutor tx, ProviderGateway gateway,
                          FeatureFlagService flags) {
    public record Batch(int indexed,boolean more,String profile) {}
    public record Query(String profile,String vector,int dimensions) {}
    private record Chunk(String id,String text) {}

    private String key(Route route) {
        return route.profile()+":"+ContentHash.sha256Hex(List.of(route.toString(),route.providerId(),route.endpoint(),
                route.model(),route.dimensions()).toString());
    }

    public Batch index(RequestSecurityContext ctx, boolean tenant,String document) {
        if (!flags.isFeatureEnabled(ctx,"rag.search")) throw new AccessDeniedException("Search disabled");
        String kind=tenant ? "TENANT_DOC" : "WORKSPACE_DOC";
        String table=tenant ? "tenant_rag_chunks" : "workspace_rag_chunks";
        long end=ProviderGateway.deadline();
        var route=gateway.embeddingRoute(ctx);
        String profile=key(route);
        var chunks=tx.inTenantScope(ctx,true, () -> jdbc.sql("""
                SELECT chunk_id FROM granted_chunks WHERE principal_id=? AND kind=? AND document_id=?
                  AND (embedding_profile_id IS DISTINCT FROM ? OR embedding IS NULL OR vector_dims(embedding)<>?)
                ORDER BY chunk_index LIMIT 17
                """).param(ctx.principalId()).param(kind).param(document).param(profile).param(route.dimensions())
                .query(String.class).list());
        int count=0;
        for (String id : chunks.stream().limit(16).toList()) {
            var chunk=tx.inTenantScope(ctx,true, () -> jdbc.sql("""
                    SELECT chunk_id,chunk_text FROM granted_chunks WHERE principal_id=? AND kind=? AND chunk_id=?
                    """).param(ctx.principalId()).param(kind).param(id).query((rs,n) -> new Chunk(rs.getString(1),rs.getString(2)))
                    .optional().orElseThrow(() -> new AccessDeniedException("Document changed")));
            String vector=Arrays.toString(gateway.embed(ctx,route,chunk.text(),end));
            count+=tx.inTenantScope(ctx,false, () -> jdbc.sql("UPDATE "+table+"""
                     SET embedding=?::vector,embedding_profile_id=? WHERE chunk_id=?
                     AND EXISTS (SELECT FROM granted_chunks WHERE principal_id=? AND kind=? AND chunk_id=?)
                     AND (embedding_profile_id IS DISTINCT FROM ? OR embedding IS NULL OR vector_dims(embedding)<>?)
                    """).param(vector).param(profile).param(id).param(ctx.principalId()).param(kind).param(id)
                    .param(profile).param(route.dimensions()).update());
        }
        return new Batch(count,chunks.size()>16,profile);
    }

    Query prepare(RequestSecurityContext ctx,String query,long deadline) {
        try {
            var route=gateway.embeddingRoute(ctx);
            String profile=key(route);
            boolean ready=tx.inTenantScope(ctx,true, () -> jdbc.sql("""
                    SELECT EXISTS(SELECT FROM granted_chunks WHERE principal_id=? AND embedding_profile_id=?
                        AND vector_dims(embedding)=?)
                    """).param(ctx.principalId()).param(profile).param(route.dimensions()).query(Boolean.class).single());
            if (ready) return new Query(profile,Arrays.toString(gateway.embed(ctx,route,query,deadline)),route.dimensions());
        } catch (AccessDeniedException | ProviderGateway.Unavailable unavailable) {
            // No vector or incompatible provider. Lexical retrieval still enforces the same grants.
        }
        return null;
    }
}
