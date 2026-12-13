package com.translator.onboarding;

import com.translator.ContentHash;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocKind;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.FieldSpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import com.translator.onboarding.SemanticCompilerService.ApprovedSourceInput;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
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

    public record Description(String sourceId, String field, String channel, String text, List<String> unknowns,
                              List<String> sourceRefs, String route, String model, String promptVersion,
                              String catalogRevision, String contextHash) {
        public Description(String sourceId,String field,String channel,String text) {
            this(sourceId,field,channel,text,List.of(),List.of(),null,null,null,null,null);
        }
    }
    public record Revision(DocKind kind, String id, int revision, String hash, String validity) {}
    public record Document(DocKind kind, String id, int revision, String status, Integer approvedRevision, String validity,
                           JsonNode spec) {}
    public record Head(long version, String revision) {}

    static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Catalog version or binding mismatch");
    }

    private void lock(String workspace) {
        jdbcClient.sql("SELECT workspace_id FROM workspaces WHERE workspace_id=? FOR UPDATE")
                .param(workspace).query(String.class).optional().orElseThrow(CatalogAuthoringRepository::conflict);
    }

    public Head head(String workspace) {
        return tx.inWorkspaceScope(workspace,true,this::current);
    }

    private Head current() {
        return jdbcClient.sql("SELECT lock_version,active_revision FROM workspace_catalog_head")
                .query((rs,n) -> new Head(rs.getLong(1),rs.getString(2))).optional().orElse(new Head(0,null));
    }

    public List<Document> documents(String workspace, DocKind kind, String id) {
        return tx.inWorkspaceScope(workspace,true, () -> jdbcClient.sql("""
                SELECT d.doc_kind,d.doc_id,v.revision,v.status,a.revision,a.validity_status,v.spec::text
                FROM catalog_documents d JOIN catalog_document_versions v USING(workspace_id,doc_kind,doc_id)
                LEFT JOIN approved_catalog_documents a USING(workspace_id,doc_kind,doc_id)
                WHERE (? AND d.latest_revision=v.revision) OR (d.doc_kind=? AND d.doc_id=?)
                ORDER BY d.doc_kind,d.doc_id,v.revision DESC
                """).param(kind==null).param(kind==null ? "" : kind.name()).param(id)
                .query((rs,n) -> new Document(DocKind.valueOf(rs.getString(1)),rs.getString(2),rs.getInt(3),
                        rs.getString(4),rs.getObject(5,Integer.class),rs.getString(6),objectMapper.readTree(rs.getString(7)))).list());
    }

    public record Note(String id,int revision,String text) {}

    public List<Note> reviewedNotes(String workspace,String catalog,String source,String field) {
        return tx.inWorkspaceScope(workspace,true, () -> jdbcClient.sql("""
                SELECT d.doc_id,d.revision,v.spec->>'text' FROM catalog_snapshot_documents d
                JOIN catalog_document_versions v USING(workspace_id,doc_kind,doc_id,revision)
                JOIN valid_catalog_head h ON h.workspace_id=d.workspace_id AND h.active_revision=d.catalog_revision
                WHERE d.catalog_revision=? AND d.doc_kind='DESCRIPTION' AND v.spec->>'channel'='HUMAN'
                  AND v.spec->>'sourceId'=? AND v.spec->>'field'=? ORDER BY d.doc_id LIMIT 5
                """).param(catalog).param(source).param(field)
                .query((rs,n) -> new Note(rs.getString(1),rs.getInt(2),rs.getString(3))).list());
    }

    public List<Map<String,Object>> builds(String workspace) {
        return tx.inWorkspaceScope(workspace,true, () -> jdbcClient.sql("""
                SELECT build_id,status,manifest_hash,validation_report::text AS report FROM catalog_builds
                ORDER BY created_at DESC LIMIT 50
                """).query().listOfRows());
    }

    public int draft(String workspace, DocKind kind, String id, int expected, JsonNode spec,
                     String actor) {
        if (!spec.isObject() || !id.matches("[A-Za-z_][A-Za-z0-9_-]{0,127}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Object value = switch (kind) {
            case DATA_SOURCE -> {
                var source = objectMapper.treeToValue(spec,DataSourceSpec.class);
                if (!id.equals(source.id()) || !"TABLE".equals(source.objectKind())) throw conflict();
                yield new DataSourceSpec(id,id,"TABLE",source.fields(),source.rlsPolicy(),source.mandatoryPredicate(),
                        source.partitionFields(),source.eventTimeField());
            }
            case RELATIONSHIP -> {
                var rel = objectMapper.treeToValue(spec,AcceptedRelationship.class);
                if (!id.equals(rel.proposalId()) || rel.leftSourceId()==null || rel.rightSourceId()==null) throw conflict();
                yield rel;
            }
            case DESCRIPTION -> {
                var d = objectMapper.treeToValue(spec,Description.class);
                if (d.sourceId()==null || d.field()==null || d.text()==null || d.text().isBlank()
                        || !("HUMAN".equals(d.channel()) || "AI_DRAFT".equals(d.channel()))) throw conflict();
                yield d;
            }
            case WORKSPACE_POLICY -> objectMapper.treeToValue(spec,WorkspacePolicySpec.class);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
        return save(workspace,kind,id,value,actor,expected);
    }

    private int save(String workspaceId, DocKind docKind, String docId,
                     Object specObject, String actorId, int expected) {
        String specJson = objectMapper.writeValueAsString(specObject);
        String specHash = ContentHash.sha256Hex(specJson);

        return tx.inWorkspaceScope(workspaceId, false, () -> {
            lock(workspaceId);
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

            if (current.orElse(0) != expected) throw conflict();
            if (current.isPresent() && jdbcClient.sql("""
                    SELECT EXISTS(SELECT FROM catalog_document_versions WHERE doc_kind=? AND doc_id=?
                        AND revision=? AND status=? AND spec_hash=?)
                    """).param(docKind.name()).param(docId).param(current.get()).param("DRAFT")
                    .param(specHash).query(Boolean.class).single()) return current.get();
            int nextRev = current.map(r -> r + 1).orElse(1);
            jdbcClient.sql("""
                    INSERT INTO catalog_documents(workspace_id,doc_kind,doc_id,latest_revision)
                    VALUES (?,?,?,?)
                    ON CONFLICT(workspace_id,doc_kind,doc_id) DO UPDATE SET
                        latest_revision=excluded.latest_revision,version_lock=catalog_documents.version_lock+1,updated_at=now()
                    """).param(workspaceId).param(docKind.name()).param(docId).param(nextRev).update();

            jdbcClient.sql("""
                    INSERT INTO catalog_document_versions (
                        workspace_id, doc_kind, doc_id, revision, status, spec, spec_hash, created_by
                    ) VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?)
                    """)
                    .param(workspaceId)
                    .param(docKind.name())
                    .param(docId)
                    .param(nextRev)
                    .param("DRAFT")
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

    public enum Decision { APPROVE, REJECT, REVOKE }

    public void review(String workspace, DocKind kind, String id, int revision, String actor, Decision decision, String reason) {
        tx.inWorkspaceScope(workspace,false, () -> {
            lock(workspace);
            int updated;
            if (decision == Decision.REVOKE) {
                updated = jdbcClient.sql("""
                        UPDATE catalog_validity SET validity_status='REVOKED',reason=?,checked_at=now()
                        WHERE doc_kind=? AND doc_id=? AND revision=? AND validity_status='VALID'
                          AND EXISTS (SELECT FROM catalog_document_versions WHERE doc_kind=? AND doc_id=?
                              AND revision=? AND status='APPROVED')
                        """).param(reason).param(kind.name()).param(id).param(revision)
                        .param(kind.name()).param(id).param(revision).update();
            } else {
                updated = jdbcClient.sql("""
                        UPDATE catalog_document_versions v SET status=?
                        FROM catalog_documents d WHERE d.workspace_id=v.workspace_id AND d.doc_kind=v.doc_kind
                        AND d.doc_id=v.doc_id AND d.latest_revision=v.revision AND v.status='DRAFT'
                        AND v.doc_kind=? AND v.doc_id=? AND v.revision=?
                        """).param(decision==Decision.APPROVE ? "APPROVED" : "RETIRED")
                        .param(kind.name()).param(id).param(revision).update();
            }
            if (updated!=1) throw conflict();
            return jdbcClient.sql("""
                    INSERT INTO catalog_review_events(workspace_id,decision_id,doc_kind,doc_id,revision,decision,actor_id,reason)
                    VALUES (?,?,?,?,?,?,?,?)
                    """).param(workspace).param(UUID.randomUUID().toString()).param(kind.name()).param(id)
                    .param(revision).param(decision.name()).param(actor).param(reason).update();
        });
    }

    public CompilationResult publishSnapshot(String workspaceId, long expectedVersion) {
        var staged = tx.inWorkspaceScope(workspaceId,true,this::stage);
        var compiled = compiler.compile(workspaceId,staged.policy(),staged.sources(),staged.relationships());
        var errors = new ArrayList<>(compiled.errors());
        errors.addAll(staged.errors());
        if (compiled.success()) {
            for (var d : staged.descriptions()) {
                var source = compiled.catalog().sources().get(d.sourceId());
                if (source==null || source.findField(d.field())==null) errors.add("Description references unknown field");
            }
        }
        if (!errors.isEmpty()) {
            var result = new CompilationResult(false,null,List.copyOf(errors));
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

        var graph = compiled.catalog();
        String manifestJson = objectMapper.writeValueAsString(new Manifest(SemanticCompilerService.COMPILER_VERSION,
                graph.catalogRevision(),staged.documents()));
        var catalog = new CompiledCatalog(workspaceId,"sha256:" + ContentHash.sha256Hex(manifestJson),
                graph.policy(),graph.sources(),graph.relationships());
        String compiledGraphJson = objectMapper.writeValueAsString(catalog);
        tx.inWorkspaceScope(workspaceId, false, () -> {
            lock(workspaceId);
            if (current().version()!=expectedVersion || !stage().documents().equals(staged.documents())) throw conflict();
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

            for (Revision src : staged.documents()) {
                jdbcClient.sql("""
                        INSERT INTO catalog_snapshot_documents (
                            workspace_id, catalog_revision, doc_kind, doc_id, revision
                        ) VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (workspace_id, catalog_revision, doc_kind, doc_id) DO NOTHING
                        """)
                        .param(workspaceId)
                        .param(catalog.catalogRevision())
                        .param(src.kind().name()).param(src.id())
                        .param(src.revision())
                        .update();
            }

            for (DataSourceSpec source : catalog.sources().values()) {
                String descriptions = staged.descriptions().stream().filter(d -> source.id().equals(d.sourceId())
                        && source.findField(d.field()).accessPolicy()==CatalogSpecModels.AccessPolicy.PUBLIC)
                        .map(d -> d.field()+" "+d.text()).collect(java.util.stream.Collectors.joining(" "));
                String content = source.id() + " " + descriptions + " " + source.fields().stream()
                        .filter(f -> f.accessPolicy()==CatalogSpecModels.AccessPolicy.PUBLIC)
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
                        .param(source.id())
                        .param(new String[]{source.id()})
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

        return new CompilationResult(true,catalog,List.of());
    }

    public Optional<CompiledCatalog> loadActiveSnapshot(String workspaceId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT s.compiled_graph::text
                FROM valid_catalog_head h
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

    private record Manifest(String compilerVersion, String graphHash, List<Revision> documents) {}
    private record StagedInputs(WorkspacePolicySpec policy, List<ApprovedSourceInput> sources,
                                List<AcceptedRelationship> relationships, List<Description> descriptions,
                                List<Revision> documents, List<String> errors) {}

    private StagedInputs stage() {
        var sources = new ArrayList<ApprovedSourceInput>();
        var policies = new ArrayList<WorkspacePolicySpec>();
        var relationships = new ArrayList<AcceptedRelationship>();
        var descriptions = new ArrayList<Description>();
        var errors = new ArrayList<String>();
        var docs = jdbcClient.sql("""
                SELECT doc_kind,doc_id,revision,spec_hash,validity_status,spec::text
                FROM approved_catalog_documents WHERE doc_kind IN ('WORKSPACE_POLICY','DATA_SOURCE','RELATIONSHIP','DESCRIPTION')
                ORDER BY doc_kind,doc_id
                """).query((rs,n) -> {
            var ref = new Revision(DocKind.valueOf(rs.getString(1)),rs.getString(2),rs.getInt(3),rs.getString(4),rs.getString(5));
            if (!"VALID".equals(ref.validity())) errors.add("Invalid revision: " + ref.id());
            String json = rs.getString(6);
            switch (ref.kind()) {
                case WORKSPACE_POLICY -> policies.add(objectMapper.readValue(json,WorkspacePolicySpec.class));
                case DATA_SOURCE -> {
                    var source = objectMapper.readValue(json,DataSourceSpec.class);
                    if (!ref.id().equals(source.id()) || !ref.id().equals(source.fqn()))
                        errors.add("Review legacy physical source as a logical document: " + ref.id());
                    sources.add(new ApprovedSourceInput(ref.id(),ref.revision(),DocStatus.APPROVED,false,source));
                }
                case RELATIONSHIP -> relationships.add(objectMapper.readValue(json,AcceptedRelationship.class));
                case DESCRIPTION -> descriptions.add(objectMapper.readValue(json,Description.class));
                default -> throw new IllegalStateException();
            }
            return ref;
        }).list();
        if (policies.size()!=1 || !"POSTGRES".equals(policies.getFirst().dialect()))
            errors.add("Exactly one approved PostgreSQL workspace policy required");
        return new StagedInputs(policies.isEmpty() ? null : policies.getFirst(),sources,relationships,descriptions,docs,errors);
    }
}
