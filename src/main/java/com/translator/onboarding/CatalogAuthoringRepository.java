package com.translator.onboarding;

import com.translator.ContentHash;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.JoinKey;
import com.translator.onboarding.CatalogSpecModels.Cardinality;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.onboarding.SemanticCompilerService.ApprovedSourceInput;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence and publication repository for declarative catalog documents,
 * relationship proposals, snapshots, and search index entries.
 *
 * @author navneet.prabhakar
 */
@Repository
public class CatalogAuthoringRepository {

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;
    private final SemanticCompilerService compiler;
    private final ObjectMapper objectMapper;

    public CatalogAuthoringRepository(
            JdbcClient jdbcClient,
            ScopedTransactionExecutor tx,
            SemanticCompilerService compiler,
            ObjectMapper objectMapper
    ) {
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.compiler = compiler;
        this.objectMapper = objectMapper;
    }

    public int saveDocumentVersion(
            String workspaceId,
            DocKind docKind,
            String docId,
            DocStatus status,
            Object specObject,
            String actorId
    ) {
        String specJson = objectMapper.writeValueAsString(specObject);
        String specHash = ContentHash.sha256Hex(specJson);

        return tx.inWorkspaceScope(workspaceId, false, () -> {
            Optional<Integer> current = jdbcClient.sql("""
                    SELECT latest_revision
                    FROM catalog_documents
                    WHERE workspace_id = ? AND doc_kind = ? AND doc_id = ?
                    """)
                    .param(workspaceId)
                    .param(docKind.name())
                    .param(docId)
                    .query(Integer.class)
                    .optional();

            int nextRev = current.map(r -> r + 1).orElse(1);
            if (current.isEmpty()) {
                jdbcClient.sql("""
                        INSERT INTO catalog_documents (workspace_id, doc_kind, doc_id, latest_revision, version_lock)
                        VALUES (?, ?, ?, ?, 1)
                        """)
                        .param(workspaceId)
                        .param(docKind.name())
                        .param(docId)
                        .param(nextRev)
                        .update();
            } else {
                jdbcClient.sql("""
                        UPDATE catalog_documents
                        SET latest_revision = ?, version_lock = version_lock + 1, updated_at = now()
                        WHERE workspace_id = ? AND doc_kind = ? AND doc_id = ?
                        """)
                        .param(nextRev)
                        .param(workspaceId)
                        .param(docKind.name())
                        .param(docId)
                        .update();
            }

            jdbcClient.sql("""
                    INSERT INTO catalog_document_versions (
                        workspace_id, doc_kind, doc_id, revision, status, spec, spec_hash, created_by
                    ) VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?)
                    """)
                    .param(workspaceId)
                    .param(docKind.name())
                    .param(docId)
                    .param(nextRev)
                    .param(status.name())
                    .param(specJson)
                    .param(specHash)
                    .param(actorId)
                    .update();

            jdbcClient.sql("""
                    INSERT INTO catalog_validity (workspace_id, doc_kind, doc_id, revision, validity_status)
                    VALUES (?, ?, ?, ?, 'VALID')
                    """)
                    .param(workspaceId)
                    .param(docKind.name())
                    .param(docId)
                    .param(nextRev)
                    .update();

            return nextRev;
        });
    }

    public void approveRevision(String workspaceId, DocKind docKind, String docId, int revision, String actorId, String reason) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    UPDATE catalog_document_versions
                    SET status = 'APPROVED'
                    WHERE workspace_id = ? AND doc_kind = ? AND doc_id = ? AND revision = ?
                    """)
                    .param(workspaceId)
                    .param(docKind.name())
                    .param(docId)
                    .param(revision)
                    .update();

            jdbcClient.sql("""
                    INSERT INTO catalog_review_events (
                        workspace_id, decision_id, doc_kind, doc_id, revision, decision, actor_id, reason
                    ) VALUES (?, ?, ?, ?, ?, 'APPROVE', ?, ?)
                    """)
                    .param(workspaceId)
                    .param("rev_" + UUID.randomUUID())
                    .param(docKind.name())
                    .param(docId)
                    .param(revision)
                    .param(actorId)
                    .param(reason)
                    .update();
            return null;
        });
    }

    public void markDrifted(String workspaceId, DocKind docKind, String docId, int revision, String reason) {
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    UPDATE catalog_validity
                    SET validity_status = 'DRIFTED', reason = ?, checked_at = now()
                    WHERE workspace_id = ? AND doc_kind = ? AND doc_id = ? AND revision = ?
                    """)
                    .param(reason)
                    .param(workspaceId)
                    .param(docKind.name())
                    .param(docId)
                    .param(revision)
                    .update();
            return null;
        });
    }

    public void proposeRelationship(
            String workspaceId,
            String proposalId,
            String leftSourceId,
            String rightSourceId,
            String joinType,
            String leftColumn,
            String rightColumn,
            Cardinality cardinality,
            String origin,
            String decision
    ) {
        proposeRelationship(workspaceId, new AcceptedRelationship(proposalId, leftSourceId, rightSourceId,
                joinType, leftColumn, rightColumn, cardinality), origin, decision);
    }

    public void proposeRelationship(String workspaceId, AcceptedRelationship rel, String origin, String decision) {
        String keysJson = objectMapper.writeValueAsString(Map.of("leftColumn", rel.leftColumn(),
                "rightColumn", rel.rightColumn(), "additionalKeys", rel.additionalKeys()));
        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO relationship_proposals (
                        workspace_id, proposal_id, revision, left_source_id, right_source_id,
                        join_type, join_keys, cardinality, origin, decision
                    ) VALUES (?, ?, 1, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?)
                    ON CONFLICT (workspace_id, proposal_id, revision) DO UPDATE SET
                        left_source_id = EXCLUDED.left_source_id, right_source_id = EXCLUDED.right_source_id,
                        join_type = EXCLUDED.join_type, join_keys = EXCLUDED.join_keys,
                        origin = EXCLUDED.origin, cardinality = EXCLUDED.cardinality,
                        decision = EXCLUDED.decision
                    """)
                    .param(workspaceId)
                    .param(rel.proposalId())
                    .param(rel.leftSourceId())
                    .param(rel.rightSourceId())
                    .param(rel.joinType())
                    .param(keysJson)
                    .param(rel.cardinality().name())
                    .param(origin)
                    .param(decision)
                    .update();
            return null;
        });
    }

    public CompilationResult publishSnapshot(String workspaceId) {
        // Stage inputs and compile outside write locks, then commit atomically.
        StagedInputs staged = tx.inWorkspaceScope(workspaceId, true, () -> loadStagedInputs(workspaceId));
        CompilationResult result = compiler.compile(
                workspaceId,
                staged.policy(),
                staged.sources(),
                staged.relationships()
        );

        if (!result.success()) {
            String reportJson = objectMapper.writeValueAsString(Map.of("errors", result.errors()));
            tx.inWorkspaceScope(workspaceId, false, () -> {
                jdbcClient.sql("""
                        INSERT INTO catalog_builds (workspace_id, build_id, manifest_hash, compiler_version, status, validation_report)
                        VALUES (?, ?, 'FAILED', ?, 'FAILED', CAST(? AS JSONB))
                        """)
                        .param(workspaceId)
                        .param("bld_" + UUID.randomUUID())
                        .param(SemanticCompilerService.COMPILER_VERSION)
                        .param(reportJson)
                        .update();
                return null;
            });
            return result;
        }

        CompiledCatalog catalog = result.catalog();
        String manifestJson = objectMapper.writeValueAsString(Map.of(
                "workspaceId", workspaceId,
                "policy", catalog.policy(),
                "sourceIds", catalog.sources().keySet()
        ));
        String compiledGraphJson = objectMapper.writeValueAsString(catalog);

        tx.inWorkspaceScope(workspaceId, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO catalog_snapshots (
                        workspace_id, catalog_revision, manifest, compiled_graph, compiler_version
                    ) VALUES (?, ?, CAST(? AS JSONB), CAST(? AS JSONB), ?)
                    ON CONFLICT (workspace_id, catalog_revision) DO NOTHING
                    """)
                    .param(workspaceId)
                    .param(catalog.catalogRevision())
                    .param(manifestJson)
                    .param(compiledGraphJson)
                    .param(SemanticCompilerService.COMPILER_VERSION)
                    .update();

            for (ApprovedSourceInput src : staged.sources()) {
                jdbcClient.sql("""
                        INSERT INTO catalog_snapshot_documents (
                            workspace_id, catalog_revision, doc_kind, doc_id, revision
                        ) VALUES (?, ?, 'DATA_SOURCE', ?, ?)
                        ON CONFLICT (workspace_id, catalog_revision, doc_kind, doc_id) DO NOTHING
                        """)
                        .param(workspaceId)
                        .param(catalog.catalogRevision())
                        .param(src.docId())
                        .param(src.revision())
                        .update();
            }

            for (DataSourceSpec source : catalog.sources().values()) {
                String content = source.id() + " " + source.fqn() + " " + source.fields().stream()
                        .map(FieldSpec::name)
                        .reduce((a, b) -> a + " " + b)
                        .orElse("");
                jdbcClient.sql("""
                        INSERT INTO catalog_search_index (
                            workspace_id, catalog_revision, item_kind, item_id, title, aliases, content_text, search_tsv
                        ) VALUES (?, ?, 'DATA_SOURCE', ?, ?, ?, ?, to_tsvector('english', ?))
                        ON CONFLICT (workspace_id, catalog_revision, item_kind, item_id) DO NOTHING
                        """)
                        .param(workspaceId)
                        .param(catalog.catalogRevision())
                        .param(source.id())
                        .param(source.fqn())
                        .param(new String[]{source.id(), source.fqn()})
                        .param(content)
                        .param(content)
                        .update();
            }

            jdbcClient.sql("""
                    INSERT INTO workspace_catalog_head (workspace_id, active_revision, lock_version)
                    VALUES (?, ?, 1)
                    ON CONFLICT (workspace_id) DO UPDATE SET
                        active_revision = EXCLUDED.active_revision,
                        lock_version = workspace_catalog_head.lock_version + 1,
                        updated_at = now()
                    """)
                    .param(workspaceId)
                    .param(catalog.catalogRevision())
                    .update();

            jdbcClient.sql("""
                    INSERT INTO catalog_builds (workspace_id, build_id, manifest_hash, compiler_version, status)
                    VALUES (?, ?, ?, ?, 'PUBLISHED')
                    """)
                    .param(workspaceId)
                    .param("bld_" + UUID.randomUUID())
                    .param(catalog.catalogRevision())
                    .param(SemanticCompilerService.COMPILER_VERSION)
                    .update();
            return null;
        });

        return result;
    }

    public Optional<CompiledCatalog> loadActiveSnapshot(String workspaceId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT s.compiled_graph::text
                FROM workspace_catalog_head h
                JOIN catalog_snapshots s
                  ON h.workspace_id = s.workspace_id
                 AND h.active_revision = s.catalog_revision
                WHERE h.workspace_id = ?
                """)
                .param(workspaceId)
                .query(String.class)
                .optional()
                .map(json -> objectMapper.readValue(json, CompiledCatalog.class)));
    }

    public Optional<DataSourceSpec> findLatestDataSource(String workspaceId, String docId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT v.spec::text
                FROM catalog_documents d
                JOIN catalog_document_versions v
                  ON d.workspace_id = v.workspace_id
                 AND d.doc_kind = v.doc_kind
                 AND d.doc_id = v.doc_id
                 AND d.latest_revision = v.revision
                WHERE d.workspace_id = ? AND d.doc_kind = 'DATA_SOURCE' AND d.doc_id = ?
                """)
                .param(workspaceId)
                .param(docId)
                .query(String.class)
                .optional()
                .map(json -> objectMapper.readValue(json, DataSourceSpec.class)));
    }

    private StagedInputs loadStagedInputs(String workspaceId) {
        WorkspacePolicySpec policy = jdbcClient.sql("""
                SELECT v.spec::text
                FROM catalog_document_versions v
                WHERE v.workspace_id = ?
                  AND v.doc_kind = 'WORKSPACE_POLICY'
                  AND v.status = 'APPROVED'
                ORDER BY v.revision DESC
                LIMIT 1
                """)
                .param(workspaceId)
                .query(String.class)
                .optional()
                .map(json -> objectMapper.readValue(json, WorkspacePolicySpec.class))
                .orElse(new WorkspacePolicySpec("POSTGRES", true, 100, 1000));

        List<ApprovedSourceInput> sources = jdbcClient.sql("""
                SELECT DISTINCT ON (v.doc_id)
                       v.doc_id, v.revision, v.status, cv.validity_status, v.spec::text AS spec_json
                FROM catalog_document_versions v
                LEFT JOIN catalog_validity cv
                  ON v.workspace_id = cv.workspace_id
                 AND v.doc_kind = cv.doc_kind
                 AND v.doc_id = cv.doc_id
                 AND v.revision = cv.revision
                WHERE v.workspace_id = ?
                  AND v.doc_kind = 'DATA_SOURCE'
                  AND v.status = 'APPROVED'
                ORDER BY v.doc_id, v.revision DESC
                """)
                .param(workspaceId)
                .query((rs, rowNum) -> new ApprovedSourceInput(
                        rs.getString("doc_id"),
                        rs.getInt("revision"),
                        DocStatus.valueOf(rs.getString("status")),
                        !"VALID".equals(rs.getString("validity_status")),
                        objectMapper.readValue(rs.getString("spec_json"), DataSourceSpec.class)
                ))
                .list();

        List<AcceptedRelationship> rels = jdbcClient.sql("""
                SELECT proposal_id, left_source_id, right_source_id, join_type,
                       join_keys->>'leftColumn' AS left_col,
                       join_keys->>'rightColumn' AS right_col,
                       coalesce(join_keys->'additionalKeys','[]'::jsonb)::text AS extra_keys,
                       cardinality
                FROM relationship_proposals
                WHERE workspace_id = ? AND decision = 'ACCEPTED'
                """)
                .param(workspaceId)
                .query((rs, rowNum) -> new AcceptedRelationship(
                        rs.getString("proposal_id"),
                        rs.getString("left_source_id"),
                        rs.getString("right_source_id"),
                        rs.getString("join_type"),
                        rs.getString("left_col"),
                        rs.getString("right_col"),
                        Cardinality.valueOf(rs.getString("cardinality")),
                        List.of(objectMapper.readValue(rs.getString("extra_keys"), JoinKey[].class))
                ))
                .list();

        return new StagedInputs(policy, sources, rels);
    }

    private record StagedInputs(
            WorkspacePolicySpec policy,
            List<ApprovedSourceInput> sources,
            List<AcceptedRelationship> relationships
    ) {
    }
}
