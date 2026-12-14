package com.translator.execution;

import com.translator.runtime.AnalyticsEnabled;
import com.translator.ContentHash;
import com.translator.runtime.AgentContracts.EvidencePreview;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reference-only EvidenceStore persisting full bounded query rows in 500-row PostgreSQL pages,
 * exposing <=50-row previews to agents, and streaming host-only RFC-4180 CSV exports up to 10,000 rows.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class EvidenceStoreService {

    private final ArtifactAccess access;
    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;
    private final ObjectMapper objectMapper;
    private final int pageSize;
    private final int previewSize;
    private final int maxExportRows;
    private final int defaultTtlHours;

    public EvidenceStoreService(
            ArtifactAccess access,
            JdbcClient jdbcClient,
            ScopedTransactionExecutor tx,
            ObjectMapper objectMapper,
            @Value("${translator.evidence.page-size:500}") int pageSize,
            @Value("${translator.evidence.preview-size:50}") int previewSize,
            @Value("${translator.evidence.max-export-rows:10000}") int maxExportRows,
            @Value("${translator.evidence.default-ttl-hours:24}") int defaultTtlHours
    ) {
        this.access = access;
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.objectMapper = objectMapper;
        this.pageSize = Math.max(1, pageSize);
        this.previewSize = Math.max(1, Math.min(previewSize, 50));
        this.maxExportRows = Math.max(1, Math.min(maxExportRows, 10_000));
        this.defaultTtlHours = Math.max(1, defaultTtlHours);
    }

    public EvidencePreview storeExecutionResult(
            RequestSecurityContext ctx,
            String fetchRef,
            String executionRef,
            String catalogRevision,
            List<String> columns,
            List<Map<String, Object>> rows,
            boolean truncated
    ) {
        access.require(ctx, fetchRef, null, false);
        String evidenceId = "evd_" + UUID.randomUUID();
        String completeness = truncated ? "PARTIAL" : "COMPLETE";
        String truncationCause = truncated ? "RESULT_CAP_REACHED" : null;
        Instant expiresAt = Instant.now().plus(defaultTtlHours, ChronoUnit.HOURS);

        String columnsJson = objectMapper.writeValueAsString(columns);
        List<List<Map<String, Object>>> pages = partition(rows, pageSize);
        long totalBytes = 0;
        List<PagePayload> serializedPages = new ArrayList<>(pages.size());
        for (int i = 0; i < pages.size(); i++) {
            List<Map<String, Object>> pageRows = pages.get(i);
            String json = objectMapper.writeValueAsString(pageRows);
            int byteSize = json.getBytes(StandardCharsets.UTF_8).length;
            totalBytes += byteSize;
            serializedPages.add(new PagePayload(i + 1, pageRows.size(), byteSize, ContentHash.sha256Hex(json), json));
        }
        long finalTotalBytes = totalBytes;

        tx.inTenantScope(ctx, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO evidence_headers (
                        workspace_id, tenant_id, evidence_id, fetch_ref, execution_ref, catalog_revision,
                        columns_json, fetched_rows, source_rows_total, completeness_status, truncation_cause,
                        page_count, byte_count, status, expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS JSONB), ?, ?, ?, ?, ?, ?, 'WRITING', ?)
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(evidenceId)
                    .param(fetchRef)
                    .param(executionRef)
                    .param(catalogRevision)
                    .param(columnsJson)
                    .param(rows.size())
                    .param(truncated ? null : rows.size())
                    .param(completeness)
                    .param(truncationCause)
                    .param(serializedPages.size())
                    .param(finalTotalBytes)
                    .param(Timestamp.from(expiresAt))
                    .update();

            for (PagePayload page : serializedPages) {
                jdbcClient.sql("""
                        INSERT INTO evidence_pages (
                            workspace_id, tenant_id, evidence_id, page_no, row_count, byte_size, checksum, rows_json
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB))
                        """)
                        .param(ctx.workspaceId())
                        .param(ctx.tenantId())
                        .param(evidenceId)
                        .param(page.pageNo())
                        .param(page.rowCount())
                        .param(page.byteSize())
                        .param(page.checksum())
                        .param(page.json())
                        .update();
            }

            jdbcClient.sql("""
                    UPDATE evidence_headers SET status = 'VALID'
                    WHERE workspace_id = ? AND tenant_id = ? AND evidence_id = ?
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(evidenceId)
                    .update();
            return null;
        });

        List<Map<String, Object>> previewRows = rows.subList(0, Math.min(previewSize, rows.size()));
        return new EvidencePreview(evidenceId, executionRef, completeness, rows.size(), columns, previewRows);
    }

    /**
     * Host-only paginated read from materialized evidence_pages (never exposed to LLM tools).
     */
    public EvidencePageResult readPage(RequestSecurityContext ctx, String evidenceId, int pageNo) {
        access.require(ctx, null, evidenceId, false);
        if (pageNo < 1) {
            throw new IllegalArgumentException("pageNo must be >= 1");
        }
        return tx.inTenantScope(ctx, true, () -> {
            HeaderMeta header = jdbcClient.sql("""
                    SELECT columns_json::text, fetched_rows, page_count, completeness_status, status, expires_at
                    FROM evidence_headers
                    WHERE workspace_id = ? AND tenant_id = ? AND evidence_id = ?
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(evidenceId)
                    .query((rs, rowNum) -> new HeaderMeta(
                            objectMapper.readValue(rs.getString("columns_json"), new TypeReference<List<String>>() {}),
                            rs.getInt("fetched_rows"),
                            rs.getInt("page_count"),
                            rs.getString("completeness_status"),
                            rs.getString("status"),
                            rs.getTimestamp("expires_at").toInstant()
                    ))
                    .optional()
                    .orElseThrow(() -> new SecurityException("Evidence not found"));

            if (!"VALID".equals(header.status()) || header.expiresAt().isBefore(Instant.now())) {
                throw new SecurityException("Evidence is expired or invalid");
            }

            List<Map<String, Object>> rows = jdbcClient.sql("""
                    SELECT rows_json::text
                    FROM evidence_pages
                    WHERE workspace_id = ? AND tenant_id = ? AND evidence_id = ? AND page_no = ?
                    """)
                    .param(ctx.workspaceId())
                    .param(ctx.tenantId())
                    .param(evidenceId)
                    .param(pageNo)
                    .query(String.class)
                    .optional()
                    .<List<Map<String, Object>>>map(json -> objectMapper
                            .readerFor(new TypeReference<List<Map<String, Object>>>() {})
                            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                            .readValue(json))
                    .orElse(List.of());

            return new EvidencePageResult(
                    evidenceId, pageNo, header.pageCount(), header.fetchedRows(),
                    header.completenessStatus(), header.columns(), rows
            );
        });
    }

    /**
     * Host-only RFC-4180 CSV export capped at maxExportRows (10,000) with formula-injection protection.
     */
    public CsvExportResult exportCsv(RequestSecurityContext ctx, String evidenceId) {
        access.require(ctx, null, evidenceId, true);
        EvidencePageResult firstPage = readPage(ctx, evidenceId, 1);
        List<Map<String, Object>> collected = new ArrayList<>(firstPage.rows());
        int page = 2;
        while (collected.size() < maxExportRows && page <= firstPage.totalPages()) {
            EvidencePageResult next = readPage(ctx, evidenceId, page++);
            collected.addAll(next.rows());
        }
        boolean exportCapped = collected.size() > maxExportRows || (firstPage.totalRows() > maxExportRows);
        List<Map<String, Object>> exportRows = collected.subList(0, Math.min(maxExportRows, collected.size()));

        String csv = renderRfc4180Csv(firstPage.columns(), exportRows);
        return new CsvExportResult(evidenceId, exportRows.size(), exportCapped, firstPage.completenessStatus(), csv);
    }

    public static String renderRfc4180Csv(List<String> columns, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escapeCsvCell(columns.get(i)));
        }
        sb.append("\r\n");

        for (Map<String, Object> row : rows) {
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                Object val = row.get(columns.get(i));
                sb.append(escapeCsvCell(val == null ? "" : String.valueOf(val)));
            }
            sb.append("\r\n");
        }
        return sb.toString();
    }

    static String escapeCsvCell(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String safe = neutralizeSpreadsheetFormula(raw);
        boolean needsQuotes = safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r");
        if (!needsQuotes) {
            return safe;
        }
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    static String neutralizeSpreadsheetFormula(String value) {
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            return "'" + value;
        }
        return value;
    }

    private static List<List<Map<String, Object>>> partition(List<Map<String, Object>> rows, int size) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<List<Map<String, Object>>> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i += size) {
            out.add(rows.subList(i, Math.min(rows.size(), i + size)));
        }
        return out;
    }

    private record PagePayload(int pageNo, int rowCount, int byteSize, String checksum, String json) {
    }

    private record HeaderMeta(
            List<String> columns,
            int fetchedRows,
            int pageCount,
            String completenessStatus,
            String status,
            Instant expiresAt
    ) {
    }

    public record EvidencePageResult(
            String evidenceId,
            int pageNo,
            int totalPages,
            int totalRows,
            String completenessStatus,
            List<String> columns,
            List<Map<String, Object>> rows
    ) {
    }

    public record CsvExportResult(
            String evidenceId,
            int exportedRows,
            boolean exportCapped,
            String evidenceCompleteness,
            String csvContent
    ) {
    }
}
