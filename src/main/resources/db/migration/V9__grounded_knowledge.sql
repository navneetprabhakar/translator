-- Legacy chunks remain searchable. Do not claim a reconstructed original for an old upload.
ALTER TABLE workspace_document_versions ADD COLUMN original_text text, ADD COLUMN media_type text, ADD COLUMN title text;
ALTER TABLE tenant_document_versions ADD COLUMN original_text text, ADD COLUMN media_type text, ADD COLUMN title text;
ALTER TABLE query_contracts ADD COLUMN context_manifest jsonb NOT NULL DEFAULT '{}';

CREATE VIEW granted_chunks WITH (security_invoker=true) AS
SELECT 'WORKSPACE_DOC'::text AS kind,g.principal_id,d.document_id,d.title,c.version,c.chunk_id,c.chunk_index,
       d.document_id||'@v'||c.version||'#'||c.source_anchor AS ref,
       c.chunk_text,c.search_tsv,c.embedding,c.embedding_profile_id
FROM workspace_documents d JOIN workspace_document_grants g USING(workspace_id,document_id)
JOIN workspace_rag_chunks c USING(workspace_id,document_id)
WHERE d.latest_version=c.version
UNION ALL
SELECT 'TENANT_DOC',g.principal_id,d.document_id,d.title,c.version,c.chunk_id,c.chunk_index,
       d.document_id||'@v'||c.version||'#'||c.source_anchor,
       c.chunk_text,c.search_tsv,c.embedding,c.embedding_profile_id
FROM tenant_documents d JOIN tenant_document_grants g USING(workspace_id,tenant_id,document_id)
JOIN tenant_rag_chunks c USING(workspace_id,tenant_id,document_id)
WHERE d.latest_version=c.version;
GRANT SELECT ON granted_chunks TO translator_app;
