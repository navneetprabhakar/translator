-- P2 Discovery, Declarative Catalog Revisions, Immutable Snapshots, and Scoped Hybrid RAG.

CREATE EXTENSION IF NOT EXISTS vector;

-- 1. Workspace-scoped discovery and catalog authoring tables (W)
CREATE TABLE schema_sync_runs (
    workspace_id       TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    sync_id            TEXT        NOT NULL,
    connection_id      TEXT        NOT NULL,
    source_fingerprint TEXT        NOT NULL,
    coverage           TEXT        NOT NULL CHECK (coverage IN ('FULL', 'PARTIAL')),
    status             TEXT        NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED')),
    observed_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, sync_id),
    FOREIGN KEY (workspace_id, connection_id) REFERENCES connection_profiles (workspace_id, connection_id)
);

CREATE TABLE schema_observations (
    workspace_id TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    sync_id      TEXT        NOT NULL,
    source_id    TEXT        NOT NULL,
    fqn          TEXT        NOT NULL,
    object_kind  TEXT        NOT NULL CHECK (object_kind IN ('TABLE', 'VIEW', 'TABLE_VALUED_FUNCTION')),
    payload      JSONB       NOT NULL,
    observed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, sync_id, source_id),
    FOREIGN KEY (workspace_id, sync_id) REFERENCES schema_sync_runs (workspace_id, sync_id)
);

CREATE TABLE catalog_documents (
    workspace_id    TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    doc_kind        TEXT        NOT NULL CHECK (doc_kind IN ('WORKSPACE_POLICY', 'DATA_SOURCE', 'ENTITY', 'METRIC', 'RECORD_PROFILE', 'RCA_PLAYBOOK')),
    doc_id          TEXT        NOT NULL,
    latest_revision INT         NOT NULL DEFAULT 1,
    version_lock    BIGINT      NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, doc_kind, doc_id)
);

CREATE TABLE catalog_document_versions (
    workspace_id TEXT        NOT NULL,
    doc_kind     TEXT        NOT NULL,
    doc_id       TEXT        NOT NULL,
    revision     INT         NOT NULL,
    status       TEXT        NOT NULL CHECK (status IN ('DRAFT', 'APPROVED', 'RETIRED')),
    spec         JSONB       NOT NULL,
    spec_hash    TEXT        NOT NULL,
    source_refs  JSONB       NOT NULL DEFAULT '[]'::jsonb,
    created_by   TEXT        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, doc_kind, doc_id, revision),
    FOREIGN KEY (workspace_id, doc_kind, doc_id) REFERENCES catalog_documents (workspace_id, doc_kind, doc_id)
);

CREATE TABLE catalog_review_events (
    workspace_id TEXT        NOT NULL,
    decision_id  TEXT        NOT NULL,
    doc_kind     TEXT        NOT NULL,
    doc_id       TEXT        NOT NULL,
    revision     INT         NOT NULL,
    decision     TEXT        NOT NULL CHECK (decision IN ('APPROVE', 'REJECT')),
    actor_id     TEXT        NOT NULL,
    reason       TEXT,
    decided_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, decision_id),
    FOREIGN KEY (workspace_id, doc_kind, doc_id, revision) REFERENCES catalog_document_versions (workspace_id, doc_kind, doc_id, revision)
);

CREATE TABLE catalog_validity (
    workspace_id    TEXT        NOT NULL,
    doc_kind        TEXT        NOT NULL,
    doc_id          TEXT        NOT NULL,
    revision        INT         NOT NULL,
    validity_status TEXT        NOT NULL CHECK (validity_status IN ('VALID', 'DRIFTED', 'REVOKED')),
    reason          TEXT,
    checked_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, doc_kind, doc_id, revision),
    FOREIGN KEY (workspace_id, doc_kind, doc_id, revision) REFERENCES catalog_document_versions (workspace_id, doc_kind, doc_id, revision)
);

CREATE TABLE column_annotations (
    workspace_id  TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    annotation_id TEXT        NOT NULL,
    revision      INT         NOT NULL,
    source_id     TEXT        NOT NULL,
    field_path    TEXT        NOT NULL,
    channel       TEXT        NOT NULL CHECK (channel IN ('NATIVE', 'HUMAN', 'AI_DRAFT')),
    description   TEXT        NOT NULL,
    unknowns      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    status        TEXT        NOT NULL CHECK (status IN ('DRAFT', 'APPROVED')),
    model_ref     TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, annotation_id, revision)
);

CREATE TABLE relationship_proposals (
    workspace_id    TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    proposal_id     TEXT        NOT NULL,
    revision        INT         NOT NULL,
    left_source_id  TEXT        NOT NULL,
    right_source_id TEXT        NOT NULL,
    join_type       TEXT        NOT NULL CHECK (join_type IN ('INNER', 'LEFT')),
    join_keys       JSONB       NOT NULL,
    cardinality     TEXT        NOT NULL CHECK (cardinality IN ('ONE_TO_ONE', 'MANY_TO_ONE', 'ONE_TO_MANY', 'MANY_TO_MANY', 'UNKNOWN')),
    origin          TEXT        NOT NULL CHECK (origin IN ('DECLARED_FK', 'INFERRED', 'HUMAN')),
    decision        TEXT        NOT NULL CHECK (decision IN ('PROPOSED', 'ACCEPTED', 'REJECTED')),
    evidence        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, proposal_id, revision)
);

CREATE TABLE catalog_builds (
    workspace_id      TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    build_id          TEXT        NOT NULL,
    manifest_hash     TEXT        NOT NULL,
    compiler_version  TEXT        NOT NULL,
    status            TEXT        NOT NULL CHECK (status IN ('STAGED', 'PUBLISHED', 'FAILED')),
    validation_report JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, build_id)
);

CREATE TABLE catalog_snapshots (
    workspace_id     TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    catalog_revision TEXT        NOT NULL,
    manifest         JSONB       NOT NULL,
    compiled_graph   JSONB       NOT NULL,
    dialect_bindings JSONB       NOT NULL DEFAULT '{}'::jsonb,
    compiler_version TEXT        NOT NULL,
    published_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, catalog_revision)
);

CREATE TABLE catalog_snapshot_documents (
    workspace_id     TEXT NOT NULL,
    catalog_revision TEXT NOT NULL,
    doc_kind         TEXT NOT NULL,
    doc_id           TEXT NOT NULL,
    revision         INT  NOT NULL,
    PRIMARY KEY (workspace_id, catalog_revision, doc_kind, doc_id),
    FOREIGN KEY (workspace_id, catalog_revision) REFERENCES catalog_snapshots (workspace_id, catalog_revision),
    FOREIGN KEY (workspace_id, doc_kind, doc_id, revision) REFERENCES catalog_document_versions (workspace_id, doc_kind, doc_id, revision)
);

CREATE TABLE workspace_catalog_head (
    workspace_id    TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    active_revision TEXT        NOT NULL,
    lock_version    BIGINT      NOT NULL DEFAULT 1,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id),
    FOREIGN KEY (workspace_id, active_revision) REFERENCES catalog_snapshots (workspace_id, catalog_revision)
);

CREATE TABLE catalog_search_index (
    workspace_id         TEXT        NOT NULL,
    catalog_revision     TEXT        NOT NULL,
    item_kind            TEXT        NOT NULL,
    item_id              TEXT        NOT NULL,
    title                TEXT        NOT NULL,
    aliases              TEXT[]      NOT NULL DEFAULT '{}',
    content_text         TEXT        NOT NULL,
    search_tsv           TSVECTOR    NOT NULL,
    embedding_profile_id TEXT,
    embedding            VECTOR,
    metadata             JSONB       NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY (workspace_id, catalog_revision, item_kind, item_id),
    FOREIGN KEY (workspace_id, catalog_revision) REFERENCES catalog_snapshots (workspace_id, catalog_revision)
);

CREATE INDEX idx_catalog_search_tsv ON catalog_search_index USING GIN (search_tsv);

-- 2. Workspace-scoped RAG document storage (W)
CREATE TABLE workspace_documents (
    workspace_id   TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    document_id    TEXT        NOT NULL,
    title          TEXT        NOT NULL,
    media_type     TEXT        NOT NULL,
    latest_version INT         NOT NULL DEFAULT 1,
    owner_id       TEXT        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, document_id)
);

CREATE TABLE workspace_document_versions (
    workspace_id      TEXT        NOT NULL,
    document_id       TEXT        NOT NULL,
    version           INT         NOT NULL,
    content_hash      TEXT        NOT NULL,
    storage_ref       TEXT        NOT NULL,
    extraction_status TEXT        NOT NULL CHECK (extraction_status IN ('READY', 'FAILED')),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, document_id, version),
    FOREIGN KEY (workspace_id, document_id) REFERENCES workspace_documents (workspace_id, document_id)
);

CREATE TABLE workspace_rag_chunks (
    workspace_id         TEXT        NOT NULL,
    document_id          TEXT        NOT NULL,
    version              INT         NOT NULL,
    chunk_id             TEXT        NOT NULL,
    chunk_index          INT         NOT NULL,
    source_anchor        TEXT        NOT NULL,
    chunk_text           TEXT        NOT NULL,
    search_tsv           TSVECTOR    NOT NULL,
    embedding_profile_id TEXT,
    embedding            VECTOR,
    PRIMARY KEY (workspace_id, chunk_id),
    FOREIGN KEY (workspace_id, document_id, version) REFERENCES workspace_document_versions (workspace_id, document_id, version)
);

CREATE INDEX idx_workspace_rag_tsv ON workspace_rag_chunks USING GIN (search_tsv);

CREATE TABLE workspace_document_grants (
    workspace_id TEXT        NOT NULL,
    document_id  TEXT        NOT NULL,
    principal_id TEXT        NOT NULL REFERENCES principals (principal_id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, document_id, principal_id),
    FOREIGN KEY (workspace_id, document_id) REFERENCES workspace_documents (workspace_id, document_id)
);

-- 3. Customer-scoped bindings and private RAG (WT)
CREATE TABLE customer_connection_bindings (
    workspace_id       TEXT        NOT NULL,
    tenant_id          TEXT        NOT NULL,
    connection_id      TEXT        NOT NULL,
    binding_version    INT         NOT NULL DEFAULT 1,
    schema_fingerprint TEXT        NOT NULL,
    table_mappings     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    status             TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'DRIFTED', 'REVOKED')),
    verified_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, connection_id, binding_version),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id),
    FOREIGN KEY (workspace_id, connection_id) REFERENCES connection_profiles (workspace_id, connection_id)
);

CREATE TABLE tenant_documents (
    workspace_id   TEXT        NOT NULL,
    tenant_id      TEXT        NOT NULL,
    document_id    TEXT        NOT NULL,
    title          TEXT        NOT NULL,
    media_type     TEXT        NOT NULL,
    latest_version INT         NOT NULL DEFAULT 1,
    owner_id       TEXT        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, document_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE tenant_document_versions (
    workspace_id      TEXT        NOT NULL,
    tenant_id         TEXT        NOT NULL,
    document_id       TEXT        NOT NULL,
    version           INT         NOT NULL,
    content_hash      TEXT        NOT NULL,
    storage_ref       TEXT        NOT NULL,
    extraction_status TEXT        NOT NULL CHECK (extraction_status IN ('READY', 'FAILED')),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, document_id, version),
    FOREIGN KEY (workspace_id, tenant_id, document_id) REFERENCES tenant_documents (workspace_id, tenant_id, document_id)
);

CREATE TABLE tenant_rag_chunks (
    workspace_id         TEXT        NOT NULL,
    tenant_id            TEXT        NOT NULL,
    document_id          TEXT        NOT NULL,
    version              INT         NOT NULL,
    chunk_id             TEXT        NOT NULL,
    chunk_index          INT         NOT NULL,
    source_anchor        TEXT        NOT NULL,
    chunk_text           TEXT        NOT NULL,
    search_tsv           TSVECTOR    NOT NULL,
    embedding_profile_id TEXT,
    embedding            VECTOR,
    PRIMARY KEY (workspace_id, tenant_id, chunk_id),
    FOREIGN KEY (workspace_id, tenant_id, document_id, version) REFERENCES tenant_document_versions (workspace_id, tenant_id, document_id, version)
);

CREATE INDEX idx_tenant_rag_tsv ON tenant_rag_chunks USING GIN (search_tsv);

CREATE TABLE tenant_document_grants (
    workspace_id TEXT        NOT NULL,
    tenant_id    TEXT        NOT NULL,
    document_id  TEXT        NOT NULL,
    principal_id TEXT        NOT NULL REFERENCES principals (principal_id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, document_id, principal_id),
    FOREIGN KEY (workspace_id, tenant_id, document_id) REFERENCES tenant_documents (workspace_id, tenant_id, document_id)
);

-- 4. Force RLS across all P2 W and WT tables
DO $$
DECLARE
    tbl TEXT;
    w_tables TEXT[] := ARRAY[
        'schema_sync_runs', 'schema_observations', 'catalog_documents',
        'catalog_document_versions', 'catalog_review_events', 'catalog_validity',
        'column_annotations', 'relationship_proposals', 'catalog_builds',
        'catalog_snapshots', 'catalog_snapshot_documents', 'workspace_catalog_head',
        'catalog_search_index', 'workspace_documents', 'workspace_document_versions',
        'workspace_rag_chunks', 'workspace_document_grants'
    ];
    wt_tables TEXT[] := ARRAY[
        'customer_connection_bindings', 'tenant_documents', 'tenant_document_versions',
        'tenant_rag_chunks', 'tenant_document_grants'
    ];
BEGIN
    FOREACH tbl IN ARRAY w_tables LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', tbl);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', tbl);
        EXECUTE format(
            'CREATE POLICY ws_isolation ON %I USING (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), '''')) WITH CHECK (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), ''''))',
            tbl
        );
    END LOOP;

    FOREACH tbl IN ARRAY wt_tables LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', tbl);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', tbl);
        EXECUTE format(
            'CREATE POLICY wt_isolation ON %I USING (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), '''') AND tenant_id = NULLIF(current_setting(''app.tenant_id'', true), '''')) WITH CHECK (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), '''') AND tenant_id = NULLIF(current_setting(''app.tenant_id'', true), ''''))',
            tbl
        );
    END LOOP;
END
$$;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'translator_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO translator_app;
    END IF;
END
$$;
