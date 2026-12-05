-- P3 Query-Only Generator Core: Scopes, QueryContracts, and Immutable QueryArtifacts (WT-scoped).

CREATE TABLE request_scopes (
    workspace_id    TEXT        NOT NULL,
    tenant_id       TEXT        NOT NULL,
    scope_id        TEXT        NOT NULL,
    principal_id    TEXT        NOT NULL REFERENCES principals (principal_id),
    policy_revision BIGINT      NOT NULL,
    context_hash    TEXT        NOT NULL,
    expires_at      TIMESTAMPTZ NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, scope_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE query_contracts (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    contract_id      TEXT        NOT NULL,
    scope_id         TEXT        NOT NULL,
    catalog_revision TEXT        NOT NULL,
    connection_id    TEXT        NOT NULL,
    language_family  TEXT        NOT NULL CHECK (language_family IN ('SQL', 'MONGODB', 'CYPHER')),
    dialect          TEXT        NOT NULL,
    contract_json    JSONB       NOT NULL,
    checks_json      JSONB       NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, contract_id),
    FOREIGN KEY (workspace_id, tenant_id, scope_id) REFERENCES request_scopes (workspace_id, tenant_id, scope_id),
    FOREIGN KEY (workspace_id, connection_id) REFERENCES connection_profiles (workspace_id, connection_id)
);

CREATE TABLE query_artifacts (
    workspace_id                 TEXT        NOT NULL,
    tenant_id                    TEXT        NOT NULL,
    artifact_id                  TEXT        NOT NULL,
    contract_id                  TEXT        NOT NULL,
    catalog_revision             TEXT        NOT NULL,
    dialect                      TEXT        NOT NULL,
    query_text                   TEXT        NOT NULL,
    user_parameters              JSONB       NOT NULL DEFAULT '{}'::jsonb,
    reserved_security_parameters JSONB       NOT NULL DEFAULT '[]'::jsonb,
    citations                    JSONB       NOT NULL DEFAULT '[]'::jsonb,
    checks_json                  JSONB       NOT NULL,
    created_at                   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, artifact_id),
    FOREIGN KEY (workspace_id, tenant_id, contract_id) REFERENCES query_contracts (workspace_id, tenant_id, contract_id)
);

DO $$
DECLARE
    tbl TEXT;
    wt_tables TEXT[] := ARRAY['request_scopes', 'query_contracts', 'query_artifacts'];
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
