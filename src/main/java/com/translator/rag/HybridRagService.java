package com.translator.rag;

import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Scoped hybrid retrieval service using Reciprocal Rank Fusion (RRF, k = 60).
 * Filters strictly by workspace_id, catalog_revision, and tenant_id before ranking.
 *
 * @author navneet.prabhakar
 */
@Service
public class HybridRagService {

    public static final int RRF_K = 60;

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;

    private final VectorIndex vectors;

    public HybridRagService(JdbcClient jdbcClient, ScopedTransactionExecutor tx) {
        this(jdbcClient,tx,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HybridRagService(JdbcClient jdbcClient, ScopedTransactionExecutor tx,VectorIndex vectors) {
        this.vectors=vectors;
        this.jdbcClient = jdbcClient;
        this.tx = tx;
    }

    public List<RetrievedHit> searchScoped(RequestSecurityContext context, String query, int limit) {
        return searchScoped(context, query, limit, null);
    }

    public List<RetrievedHit> searchScoped(RequestSecurityContext context, String query, int limit, Set<String> sources) {
        return searchScoped(context,query,limit,sources,null);
    }

    public List<RetrievedHit> searchScoped(RequestSecurityContext context, String query, int limit, Set<String> sources, String revision) {
        return search(context,query,limit,sources,revision,com.translator.provider.ProviderGateway.deadline()).hits();
    }

    public record Search(String mode,String profile,List<RetrievedHit> hits) {}

    public Search search(RequestSecurityContext context,String query,int limit,Set<String> sources,String revision,long deadline) {
        if (query==null || query.isBlank()) return new Search("LEXICAL_ONLY",null,List.of());
        if (query.length()>4096) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
        int effectiveLimit = Math.max(1, Math.min(limit, 50));

        return new AccessLedger(jdbcClient, tx).decide(context, "SEARCH", "knowledge", () -> {
            var flags = new FeatureFlagService(jdbcClient, tx);
            if (!flags.isFeatureEnabled(context, "rag.search")) throw new AccessDeniedException("Search disabled");
            boolean catalog = flags.isFeatureEnabled(context, "query.generation")
                    && flags.isFeatureEnabled(context, "connector.postgres");
            var vector=vectors==null ? null : vectors.prepare(context,query,deadline);
            return retrieve(context,query,effectiveLimit,catalog ? sources : Set.of(),revision,vector);
        });
    }

    private Search retrieve(RequestSecurityContext context,String query,int effectiveLimit,Set<String> sources,String revision,VectorIndex.Query vector) {
        return tx.inTenantScope(context, true, () -> {
            var allowed = jdbcClient.sql("""
                    SELECT DISTINCT b.source_id FROM current_source_bindings b
                    JOIN connection_grants g USING(workspace_id,tenant_id,connection_id)
                    JOIN tenant_memberships tm USING(workspace_id,tenant_id,principal_id)
                    WHERE b.workspace_id=? AND b.tenant_id=? AND g.principal_id=? AND b.policy_revision=?
                      AND tm.status='ACTIVE' AND g.operation='GENERATE'
                      AND g.object_scope @> jsonb_build_array(b.source_id)
                    """).param(context.workspaceId()).param(context.tenantId()).param(context.principalId())
                    .param(context.policyRevision()).query(String.class).list().stream()
                    .filter(id -> sources == null || sources.contains(id)).toArray(String[]::new);
            List<RetrievedHit> exactCatalog = jdbcClient.sql("""
                    SELECT csi.item_id, csi.title, csi.content_text, 1.0::double precision AS score
                    FROM valid_catalog_head h
                    JOIN catalog_search_index csi
                      ON h.workspace_id = csi.workspace_id
                     AND h.active_revision = csi.catalog_revision
                    WHERE h.workspace_id = ? AND h.active_revision=coalesce(?,h.active_revision) AND csi.item_id = ANY (?)
                      AND (
                          lower(csi.item_id) = lower(?)
                          OR EXISTS (SELECT 1 FROM unnest(csi.aliases) a WHERE lower(a) = lower(?))
                      )
                    LIMIT ?
                    """)
                    .param(context.workspaceId()).param(revision).param(allowed)
                    .param(query.trim())
                    .param(query.trim())
                    .param(effectiveLimit)
                    .query((rs, rowNum) -> new RetrievedHit(
                            "CATALOG",
                            rs.getString("item_id"),
                            rs.getString("title"),
                            rs.getString("content_text"),
                            rs.getDouble("score")
                    ))
                    .list();

            List<RetrievedHit> lexicalCatalog = jdbcClient.sql("""
                    SELECT csi.item_id, csi.title, csi.content_text,
                           ts_rank_cd(csi.search_tsv, plainto_tsquery('english', ?)) AS score
                    FROM valid_catalog_head h
                    JOIN catalog_search_index csi
                      ON h.workspace_id = csi.workspace_id
                     AND h.active_revision = csi.catalog_revision
                    WHERE h.workspace_id = ? AND h.active_revision=coalesce(?,h.active_revision) AND csi.item_id = ANY (?)
                      AND csi.search_tsv @@ plainto_tsquery('english', ?)
                    ORDER BY score DESC
                    LIMIT ?
                    """)
                    .param(query)
                    .param(context.workspaceId()).param(revision).param(allowed)
                    .param(query)
                    .param(effectiveLimit)
                    .query((rs, rowNum) -> new RetrievedHit(
                            "CATALOG",
                            rs.getString("item_id"),
                            rs.getString("title"),
                            rs.getString("content_text"),
                            rs.getDouble("score")
                    ))
                    .list();

            var documents=jdbcClient.sql("""
                    SELECT kind,ref,title,chunk_text,ts_rank_cd(search_tsv,plainto_tsquery('english',?)) AS score
                    FROM granted_chunks WHERE principal_id=? AND search_tsv @@ (
                        SELECT coalesce(string_agg(quote_literal(term),' | '),'')::tsquery
                        FROM unnest(tsvector_to_array(to_tsvector('english',?))) term
                    )
                    ORDER BY score DESC,kind,ref LIMIT ?
                    """).param(query).param(context.principalId()).param(query).param(effectiveLimit)
                    .query(HybridRagService::hit).list();
            if (vector==null) return new Search("LEXICAL_ONLY",null,
                    rrfFuse(List.of(exactCatalog,lexicalCatalog,documents),effectiveLimit));
            var matches=jdbcClient.sql("""
                    WITH allowed AS MATERIALIZED (
                        SELECT * FROM granted_chunks WHERE principal_id=? AND embedding_profile_id=? AND vector_dims(embedding)=?
                    )
                    SELECT kind,ref,title,chunk_text,1-(embedding <=> ?::vector) AS score
                    FROM allowed ORDER BY score DESC,kind,ref LIMIT ?
                    """).param(context.principalId()).param(vector.profile()).param(vector.dimensions())
                    .param(vector.vector()).param(effectiveLimit).query(HybridRagService::hit).list();
            return new Search("HYBRID",vector.profile(),rrfFuse(List.of(exactCatalog,lexicalCatalog,documents,matches),effectiveLimit));
        });
    }

    private static RetrievedHit hit(java.sql.ResultSet rs,int n) throws java.sql.SQLException {
        return new RetrievedHit(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getDouble(5));
    }

    public void recheck(RequestSecurityContext ctx,List<RetrievedHit> hits) {
        if (!new FeatureFlagService(jdbcClient,tx).isFeatureEnabled(ctx,"rag.search"))
            throw new AccessDeniedException("Search disabled");
        tx.inTenantScope(ctx,true, () -> {
            for (var hit:hits) {
                if ("CATALOG".equals(hit.scopeKind())) continue;
                if (!jdbcClient.sql("SELECT EXISTS(SELECT FROM granted_chunks WHERE principal_id=? AND kind=? AND ref=?)")
                        .param(ctx.principalId()).param(hit.scopeKind()).param(hit.itemId()).query(Boolean.class).single())
                    throw new AccessDeniedException("Document changed");
            }
            return null;
        });
    }

    public static List<RetrievedHit> rrfFuse(List<List<RetrievedHit>> rankedLists, int limit) {
        Map<String, RrfAccumulator> merged = new LinkedHashMap<>();
        for (List<RetrievedHit> list : rankedLists) {
            for (int rank = 0; rank < list.size(); rank++) {
                RetrievedHit hit = list.get(rank);
                String key = hit.scopeKind() + ":" + hit.itemId();
                double rrfDelta = 1.0 / (RRF_K + rank + 1);
                merged.compute(key, (ignored, existing) -> {
                    if (existing == null) {
                        return new RrfAccumulator(hit, rrfDelta);
                    }
                    return new RrfAccumulator(existing.hit(), existing.score() + rrfDelta);
                });
            }
        }
        return merged.values().stream()
                .sorted(Comparator.comparingDouble(RrfAccumulator::score).reversed())
                .limit(limit)
                .map(acc -> new RetrievedHit(
                        acc.hit().scopeKind(),
                        acc.hit().itemId(),
                        acc.hit().title(),
                        acc.hit().snippet(),
                        acc.score()
                ))
                .toList();
    }

    public record RetrievedHit(
            String scopeKind,
            String itemId,
            String title,
            String snippet,
            double score
    ) {
    }

    private record RrfAccumulator(RetrievedHit hit, double score) {
    }
}
