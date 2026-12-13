-- Source grants use logical IDs. DISCOVER uses exact schema.table names before catalog publication.
ALTER TABLE connection_grants DROP CONSTRAINT connection_grants_operation_check;
ALTER TABLE connection_grants ADD CONSTRAINT connection_grants_operation_check
    CHECK (operation IN ('GENERATE','INSPECT','DISCOVER','UNMASK','EXECUTE','EXPORT'));
ALTER TABLE tenant_quotas ADD COLUMN request_count integer NOT NULL DEFAULT 0;
ALTER TABLE schema_sync_runs ADD COLUMN endpoint_hash text;
ALTER TABLE schema_sync_runs ADD COLUMN requested_objects text[] NOT NULL DEFAULT '{}';
INSERT INTO feature_definitions(feature_key, description, default_enabled) VALUES
    ('connector.postgres','PostgreSQL destination access',true),
    ('query.generation','Compile an authorized intent',true),
    ('rag.search','Read granted knowledge',true),
    ('evidence.export','Export authorized evidence',false)
ON CONFLICT DO NOTHING;

-- Newest version wins even on revocation. Never reuse an observation from another endpoint.
CREATE VIEW current_source_bindings WITH (security_invoker=true) AS
SELECT b.workspace_id,b.tenant_id,b.connection_id,b.binding_version,b.schema_fingerprint,
       m.key AS source_id,m.value #>> '{}' AS physical_table,t.policy_revision
FROM (SELECT DISTINCT ON (workspace_id,tenant_id,connection_id) *
      FROM customer_connection_bindings
      ORDER BY workspace_id,tenant_id,connection_id,binding_version DESC) b
JOIN workspaces w USING(workspace_id)
JOIN workspace_tenants t USING(workspace_id,tenant_id)
JOIN connection_profiles p USING(workspace_id,connection_id)
CROSS JOIN LATERAL jsonb_each(CASE WHEN jsonb_typeof(b.table_mappings)='object'
                                  THEN b.table_mappings ELSE '{}'::jsonb END) m
JOIN LATERAL (
    SELECT r.source_fingerprint,r.endpoint_hash,r.status,o.fqn
    FROM schema_sync_runs r LEFT JOIN schema_observations o ON o.workspace_id=r.workspace_id
        AND o.sync_id=r.sync_id AND o.fqn=m.value #>> '{}'
    WHERE r.workspace_id=b.workspace_id AND r.connection_id=b.connection_id
      AND (o.fqn IS NOT NULL OR (m.value #>> '{}')=ANY(r.requested_objects))
    ORDER BY r.observed_at DESC,r.sync_id DESC LIMIT 1
) latest ON true
WHERE b.status='ACTIVE' AND w.status='ACTIVE' AND t.status='ACTIVE'
  AND p.status='ACTIVE' AND p.engine='POSTGRES' AND p.dialect='POSTGRES'
  AND (p.allowed_objects='[]'::jsonb OR p.allowed_objects @> jsonb_build_array(m.value))
  AND jsonb_typeof(m.value)='string' AND btrim(b.schema_fingerprint)<>''
  AND latest.fqn IS NOT NULL AND latest.status='SUCCEEDED' AND latest.source_fingerprint=b.schema_fingerprint
  AND latest.endpoint_hash=encode(sha256(convert_to(p.endpoint_uri,'UTF8')),'hex');

GRANT SELECT ON current_source_bindings TO translator_app;
CREATE INDEX sync_lookup ON schema_sync_runs(workspace_id,connection_id,observed_at DESC);
CREATE INDEX observation_lookup ON schema_observations(workspace_id,fqn,sync_id);

-- Legacy artifacts without a pinned binding are ineligible for execution and export.
ALTER TABLE query_contracts ADD COLUMN binding_version integer;
ALTER TABLE query_contracts ADD COLUMN unmasked_sources text[] NOT NULL DEFAULT '{}';
