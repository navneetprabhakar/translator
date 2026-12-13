-- Legacy observations have no reliable tenant attribution. Preserve them for admin review.
ALTER TABLE schema_sync_runs ADD COLUMN tenant_id text,
    ADD COLUMN requested_schema text,
    ADD COLUMN failure_code text,
    ADD UNIQUE (workspace_id,tenant_id,sync_id),
    ADD FOREIGN KEY (workspace_id,tenant_id) REFERENCES workspace_tenants(workspace_id,tenant_id);
ALTER TABLE schema_observations ADD COLUMN tenant_id text,
    ADD COLUMN object_hash text,
    ADD COLUMN dropped boolean NOT NULL DEFAULT false,
    ADD FOREIGN KEY (workspace_id,tenant_id,sync_id) REFERENCES schema_sync_runs(workspace_id,tenant_id,sync_id);
DO $$
DECLARE tbl text;
BEGIN
    FOREACH tbl IN ARRAY ARRAY['schema_sync_runs','schema_observations'] LOOP
        EXECUTE format('DROP POLICY ws_isolation ON %I',tbl);
        EXECUTE format('CREATE POLICY wt_isolation ON %I USING (
            workspace_id=nullif(current_setting(''app.workspace_id'',true),'''')
            AND tenant_id=nullif(current_setting(''app.tenant_id'',true),''''))',tbl);
    END LOOP;
END $$;

ALTER TABLE catalog_documents DROP CONSTRAINT catalog_documents_doc_kind_check,
    ADD CHECK (doc_kind IN ('WORKSPACE_POLICY','DATA_SOURCE','ENTITY','METRIC','RECORD_PROFILE',
        'RCA_PLAYBOOK','RELATIONSHIP','DESCRIPTION'));
-- Derive the approved pointer independently of latest_revision, including existing approvals.
CREATE VIEW approved_catalog_documents WITH (security_invoker=true) AS
SELECT DISTINCT ON (v.workspace_id,v.doc_kind,v.doc_id) v.*,
    CASE WHEN EXISTS (SELECT FROM catalog_review_events e WHERE e.workspace_id=v.workspace_id
        AND e.doc_kind=v.doc_kind AND e.doc_id=v.doc_id AND e.revision=v.revision AND e.decision='APPROVE')
        THEN cv.validity_status ELSE 'REVIEW_REQUIRED' END AS validity_status
FROM catalog_document_versions v LEFT JOIN catalog_validity cv USING(workspace_id,doc_kind,doc_id,revision)
WHERE v.status='APPROVED'
ORDER BY v.workspace_id,v.doc_kind,v.doc_id,v.revision DESC;

CREATE VIEW valid_catalog_head WITH (security_invoker=true) AS
SELECT h.* FROM workspace_catalog_head h JOIN catalog_snapshots s
ON s.workspace_id=h.workspace_id AND s.catalog_revision=h.active_revision
WHERE s.manifest ? 'documents' AND NOT EXISTS (
    SELECT FROM catalog_snapshot_documents d LEFT JOIN catalog_validity v USING(workspace_id,doc_kind,doc_id,revision)
    WHERE d.workspace_id=h.workspace_id AND d.catalog_revision=h.active_revision
      AND v.validity_status IS DISTINCT FROM 'VALID');

CREATE VIEW latest_observations WITH (security_invoker=true) AS
SELECT DISTINCT ON (workspace_id,tenant_id,connection_id,fqn)
    workspace_id,tenant_id,connection_id,fqn,sync_id,endpoint_hash,object_hash,dropped,payload,object_kind
FROM schema_sync_runs r JOIN schema_observations o USING(workspace_id,tenant_id,sync_id)
WHERE r.status='SUCCEEDED'
ORDER BY workspace_id,tenant_id,connection_id,fqn,r.observed_at DESC,sync_id DESC;

ALTER TABLE customer_connection_bindings ADD COLUMN object_hashes jsonb,
    ADD COLUMN catalog_revision text,
    ADD FOREIGN KEY (workspace_id,catalog_revision) REFERENCES catalog_snapshots(workspace_id,catalog_revision);
CREATE OR REPLACE VIEW current_source_bindings WITH (security_invoker=true) AS
SELECT b.workspace_id,b.tenant_id,b.connection_id,b.binding_version,b.schema_fingerprint,
       m.key AS source_id,m.value AS physical_table,t.policy_revision
FROM (SELECT DISTINCT ON (workspace_id,tenant_id,connection_id) *
      FROM customer_connection_bindings
      ORDER BY workspace_id,tenant_id,connection_id,binding_version DESC) b
JOIN workspaces w USING(workspace_id)
JOIN workspace_tenants t USING(workspace_id,tenant_id)
JOIN connection_profiles p USING(workspace_id,connection_id)
JOIN valid_catalog_head h USING(workspace_id)
CROSS JOIN LATERAL jsonb_each_text(b.table_mappings) m
JOIN latest_observations o ON o.workspace_id=b.workspace_id AND o.tenant_id=b.tenant_id
  AND o.connection_id=b.connection_id AND o.fqn=m.value
WHERE b.status='ACTIVE' AND w.status='ACTIVE' AND t.status='ACTIVE'
  AND p.status='ACTIVE' AND p.engine='POSTGRES' AND p.dialect='POSTGRES'
  AND (p.allowed_objects='[]'::jsonb OR p.allowed_objects @> jsonb_build_array(m.value))
  AND b.catalog_revision=h.active_revision AND NOT o.dropped AND o.object_hash=b.object_hashes->>m.key
  AND NOT EXISTS (
      SELECT FROM schema_sync_runs r JOIN schema_observations prior USING(workspace_id,tenant_id,sync_id)
      WHERE r.workspace_id=b.workspace_id AND r.tenant_id=b.tenant_id AND r.connection_id=b.connection_id
        AND r.status='SUCCEEDED' AND r.observed_at>b.verified_at AND prior.fqn=m.value
        AND (prior.dropped OR prior.object_hash<>o.object_hash))
  AND o.endpoint_hash=encode(sha256(convert_to(p.endpoint_uri,'UTF8')),'hex');
GRANT SELECT ON approved_catalog_documents, valid_catalog_head, latest_observations TO translator_app;
ALTER TABLE catalog_review_events DROP CONSTRAINT catalog_review_events_decision_check,
    ADD CHECK (decision IN ('APPROVE','REJECT','REVOKE'));
