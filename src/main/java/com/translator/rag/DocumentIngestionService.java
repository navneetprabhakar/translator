package com.translator.rag;

import com.translator.ContentHash;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.ArrayList;
import java.util.List;

/**
 * Bounded document ingestion service for shared workspace documents (W)
 * and private tenant documents (WT). Never auto-promotes tenant content to workspace scope.
 *
 * @author navneet.prabhakar
 */
@Service
public class DocumentIngestionService {

    public static final int MAX_BYTES = 20 * 1024 * 1024;
    public static final int DEFAULT_CHUNK_CHARS = 800;
    public static final int DEFAULT_OVERLAP_CHARS = 100;

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;

    public DocumentIngestionService(JdbcClient jdbcClient, ScopedTransactionExecutor tx) {
        this.jdbcClient = jdbcClient;
        this.tx = tx;
    }

    public IngestResult ingestWorkspaceDocument(
            String workspaceId,
            String ownerId,
            String documentId,
            String title,
            String mediaType,
            String rawText
    ) {
        validate(mediaType,rawText);
        List<String> chunks = chunkText(rawText, DEFAULT_CHUNK_CHARS, DEFAULT_OVERLAP_CHARS);
        String contentHash = ContentHash.sha256Hex(rawText);

        int version = tx.inWorkspaceScope(workspaceId, false, () -> {
            Integer current = jdbcClient.sql("""
                    SELECT latest_version,owner_id FROM workspace_documents
                    WHERE workspace_id = ? AND document_id = ? FOR UPDATE
                    """)
                    .param(workspaceId).param(documentId)
                    .query((rs,n) -> {
                        if (!ownerId.equals(rs.getString(2))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                        return rs.getInt(1);
                    }).optional().orElse(null);

            int nextVer = current == null ? 1 : current + 1;
            if (current == null) {
                jdbcClient.sql("""
                        INSERT INTO workspace_documents (workspace_id, document_id, title, media_type, latest_version, owner_id)
                        VALUES (?, ?, ?, ?, 1, ?)
                        """)
                        .param(workspaceId).param(documentId).param(title).param(mediaType).param(ownerId)
                        .update();
                jdbcClient.sql("INSERT INTO workspace_document_grants (workspace_id, document_id, principal_id) VALUES (?,?,?)")
                        .param(workspaceId).param(documentId).param(ownerId).update();
            } else {
                jdbcClient.sql("""
                        UPDATE workspace_documents SET title = ?, media_type = ?, latest_version = ?
                        WHERE workspace_id = ? AND document_id = ?
                        """)
                        .param(title).param(mediaType).param(nextVer).param(workspaceId).param(documentId)
                        .update();
            }

            jdbcClient.sql("""
                    INSERT INTO workspace_document_versions (
                        workspace_id, document_id, version, content_hash, storage_ref, extraction_status, original_text, media_type, title
                    ) VALUES (?, ?, ?, ?, ?, 'READY', ?, ?, ?)
                    """)
                    .param(workspaceId).param(documentId).param(nextVer).param(contentHash)
                    .param("postgres://" + workspaceId + "/" + documentId + "/v" + nextVer)
                    .param(rawText).param(mediaType).param(title).update();

            jdbcClient.sql("""
                    INSERT INTO workspace_rag_chunks(workspace_id,document_id,version,chunk_id,chunk_index,source_anchor,chunk_text,search_tsv)
                    SELECT ?,?,?,'chk_'||gen_random_uuid(),n-1,'chunk:'||(n-1),body,to_tsvector('english',body)
                    FROM unnest(?::text[]) WITH ORDINALITY AS chunks(body,n)
                    """).param(workspaceId).param(documentId).param(nextVer).param(chunks.toArray(String[]::new)).update();
            return nextVer;
        });

        return new IngestResult(documentId, version, chunks.size(), contentHash);
    }

    public IngestResult ingestTenantDocument(
            RequestSecurityContext context,
            String documentId,
            String title,
            String mediaType,
            String rawText
    ) {
        validate(mediaType,rawText);
        List<String> chunks = chunkText(rawText, DEFAULT_CHUNK_CHARS, DEFAULT_OVERLAP_CHARS);
        String contentHash = ContentHash.sha256Hex(rawText);

        int version = tx.inTenantScope(context, false, () -> {
            Integer current = jdbcClient.sql("""
                    SELECT latest_version,owner_id FROM tenant_documents
                    WHERE workspace_id = ? AND tenant_id = ? AND document_id = ? FOR UPDATE
                    """)
                    .param(context.workspaceId()).param(context.tenantId()).param(documentId)
                    .query((rs,n) -> {
                        if (!context.principalId().equals(rs.getString(2))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                        return rs.getInt(1);
                    }).optional().orElse(null);

            int nextVer = current == null ? 1 : current + 1;
            if (current == null) {
                jdbcClient.sql("""
                        INSERT INTO tenant_documents (
                            workspace_id, tenant_id, document_id, title, media_type, latest_version, owner_id
                        ) VALUES (?, ?, ?, ?, ?, 1, ?)
                        """)
                        .param(context.workspaceId()).param(context.tenantId()).param(documentId)
                        .param(title).param(mediaType).param(context.principalId())
                        .update();
                jdbcClient.sql("INSERT INTO tenant_document_grants (workspace_id, tenant_id, document_id, principal_id) VALUES (?,?,?,?)")
                        .param(context.workspaceId()).param(context.tenantId()).param(documentId).param(context.principalId()).update();
            } else {
                jdbcClient.sql("""
                        UPDATE tenant_documents SET title = ?, media_type = ?, latest_version = ?
                        WHERE workspace_id = ? AND tenant_id = ? AND document_id = ?
                        """)
                        .param(title).param(mediaType).param(nextVer)
                        .param(context.workspaceId()).param(context.tenantId()).param(documentId)
                        .update();
            }

            jdbcClient.sql("""
                    INSERT INTO tenant_document_versions (
                        workspace_id, tenant_id, document_id, version, content_hash, storage_ref, extraction_status, original_text, media_type, title
                    ) VALUES (?, ?, ?, ?, ?, ?, 'READY', ?, ?, ?)
                    """)
                    .param(context.workspaceId()).param(context.tenantId()).param(documentId)
                    .param(nextVer).param(contentHash)
                    .param("postgres://" + context.workspaceId() + "/" + context.tenantId() + "/" + documentId + "/v" + nextVer)
                    .param(rawText).param(mediaType).param(title).update();

            jdbcClient.sql("""
                    INSERT INTO tenant_rag_chunks(workspace_id,tenant_id,document_id,version,chunk_id,chunk_index,source_anchor,chunk_text,search_tsv)
                    SELECT ?,?,?,?,'chk_'||gen_random_uuid(),n-1,'chunk:'||(n-1),body,to_tsvector('english',body)
                    FROM unnest(?::text[]) WITH ORDINALITY AS chunks(body,n)
                    """).param(context.workspaceId()).param(context.tenantId()).param(documentId).param(nextVer).param(chunks.toArray(String[]::new)).update();
            return nextVer;
        });

        return new IngestResult(documentId, version, chunks.size(), contentHash);
    }

    private static void validate(String mediaType,String text) {
        if (!"text/plain".equals(mediaType) && !"text/markdown".equals(mediaType))
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        if (text==null || text.isBlank() || text.indexOf(0)>=0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if (text.length()>MAX_BYTES || text.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES)
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    public static List<String> chunkText(String rawText, int maxChars, int overlapChars) {
        if (rawText == null || rawText.isBlank()) {
            throw new IllegalArgumentException("Document text must not be blank");
        }
        byte[] bytes = rawText.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Document exceeds extraction limit");
        }
        if (maxChars<2 || overlapChars<0 || overlapChars>=maxChars) throw new IllegalArgumentException("Invalid chunk limits");
        String normalized = rawText;
        if (normalized.length() <= maxChars) {
            return List.of(normalized);
        }
        List<String> chunks = new ArrayList<>();
        int step = Math.max(1, maxChars - overlapChars);
        for (int start = 0; start < normalized.length(); start += step) {
            int end = Math.min(normalized.length(), start + maxChars);
            if (chunks.size()>=30000) throw new IllegalArgumentException("Too many chunks");
            int begin=start>0 && Character.isLowSurrogate(normalized.charAt(start)) ? start-1 : start;
            if (end<normalized.length() && Character.isLowSurrogate(normalized.charAt(end))) end--;
            chunks.add(normalized.substring(begin, end));
            if (end == normalized.length()) {
                break;
            }
        }
        return List.copyOf(chunks);
    }

    public record IngestResult(String documentId, int version, int chunkCount, String contentHash) {
    }
}
