-- P5 Governed Execution, EvidenceStore, Conversations, ObservationLedger, and Multi-Agent Turn Runs.
-- All tables are WT-scoped (workspace_id + tenant_id NOT NULL) with FORCE ROW LEVEL SECURITY.

CREATE TABLE fetch_contracts (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    fetch_ref        TEXT        NOT NULL,
    contract_id      TEXT        NOT NULL,
    scope_id         TEXT        NOT NULL,
    catalog_revision TEXT        NOT NULL,
    connection_id    TEXT        NOT NULL,
    fetch_type       TEXT        NOT NULL CHECK (fetch_type IN ('METRIC', 'ENTITY_LOOKUP', 'ENTITY_OPENING_STATE', 'ENTITY_RESOLUTION', 'ENTITY_IDENTITY', 'RECORD', 'ADHOC_QUERY')),
    contract_json    JSONB       NOT NULL,
    integrity_hash   TEXT        NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, fetch_ref),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id),
    FOREIGN KEY (workspace_id, tenant_id, contract_id) REFERENCES query_contracts (workspace_id, tenant_id, contract_id)
);

CREATE TABLE evidence_headers (
    workspace_id        TEXT        NOT NULL,
    tenant_id           TEXT        NOT NULL,
    evidence_id         TEXT        NOT NULL,
    fetch_ref           TEXT        NOT NULL,
    execution_ref       TEXT        NOT NULL,
    catalog_revision    TEXT        NOT NULL,
    columns_json        JSONB       NOT NULL,
    fetched_rows        INT         NOT NULL,
    source_rows_total   INT,
    completeness_status TEXT        NOT NULL CHECK (completeness_status IN ('COMPLETE', 'PARTIAL', 'UNKNOWN')),
    truncation_cause    TEXT,
    page_count          INT         NOT NULL,
    byte_count          BIGINT      NOT NULL,
    status              TEXT        NOT NULL CHECK (status IN ('WRITING', 'VALID', 'EXPIRED', 'REVOKED')),
    expires_at          TIMESTAMPTZ NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, evidence_id),
    FOREIGN KEY (workspace_id, tenant_id, fetch_ref) REFERENCES fetch_contracts (workspace_id, tenant_id, fetch_ref)
);

CREATE TABLE evidence_pages (
    workspace_id TEXT        NOT NULL,
    tenant_id    TEXT        NOT NULL,
    evidence_id  TEXT        NOT NULL,
    page_no      INT         NOT NULL CHECK (page_no >= 1),
    row_count    INT         NOT NULL,
    byte_size    INT         NOT NULL,
    checksum     TEXT        NOT NULL,
    rows_json    JSONB       NOT NULL,
    PRIMARY KEY (workspace_id, tenant_id, evidence_id, page_no),
    FOREIGN KEY (workspace_id, tenant_id, evidence_id) REFERENCES evidence_headers (workspace_id, tenant_id, evidence_id)
);

CREATE TABLE execution_runs (
    workspace_id    TEXT        NOT NULL,
    tenant_id       TEXT        NOT NULL,
    execution_ref   TEXT        NOT NULL,
    fetch_ref       TEXT        NOT NULL,
    idempotency_key TEXT        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    rows_scanned    INT         NOT NULL DEFAULT 0,
    bytes_scanned   BIGINT      NOT NULL DEFAULT 0,
    evidence_id     TEXT,
    error_message   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at    TIMESTAMPTZ,
    PRIMARY KEY (workspace_id, tenant_id, execution_ref),
    UNIQUE (workspace_id, tenant_id, idempotency_key),
    FOREIGN KEY (workspace_id, tenant_id, fetch_ref) REFERENCES fetch_contracts (workspace_id, tenant_id, fetch_ref),
    FOREIGN KEY (workspace_id, tenant_id, evidence_id) REFERENCES evidence_headers (workspace_id, tenant_id, evidence_id)
);

CREATE TABLE conversations (
    workspace_id    TEXT        NOT NULL,
    tenant_id       TEXT        NOT NULL,
    conversation_id TEXT        NOT NULL,
    principal_id    TEXT        NOT NULL REFERENCES principals (principal_id),
    title           TEXT        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, conversation_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE conversation_messages (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    message_id       TEXT        NOT NULL,
    conversation_id  TEXT        NOT NULL,
    role             TEXT        NOT NULL CHECK (role IN ('USER', 'ASSISTANT', 'SYSTEM')),
    agent_role       TEXT        NOT NULL,
    content          TEXT        NOT NULL,
    packet_refs      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    catalog_revision TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, message_id),
    FOREIGN KEY (workspace_id, tenant_id, conversation_id) REFERENCES conversations (workspace_id, tenant_id, conversation_id)
);

CREATE INDEX idx_conv_messages_conv_created
    ON conversation_messages (workspace_id, tenant_id, conversation_id, created_at);

CREATE TABLE observation_ledger (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    observation_id   TEXT        NOT NULL,
    conversation_id  TEXT        NOT NULL,
    obs_key          TEXT        NOT NULL,
    obs_value        TEXT        NOT NULL,
    unit             TEXT,
    as_of            TIMESTAMPTZ NOT NULL,
    artifact_id      TEXT,
    evidence_id      TEXT,
    catalog_revision TEXT        NOT NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, observation_id),
    FOREIGN KEY (workspace_id, tenant_id, conversation_id) REFERENCES conversations (workspace_id, tenant_id, conversation_id)
);

CREATE INDEX idx_obs_ledger_conv_expiry
    ON observation_ledger (workspace_id, tenant_id, conversation_id, expires_at);

CREATE TABLE agent_turn_runs (
    workspace_id    TEXT        NOT NULL,
    tenant_id       TEXT        NOT NULL,
    turn_id         TEXT        NOT NULL,
    conversation_id TEXT        NOT NULL,
    request_id      TEXT        NOT NULL,
    routed_role     TEXT        NOT NULL CHECK (routed_role IN ('ORCHESTRATOR', 'PLANNING', 'QUERY_EXECUTION', 'RCA', 'RESULT_GENERATION')),
    status          TEXT        NOT NULL CHECK (status IN ('COMPLETED', 'CLARIFICATION_REQUIRED', 'DENIED', 'FAILED')),
    packet_json     JSONB       NOT NULL,
    review_json     JSONB       NOT NULL,
    trace_hops      JSONB       NOT NULL DEFAULT '[]'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, turn_id),
    FOREIGN KEY (workspace_id, tenant_id, conversation_id) REFERENCES conversations (workspace_id, tenant_id, conversation_id)
);

DO $$
DECLARE
    tbl TEXT;
    wt_tables TEXT[] := ARRAY[
        'fetch_contracts', 'evidence_headers', 'evidence_pages', 'execution_runs',
        'conversations', 'conversation_messages', 'observation_ledger', 'agent_turn_runs'
    ];
BEGIN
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
