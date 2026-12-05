-- P1 Foundation Schema: Global (G), Workspace-scoped (W), and Workspace+Tenant-scoped (WT) tables.
-- Separate physical tables are used for workspace vs. tenant jobs and audits so tenant_id is never nullable on WT tables.

-- 1. Global directory and reference tables (G)
CREATE TABLE workspaces (
    workspace_id TEXT PRIMARY KEY,
    name         TEXT        NOT NULL,
    status       TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'ARCHIVED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE principals (
    principal_id   TEXT PRIMARY KEY,
    issuer         TEXT        NOT NULL,
    subject        TEXT        NOT NULL,
    principal_kind TEXT        NOT NULL CHECK (principal_kind IN ('HUMAN', 'SERVICE')),
    display_name   TEXT        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (issuer, subject)
);

CREATE TABLE feature_definitions (
    feature_key         TEXT PRIMARY KEY,
    description         TEXT        NOT NULL,
    default_enabled     BOOLEAN     NOT NULL DEFAULT false,
    emergency_disabled  BOOLEAN     NOT NULL DEFAULT false,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 2. Workspace-scoped tables (W)
CREATE TABLE workspace_tenants (
    workspace_id    TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    tenant_id       TEXT        NOT NULL,
    display_name    TEXT        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'REVOKED')),
    policy_revision BIGINT      NOT NULL DEFAULT 1,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id)
);

CREATE TABLE workspace_memberships (
    workspace_id TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    principal_id TEXT        NOT NULL REFERENCES principals (principal_id),
    role         TEXT        NOT NULL CHECK (role IN ('WORKSPACE_ADMIN', 'STEWARD', 'PLATFORM_OPERATOR', 'READER')),
    status       TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, principal_id, role)
);

CREATE TABLE workspace_features (
    workspace_id TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    feature_key  TEXT        NOT NULL REFERENCES feature_definitions (feature_key),
    enabled      BOOLEAN     NOT NULL,
    revision     BIGINT      NOT NULL DEFAULT 1,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, feature_key)
);

CREATE TABLE connection_profiles (
    workspace_id     TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    connection_id    TEXT        NOT NULL,
    engine           TEXT        NOT NULL CHECK (engine IN ('POSTGRES', 'BIGQUERY', 'DATABRICKS', 'DUCKDB', 'SNOWFLAKE', 'TRINO', 'MONGODB', 'CYPHER')),
    dialect          TEXT        NOT NULL,
    endpoint_uri     TEXT        NOT NULL,
    sharing_policy   TEXT        NOT NULL CHECK (sharing_policy IN ('DEDICATED_CREDENTIALS', 'SHARED_LOGICAL')),
    capabilities     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    allowed_objects  JSONB       NOT NULL DEFAULT '[]'::jsonb,
    status           TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, connection_id)
);

CREATE TABLE workspace_credentials (
    workspace_id     TEXT        NOT NULL,
    connection_id    TEXT        NOT NULL,
    credential_id    TEXT        NOT NULL,
    secret_ref       TEXT        NOT NULL,
    rotation_version INT         NOT NULL DEFAULT 1,
    dedicated_only   BOOLEAN     NOT NULL DEFAULT true,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, connection_id, credential_id),
    FOREIGN KEY (workspace_id, connection_id) REFERENCES connection_profiles (workspace_id, connection_id)
);

CREATE TABLE provider_configs (
    workspace_id TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    provider_id  TEXT        NOT NULL,
    provider     TEXT        NOT NULL CHECK (provider IN ('OPENAI', 'ANTHROPIC')),
    endpoint_url TEXT        NOT NULL,
    enabled      BOOLEAN     NOT NULL DEFAULT true,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, provider_id)
);

CREATE TABLE llm_routes (
    workspace_id     TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    route_id         TEXT        NOT NULL,
    version          INT         NOT NULL,
    task_kind        TEXT        NOT NULL,
    provider_id      TEXT        NOT NULL,
    model_id         TEXT        NOT NULL,
    fallback_route   TEXT,
    deadline_seconds INT         NOT NULL DEFAULT 60,
    active           BOOLEAN     NOT NULL DEFAULT true,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, route_id, version),
    FOREIGN KEY (workspace_id, provider_id) REFERENCES provider_configs (workspace_id, provider_id)
);

CREATE TABLE agent_configs (
    workspace_id       TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    agent_name         TEXT        NOT NULL,
    version            INT         NOT NULL,
    route_id           TEXT        NOT NULL,
    route_version      INT         NOT NULL,
    system_prompt      TEXT        NOT NULL,
    allowed_tools      TEXT[]      NOT NULL DEFAULT '{}',
    return_direct_tools TEXT[]     NOT NULL DEFAULT '{}',
    active             BOOLEAN     NOT NULL DEFAULT false,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, agent_name, version),
    FOREIGN KEY (workspace_id, route_id, route_version) REFERENCES llm_routes (workspace_id, route_id, version)
);

CREATE TABLE embedding_profiles (
    workspace_id  TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    profile_id    TEXT        NOT NULL,
    version       INT         NOT NULL,
    provider_id   TEXT        NOT NULL,
    model_id      TEXT        NOT NULL,
    dimensions    INT         NOT NULL CHECK (dimensions > 0),
    normalization TEXT        NOT NULL DEFAULT 'L2',
    active        BOOLEAN     NOT NULL DEFAULT true,
    PRIMARY KEY (workspace_id, profile_id, version),
    FOREIGN KEY (workspace_id, provider_id) REFERENCES provider_configs (workspace_id, provider_id)
);

CREATE TABLE workspace_background_jobs (
    workspace_id    TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    job_id          TEXT        NOT NULL,
    operation       TEXT        NOT NULL,
    principal_id    TEXT        NOT NULL REFERENCES principals (principal_id),
    idempotency_key TEXT        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('PENDING', 'LEASED', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    attempt_count   INT         NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMPTZ,
    payload         JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, job_id),
    UNIQUE (workspace_id, operation, idempotency_key)
);

CREATE TABLE workspace_audit_events (
    workspace_id    TEXT        NOT NULL REFERENCES workspaces (workspace_id),
    event_id        TEXT        NOT NULL,
    principal_id    TEXT        NOT NULL,
    action          TEXT        NOT NULL,
    resource_type   TEXT        NOT NULL,
    resource_id     TEXT        NOT NULL,
    decision        TEXT        NOT NULL CHECK (decision IN ('ALLOW', 'DENY')),
    policy_revision BIGINT      NOT NULL DEFAULT 1,
    metadata        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, event_id)
);

-- 3. Workspace + Tenant-scoped tables (WT)
CREATE TABLE tenant_memberships (
    workspace_id TEXT        NOT NULL,
    tenant_id    TEXT        NOT NULL,
    principal_id TEXT        NOT NULL REFERENCES principals (principal_id),
    role         TEXT        NOT NULL CHECK (role IN ('CUSTOMER_ADMIN', 'ANALYST', 'VIEWER')),
    pii_tier     TEXT        NOT NULL CHECK (pii_tier IN ('MASKED', 'UNMASKED')),
    status       TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, principal_id, role),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE tenant_features (
    workspace_id TEXT        NOT NULL,
    tenant_id    TEXT        NOT NULL,
    feature_key  TEXT        NOT NULL REFERENCES feature_definitions (feature_key),
    enabled      BOOLEAN     NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, feature_key),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE tenant_credentials (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    connection_id    TEXT        NOT NULL,
    credential_id    TEXT        NOT NULL,
    secret_ref       TEXT        NOT NULL,
    rotation_version INT         NOT NULL DEFAULT 1,
    enabled          BOOLEAN     NOT NULL DEFAULT true,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, connection_id, credential_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id),
    FOREIGN KEY (workspace_id, connection_id) REFERENCES connection_profiles (workspace_id, connection_id)
);

CREATE TABLE connection_grants (
    workspace_id  TEXT        NOT NULL,
    tenant_id     TEXT        NOT NULL,
    principal_id  TEXT        NOT NULL REFERENCES principals (principal_id),
    connection_id TEXT        NOT NULL,
    operation     TEXT        NOT NULL CHECK (operation IN ('GENERATE', 'INSPECT', 'EXECUTE', 'EXPORT')),
    object_scope  JSONB       NOT NULL DEFAULT '[]'::jsonb,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, principal_id, connection_id, operation),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id),
    FOREIGN KEY (workspace_id, connection_id) REFERENCES connection_profiles (workspace_id, connection_id)
);

CREATE TABLE tenant_provider_credentials (
    workspace_id TEXT        NOT NULL,
    tenant_id    TEXT        NOT NULL,
    provider_id  TEXT        NOT NULL,
    secret_ref   TEXT        NOT NULL,
    enabled      BOOLEAN     NOT NULL DEFAULT true,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, provider_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id),
    FOREIGN KEY (workspace_id, provider_id) REFERENCES provider_configs (workspace_id, provider_id)
);

CREATE TABLE tenant_quota_policies (
    workspace_id            TEXT        NOT NULL,
    tenant_id               TEXT        NOT NULL,
    max_concurrent_queries  INT         NOT NULL DEFAULT 2,
    max_scan_bytes_per_query BIGINT     NOT NULL DEFAULT 1073741824,
    max_scan_bytes_per_day  BIGINT      NOT NULL DEFAULT 10737418240,
    max_llm_tokens_per_hour BIGINT      NOT NULL DEFAULT 200000,
    evidence_ttl_hours      INT         NOT NULL DEFAULT 24,
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE tenant_quotas (
    workspace_id   TEXT        NOT NULL,
    tenant_id      TEXT        NOT NULL,
    window_key     TEXT        NOT NULL,
    active_queries INT         NOT NULL DEFAULT 0,
    scanned_bytes  BIGINT      NOT NULL DEFAULT 0,
    llm_tokens     BIGINT      NOT NULL DEFAULT 0,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, window_key),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE quota_reservations (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    reservation_id   TEXT        NOT NULL,
    operation        TEXT        NOT NULL,
    window_key       TEXT        NOT NULL,
    estimated_bytes  BIGINT      NOT NULL DEFAULT 0,
    settled_bytes    BIGINT,
    estimated_tokens BIGINT      NOT NULL DEFAULT 0,
    settled_tokens   BIGINT,
    status           TEXT        NOT NULL CHECK (status IN ('RESERVED', 'SETTLED', 'RELEASED', 'EXPIRED')),
    lease_expires_at TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, reservation_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE usage_records (
    workspace_id TEXT        NOT NULL,
    tenant_id    TEXT        NOT NULL,
    usage_id     TEXT        NOT NULL,
    request_id   TEXT        NOT NULL,
    provider_id  TEXT,
    route_id     TEXT,
    engine       TEXT,
    tokens_used  BIGINT      NOT NULL DEFAULT 0,
    bytes_scanned BIGINT     NOT NULL DEFAULT 0,
    recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, usage_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE tenant_background_jobs (
    workspace_id     TEXT        NOT NULL,
    tenant_id        TEXT        NOT NULL,
    job_id           TEXT        NOT NULL,
    operation        TEXT        NOT NULL,
    principal_id     TEXT        NOT NULL REFERENCES principals (principal_id),
    idempotency_key  TEXT        NOT NULL,
    status           TEXT        NOT NULL CHECK (status IN ('PENDING', 'LEASED', 'SUCCEEDED', 'FAILED', 'CANCELLED')),
    attempt_count    INT         NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMPTZ,
    payload          JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, job_id),
    UNIQUE (workspace_id, tenant_id, operation, idempotency_key),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

CREATE TABLE tenant_audit_events (
    workspace_id    TEXT        NOT NULL,
    tenant_id       TEXT        NOT NULL,
    event_id        TEXT        NOT NULL,
    principal_id    TEXT        NOT NULL,
    action          TEXT        NOT NULL,
    resource_type   TEXT        NOT NULL,
    resource_id     TEXT        NOT NULL,
    decision        TEXT        NOT NULL CHECK (decision IN ('ALLOW', 'DENY')),
    policy_revision BIGINT      NOT NULL DEFAULT 1,
    metadata        JSONB       NOT NULL DEFAULT '{}'::jsonb,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, tenant_id, event_id),
    FOREIGN KEY (workspace_id, tenant_id) REFERENCES workspace_tenants (workspace_id, tenant_id)
);

-- 4. Force Row-Level Security on all W and WT tables (fail closed when GUCs are absent or empty)
DO $$
DECLARE
    w_table TEXT;
    wt_table TEXT;
    w_tables TEXT[] := ARRAY[
        'workspace_tenants', 'workspace_memberships', 'workspace_features',
        'connection_profiles', 'workspace_credentials', 'provider_configs',
        'llm_routes', 'agent_configs', 'embedding_profiles',
        'workspace_background_jobs', 'workspace_audit_events'
    ];
    wt_tables TEXT[] := ARRAY[
        'tenant_memberships', 'tenant_features', 'tenant_credentials',
        'connection_grants', 'tenant_provider_credentials', 'tenant_quota_policies',
        'tenant_quotas', 'quota_reservations', 'usage_records',
        'tenant_background_jobs', 'tenant_audit_events'
    ];
BEGIN
    FOREACH w_table IN ARRAY w_tables LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', w_table);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', w_table);
        EXECUTE format(
            'CREATE POLICY ws_isolation ON %I USING (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), '''')) WITH CHECK (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), ''''))',
            w_table
        );
    END LOOP;

    FOREACH wt_table IN ARRAY wt_tables LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', wt_table);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', wt_table);
        EXECUTE format(
            'CREATE POLICY wt_isolation ON %I USING (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), '''') AND tenant_id = NULLIF(current_setting(''app.tenant_id'', true), '''')) WITH CHECK (workspace_id = NULLIF(current_setting(''app.workspace_id'', true), '''') AND tenant_id = NULLIF(current_setting(''app.tenant_id'', true), ''''))',
            wt_table
        );
    END LOOP;
END
$$;

-- 5. Grant runtime permissions to non-superuser app role when present
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'translator_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO translator_app;
    END IF;
END
$$;
