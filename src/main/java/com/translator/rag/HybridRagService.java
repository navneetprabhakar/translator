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

    public HybridRagService(JdbcClient jdbcClient, ScopedTransactionExecutor tx) {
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
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int effectiveLimit = Math.max(1, Math.min(limit, 50));

        return new AccessLedger(jdbcClient, tx).decide(context, "SEARCH", "knowledge", () -> {
            var flags = new FeatureFlagService(jdbcClient, tx);
            if (!flags.isFeatureEnabled(context, "rag.search")) throw new AccessDeniedException("Search disabled");
            boolean catalog = flags.isFeatureEnabled(context, "query.generation")
                    && flags.isFeatureEnabled(context, "connector.postgres");
            return retrieve(context, query, effectiveLimit, catalog ? sources : Set.of(),revision);
        });
    }

    private List<RetrievedHit> retrieve(RequestSecurityContext context, String query, int effectiveLimit, Set<String> sources, String revision) {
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

            List<RetrievedHit> workspaceDocs = jdbcClient.sql("""
                    SELECT c.document_id || '#' || c.source_anchor AS hit_id,
                           d.title, c.chunk_text,
                           ts_rank_cd(c.search_tsv, plainto_tsquery('english', ?)) AS score
                    FROM workspace_documents d
                    JOIN workspace_document_grants g ON g.workspace_id=d.workspace_id
                      AND g.document_id=d.document_id AND g.principal_id=?
                    JOIN workspace_rag_chunks c
                      ON d.workspace_id = c.workspace_id
                     AND d.document_id = c.document_id
                     AND d.latest_version = c.version
                    WHERE d.workspace_id = ?
                      AND c.search_tsv @@ plainto_tsquery('english', ?)
                    ORDER BY score DESC
                    LIMIT ?
                    """)
                    .param(query).param(context.principalId())
                    .param(context.workspaceId())
                    .param(query)
                    .param(effectiveLimit)
                    .query((rs, rowNum) -> new RetrievedHit(
                            "WORKSPACE_DOC",
                            rs.getString("hit_id"),
                            rs.getString("title"),
                            rs.getString("chunk_text"),
                            rs.getDouble("score")
                    ))
                    .list();

            List<RetrievedHit> tenantDocs = jdbcClient.sql("""
                    SELECT c.document_id || '#' || c.source_anchor AS hit_id,
                           d.title, c.chunk_text,
                           ts_rank_cd(c.search_tsv, plainto_tsquery('english', ?)) AS score
                    FROM tenant_documents d
                    JOIN tenant_document_grants g ON g.workspace_id=d.workspace_id
                      AND g.document_id=d.document_id AND g.principal_id=? AND g.tenant_id=d.tenant_id
                    JOIN tenant_rag_chunks c
                      ON d.workspace_id = c.workspace_id
                     AND d.tenant_id = c.tenant_id
                     AND d.document_id = c.document_id
                     AND d.latest_version = c.version
                    WHERE d.workspace_id = ?
                      AND d.tenant_id = ?
                      AND c.search_tsv @@ plainto_tsquery('english', ?)
                    ORDER BY score DESC
                    LIMIT ?
                    """)
                    .param(query).param(context.principalId())
                    .param(context.workspaceId())
                    .param(context.tenantId())
                    .param(query)
                    .param(effectiveLimit)
                    .query((rs, rowNum) -> new RetrievedHit(
                            "TENANT_DOC",
                            rs.getString("hit_id"),
                            rs.getString("title"),
                            rs.getString("chunk_text"),
                            rs.getDouble("score")
                    ))
                    .list();

            return rrfFuse(List.of(exactCatalog, lexicalCatalog, workspaceDocs, tenantDocs), effectiveLimit);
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
