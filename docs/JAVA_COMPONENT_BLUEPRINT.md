# Java 21 Component Blueprint and Side-Project Roadmap

Version: 1.0.1

Date: 7 December 2026

Status: PostgreSQL remediation blueprint; aligned with product patch 2.1.1

Companions: [Product requirements](PRD.md) | [Architecture](ARCHITECTURE.md)

---

Remediation patch: [PostgreSQL vertical slice v2.1.1](POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md). This patch defines the current delivery order, detailed actions and acceptance gates. Broader P4–P7 requirements remain planned; names of existing classes or tables do not establish completion.

G0 uses @AnalyticsEnabled for the experimental bean group. ProviderPolicy rejects ANALYTICS routes when the server setting is off, even with current tenant credentials. ArtifactAccess checks operation flags before fetch creation and verifies ownership before evidence storage, reads and export. The calculator has no MCP or RCA dispatch method. G6JourneyIntegrationTest verifies default bean absence, signed HTTP containment and zero model calls during typed compilation.

G1 uses `PrincipalDirectory` for issuer and subject mapping, `GrantController` for scoped grant replacement, `DestinationConnectionRegistry` for discovery and binding resolution, `AccessLedger` for bounded accounting and decisions, and `ArtifactAccess` for evidence permissions. The current JWT resolver preserves row claims.

G2 shares `CatalogRules` between publication and compilation. `PredicatePlanner` binds typed user values and verified claims separately. `PostgresPlan` renders scan-local policies and oriented joins. `QueryGenerationService` supplies transient reserved values to inspection and persists the final outcome. Experimental execution refuses claim-bound artifacts until it supports rebinding.

G3 uses CatalogController for review, publication, binding and tenant uploads. CatalogSyncService writes private observations and validates binding replacements. CatalogAuthoringRepository versions proposals as RELATIONSHIP and DESCRIPTION documents alongside DATA_SOURCE and WORKSPACE_POLICY. It freezes approved revisions, compiles outside the lock, then compares the head version and manifest under the workspace lock. QueryGenerationService carries a single Pin through scoped retrieval and compilation. Authorization is rechecked before model use, inspection and artifact persistence.

ProviderPolicy resolves current authorization and accounts for attempts using quota_reservations and tenant_audit_events. ProviderGateway shares deadlines and bounds fallback. SpringTransport constructs task-specific Spring AI clients. KnowledgeController exposes CatalogSuggestions and VectorIndex. HybridRagService fuses authorized rankings. NaturalLanguageQueryService sends a typed logical context and passes its manifest and citations to QueryGenerationService.

R5b makes QueryGenerationService the entry point for QueryController, GovernedMcpTools and QueryExecutionAgent. Its ask method delegates only intent resolution to NaturalLanguageQueryService. Typed generate bypasses retrieval and providers. Both share the pinned compile, inspect and persist path. ProviderGateway invokes the context guard before every intent attempt. PostgresQueryCompiler derives Interpretation and relationship citations from the plan. QueryExecutionAgent retains its tool allowlist and delegates generation without an independent repair loop.

G6JourneyIntegrationTest provisions and drives the Spring Boot HTTP server. G6Evaluation supplies deterministic proposals in replay mode and checks native results and receipts in both replay and live modes. Live runs select SpringTransport explicitly. The required scripts/verify-postgres command checks Surefire XML for missing or skipped suites and validates the replay report.

## 1. Purpose and Scope

- **Product goal:** Build a Java 21 multi-tenant Text-to-SQL translator and governed analytical platform. The system auto-discovers database tables, ingests business logic into RAG, fetches data from multiple sources, analyzes metrics, and runs deterministic `T0`–`T3` Root Cause Analysis (RCA).
- **Architecture principle:** Keep deterministic Java code in control of security, query compilation, and math. Restrict LLMs to intent resolution, catalog drafting, and bounded explanation.
- **Deployment strategy:** Keep one modular Maven application. Complete the R0–R6 PostgreSQL remediation first. BigQuery/Databricks, MongoDB/Cypher native targets and optional Neo4j context projection are P4 tracks after the slice, independently of RCA. MongoDB/Cypher target support does not require splitting the application into services.

---

## 2. Eight-Component Java Breakdown

### 2.1 MCP Client and Server
- **Responsibility:** Connects the agent runtime (MCP Client) to governed catalog, query, and RCA tools (MCP Server).
- **Java design:**
  - Start with typed in-process Java service interfaces (`GovernanceService`) for the core build.
  - Wrap those same services with an HTTP/SSE MCP adapter (official Java MCP SDK or Spring AI MCP) when external clients or split processes need access.
- **Security rule:** Never expose `workspace_id`, `tenant_id`, or `scopeId` in MCP tool schemas. Resolve the current authenticated JWT via `SecurityContextResolver`. Standalone context headers are disabled.
- **Key risk:** Spring AI MCP APIs change quickly across releases. Keep MCP tool wrappers thin over pure Java domain services.

### 2.2 Data Ingestion and Retrieval (RAG)
- **Responsibility:** Syncs warehouse metadata (`INFORMATION_SCHEMA`, `dbt` manifests), extracts uploaded documents, and serves scoped hybrid search.
- **Java design:**
  - First qualify TXT/Markdown ingestion. CSV dictionaries, DOCX and text PDFs remain later extraction adapters using bounded parsers such as Apache POI/PDFBox; skip OCR.
  - Store document chunks, PostgreSQL `tsvector`, and embeddings in `pgvector` via `JdbcClient`.
  - Rank results with Reciprocal Rank Fusion (RRF, `k = 60`) after filtering by `workspace_id`, `tenant_id`, and `catalog_revision`.
- **Governance rule:** Isolate `DRAFT` AI-generated descriptions from runtime search until approved. Uploaded prose can guide intent and citations, but it cannot authorize joins or business formulas.
- **Key risk:** Do not hard-code `VECTOR(1536)` across tables. Parameterize the embedding profile and dimension per index so model upgrades do not break schemas.

### 2.3 Agent Framework (Creation and Orchestration)
- **Responsibility:** Routes turns, enforces tool allowlists, manages conversation memory, streams progress, and stops LLMs from editing verified numbers.
- **Java design:**
  - Use Spring AI `ChatClient` backed by PostgreSQL `agent_configs` (model route, prompt version, allowed tools, `returnDirect` tools).
  - Start with one bounded intent/generation orchestrator instead of five sequential LLM agent hops per turn.
  - Use Java interceptors (`PlanningToolInterceptor`, `QueryExecutionCallInterceptor`, `PlanningCallInterceptor`) to inject `scopeId`, verify `fetch_ref` ownership, attach `EvidenceStore` previews (`<= 50` rows), and extract `ObservationLedger` scalars in code.
- **Key risk:** Verify `returnDirect`, OpenAI/Anthropic structured JSON outputs, and SSE keep-alive heartbeats in a small pre-`P1` spike before locking the orchestration layer.

### 2.4 Text-to-Query Generation (Multi-Language)
- **Responsibility:** Translates natural language questions into validated, parameterized queries across SQL dialects (`PostgreSQL`, `BigQuery`, `Databricks`, later `Snowflake`/`Trino`) and non-SQL targets (`MongoDB`, `Cypher`).
- **Java design:**
  - Build a typed Java **Query Intermediate Representation (`QueryContract` IR)**.
  - Let the LLM select catalog targets, fields, filters, aggregations, and time windows; resolve approved joins and compile target syntax deterministically in Java.
  - Return a `QueryArtifact` containing query text, separated security parameters, citations, and per-check statuses (`PASS`, `FAIL`, `NOT_PERFORMED`) even when execution is disabled.
- **Security rule:** Enforce `FORBIDDEN`, `FILTER_ONLY`, `MASKED`, mandatory predicates, and `:sys_tenant_id` parameters during IR compilation instead of patching raw LLM SQL strings with `JSqlParser`.
- **Key risk:** `MongoDB` (`DOCUMENT`) and `Cypher` (`PROPERTY_GRAPH`) cannot share SQL AST rules. Build SQL IR first, then add separate native builders and operator allowlists for `MongoDB` and `Cypher` in `P4`.

### 2.5 Database Connectors
- **Responsibility:** Runs metadata discovery, non-executing dry-runs (`EXPLAIN`), bounded read-only queries, cancellation, and dialect formatting.
- **Java design:**
  - Define two Java SPIs: `WarehouseConnector` (metadata, `dryRun`, `executeReadOnly`, `cancel`) and `WarehouseDialect` (quoting, safe casts, date buckets, TVF syntax, parameter placeholders).
  - Use `HikariCP` + `JdbcClient` for JDBC targets (`PostgreSQL`, `DuckDB`, `Trino`, `Snowflake`, `Databricks`), and official Java drivers for `BigQuery`, `MongoDB`, and `Neo4j`.
- **Execution rule:** Stream results into 500-row PostgreSQL `evidence_pages` with `EvidenceHeader` metadata, scan limits, row caps, and explicit empty-result completeness checks.
- **Key risk:** JDBC read-only hints are not a security boundary. Require least-privilege warehouse roles, endpoint allowlists, and hard timeouts.

### 2.6 Metrics Analyser
- **Responsibility:** Evaluates `MetricSpec` formulas, checks grain and additivity, computes `T1` decompositions, and runs `T2` localization and time-series checks.
- **Java design:**
  - Build this as a pure Java library using `BigDecimal` with `MathContext.DECIMAL128` (zero LLM math, zero external runtime dependencies).
  - Implement `FormulaAst` (`MEASURE`, `CONST`, `ADD`, `SUB`, `MUL`, `SAFE_DIV`), exact Shapley (`ADDITIVE_EXACT`, `PRODUCT_OF_POWERS_SHAPLEY`, `GENERAL_FORMULA_SHAPLEY` for `k <= 10`), Midpoint Marshall-Edgeworth rate/mix allocation, and `BIC` constant/trend/step change-point math.
- **Correctness rule:** Verify conservation within `1e-6 * max(1, |delta|)` and block summing non-additive metrics across segments. Test negative, zero, and entering/exiting segment boundary cases, not only positive vectors.
- **Key risk:** Use embedded **DuckDB** in Java for fast local analytical integration tests before connecting cloud warehouses.

### 2.7 RCA Generator
- **Responsibility:** Drives the persistent `T0`–`T3` investigation state machine, collects evidence, reconstructs entity config history, and gates causal verdicts.
- **Java design:**
  - Persist state in PostgreSQL `rca_investigations` and `rca_fetch_bindings` (`T0_FETCHING` -> `STOPPED_AT_GATE` or `T2_FETCHING` -> `T2_ASSESSING` -> `T3_FETCHING` -> `T3_ASSESSING` -> `READY_TO_FINALIZE` -> `FINALIZED`) with optimistic locking and idempotent leases.
  - Run RCA asynchronously with progress polling or SSE rather than inside a 60-second request deadline.
  - Implement four `T3` temporal modes (`CDC_VERSION_LOG`, `SCD_TYPE_2`, `PERIODIC_SNAPSHOT`, `APPEND_EVENT_LOG`) using consistent half-open `(t0, t1]` timestamp intervals.
- **Verdict rule:** Run `AssessmentRules` in Java to downgrade unsupported `SUPPORTED` claims or incomplete `T3` `REJECTED` claims to `INCONCLUSIVE`, and return `RcaPacketV2` directly.
- **Key risk:** Missing snapshots or late events break `T3` diffs. Treat missing coverage as `INCONCLUSIVE`, never as unchanged state.

### 2.8 Metrics Relations and Knowledge Graph
- **Responsibility:** Models and queries joins between tables, entity parent/child/peer DAGs, metric `FormulaAst` dependencies, dimension compatibility, and RCA playbook links.
- **Java design:**
  - Compile approved `DataSourceSpec`, `EntitySpec`, `MetricSpec`, and `RcaPlaybookSpec` documents via `SemanticCompiler` into one immutable `CatalogSnapshot` (`compiled_graph` `JSONB` in PostgreSQL).
  - Traverse dependencies in Java (using adjacency maps or `JGraphT`) or PostgreSQL recursive CTEs first.
  - Keep **Neo4j** strictly as an optional read-only projection rebuilt per `catalog_revision` for large multi-hop exploration.
- **Integrity rule:** Users author declarative specs, never manual graph edges. Every graph edge must inherit workspace/tenant ACLs and snapshot revision pinning.
- **Key risk:** Do not sync Neo4j with live incremental mutations early. Rebuild per snapshot atomically, and fall back to PostgreSQL `JSONB` when Neo4j is disabled.

---

## 3. Tech Stack Decisions and Trade-Offs

| Area | Decision | Assessment and Guidance |
|---|---|---|
| Language & Runtime | Java 21, Spring Boot, Maven | Strong typing and thread safety fit governance and `T0`–`T3` math; slower AI prototyping than Python. |
| AI Framework | Spring AI (`ChatClient`, MCP) | Highest technical risk; validate `returnDirect`, streaming keep-alives, and MCP maturity in a 2-day spike first. |
| Persistence | `JdbcClient` + Flyway (no JPA) | Excellent choice; avoids ORM conflicts with PostgreSQL `FORCE ROW LEVEL SECURITY`, `SET LOCAL`, `JSONB`, and `pgvector`. |
| State Store | PostgreSQL 17 for current remediation qualification | Single ACID store for relational state, JSON specs, `tsvector` and vectors; PG18 and PG16+ portability are later qualification targets, not claims established by current tests. |
| Query Compilation | Typed Java Query-IR (primary) + `JSqlParser` (limited) | `JSqlParser` fails on complex BigQuery/Snowflake dialects and cannot parse MongoDB/Cypher. Compile dialect SQL from typed IR; use `SQLGlot` sidecar only if arbitrary multi-dialect SQL parsing is needed later. |
| Auth & Providers | Keycloak (OIDC), OpenAI + Anthropic | Clean local auth parity; keep a narrow structured-output provider interface and test schema compliance on both models. |
| Local Analytics | Embedded DuckDB (from `P5`) | Best fit for hermetic local analytical execution and `T0`–`T3` math verification. |
| Graph Database | PostgreSQL `JSONB` first; Neo4j optional | Avoid operating Neo4j until large multi-hop exploration or Cypher query targets justify it. |

---

## 4. Design Resolutions from Review

These rules resolve gaps identified during specification review and apply across all phases:

1. **Workspace catalog (`W`) vs. Customer-specific schemas (`CAT-07`):**
   - Workspace `CatalogSnapshot` defines the canonical logical model and shared `DataSourceSpec` contracts.
   - `customer_connection_bindings` (`WT`) stores verified physical schema/table overrides, subset availability, and schema fingerprints mapped to those workspace source IDs.
   - If a customer database uses an incompatible custom schema that cannot map onto the workspace logical sources, use a separately authorized workspace for that logical model in the first slice. General customer-scoped (`WT`) logical overlays remain future work; physical observations/mappings stay WT-private now and are never silently promoted into `W` scope.
2. **No `"W or WT"` nullable tenant columns:**
   - Split dual-scope tables (`document_grants`, `background_jobs`, `audit_events`) into explicit workspace tables (`workspace_*`, `W` RLS) and customer tables (`tenant_*`, `WT` RLS). Every `WT` table enforces `tenant_id TEXT NOT NULL`.
3. **Compilation without `MetricSpec` (`P3`) vs. Grain safety:**
   - Basic `COUNT`, `SUM`, `MIN`, `MAX`, and `AVG` queries compile over `DataSourceSpec` + accepted joins.
   - When join cardinality is unknown (`relationship_proposals` lacks verified `ONE` vs. `MANY`), the compiler blocks unsafe multi-table fan-out aggregations and returns a structured clarification or authoring limitation rather than guessing totals.
4. **Empty-result completeness check:**
   - Do not rely solely on `COUNT(*) OVER ()` (`__total_row_count`), because empty results return zero rows. Require trusted exhausted-cursor completion or an authorized witness check to mark empty evidence complete.
5. **Non-blocking snapshot publication:**
   - Compute embeddings and run warehouse `EXPLAIN` probes in staging *before* opening the short ACID PostgreSQL transaction that writes `catalog_snapshots` and swaps `workspace_catalog_head`.

---

## 5. Side-Project Build Order and Pre-P1 Spikes

### Qualification checks retained from the pre-P1 plan
- **Spring AI:** Qualify structured intent on the pinned BOM and both configured providers for G5. Existing stub tests do not establish provider behavior. Direct-return, tool interceptor and SSE heartbeat/protocol qualification belongs to E4 before analytical integration enablement, not the generator release.
- **Pooled RLS (G1/G6):** Verify `HikariCP` + `JdbcClient` + `SET LOCAL app.workspace_id` / `app.tenant_id` under `FORCE ROW LEVEL SECURITY`, confirming connection reuse fails closed when context is absent.

### Remediation-first build roadmap

1. **Current milestone — PostgreSQL vertical slice (R0–R6 / P1–P3):** Resolve authorized destinations, correct the compiler, repair catalog lifecycle, complete discovery/descriptions/context, unify provider routing and pass end-to-end gates. Existing execution/agent classes do not count as completed release gates.
2. **Core expansion — P4:** BigQuery/Databricks, MongoDB/Cypher native contracts and optional graph-context projection, with per-target qualification. This milestone is independent of RCA.
3. **Governed QA — P5:** Enable execution, evidence/export and analytical MCP only after contract ownership, authorization, egress and evidence lifecycle gates pass. Preserve DuckDB as a fixture utility in the meantime.
4. **RCA/readiness — P6/P7:** Build on the qualified P5 metrics/entities/records and temporal capabilities to deliver the complete investigation pipeline and operational gates. Production hosting remains deferred.

---

## 6. Concrete End-to-End Query Generation Example (`P3` Reference)

This trace shows how an ad-hoc question compiles through `DataSourceSpec` -> `QueryContract` IR -> `QueryArtifact` without executing warehouse SQL:

### Input `DataSourceSpec` (Approved YAML Excerpt)
```yaml
id: src_orders
fqn: public.orders
object_kind: TABLE
rls_policy:
  mode: DIRECT_COLUMN
  tenant_column: tenant_id
mandatory_predicate: "is_deleted = FALSE"
fields:
  - { name: order_id, logical_type: STRING, access_policy: PUBLIC }
  - { name: tenant_id, logical_type: STRING, access_policy: FILTER_ONLY }
  - { name: customer_email, logical_type: STRING, access_policy: MASKED }
  - { name: order_total, logical_type: DECIMAL, access_policy: PUBLIC }
  - { name: status, logical_type: STRING, access_policy: PUBLIC }
  - { name: is_deleted, logical_type: BOOLEAN, access_policy: FILTER_ONLY }
  - { name: created_at, logical_type: TIMESTAMP, access_policy: PUBLIC }
```

### Server-Resolved `QueryContract` IR (JSON)
```json
{
  "contract_id": "qc_0195f2c4",
  "catalog_revision": "sha256:9f82c1...",
  "language_family": "SQL",
  "dialect": "POSTGRES",
  "scope": { "workspace_id": "ws_commerce", "tenant_id": "ten_104" },
  "sources": ["src_orders"],
  "select": [
    { "alias": "status", "expr": { "col": "status" } },
    { "alias": "order_count", "expr": { "agg": "COUNT", "arg": "*" } },
    { "alias": "total_sales", "expr": { "agg": "SUM", "arg": "order_total" } }
  ],
  "filters": [
    { "col": "created_at", "op": ">=", "param": "p_start_ts" }
  ],
  "group_by": ["status"],
  "order_by": [{ "alias": "total_sales", "dir": "DESC" }],
  "limit": 100,
  "mandatory_filters_applied": ["tenant_id = :sys_tenant_id", "is_deleted = FALSE"]
}
```

### Returned `QueryArtifact` (Query-Only Output)
```json
{
  "artifact_id": "qa_0195f2c5",
  "contract_id": "qc_0195f2c4",
  "dialect": "POSTGRES",
  "query_text": "SELECT status, COUNT(*) AS order_count, SUM(order_total) AS total_sales FROM public.orders WHERE tenant_id = :sys_tenant_id AND is_deleted = FALSE AND created_at >= :p_start_ts GROUP BY status ORDER BY total_sales DESC LIMIT 100",
  "user_parameters": {
    "p_start_ts": { "type": "TIMESTAMP", "value": "2026-11-01T00:00:00Z" }
  },
  "reserved_security_parameters": ["sys_tenant_id"],
  "citations": [{ "doc_kind": "DATA_SOURCE", "doc_id": "src_orders" }],
  "checks": {
    "CONTRACT_OWNERSHIP": "PASS",
    "COLUMN_POLICY": "PASS",
    "RLS_INJECTION": "PASS",
    "ENGINE_INSPECTION": "NOT_PERFORMED"
  }
}
```

## 7. PostgreSQL remediation component responsibilities

These are proposed Java responsibilities, not a requirement for one class per row. Keep records immutable, constructor injection, Spring JDBC and scoped transactions; avoid parallel frameworks or generic infrastructure.

| Responsibility | Existing implementation to change | Required behavior | Work package |
| --- | --- | --- | --- |
| AuthorizationService | SecurityContextResolver, gateway controllers, query/RAG entry points | Current membership, operation/object/document grants, row claims, PII permission and uniform capability gates | R1 |
| DestinationConnectionResolver / WarehouseConnectionRegistry | ConnectionProfileRepository, PostgresReadOnlyConnector | Separate destination pools; tenant secret refs; rotation, timeouts and no shared fallback | R1 |
| RelationalPlan / expression validation | PostgresQueryCompiler, QueryContractModels | Oriented joins, measure grain, scan-local policies, typed parameters/grouping and deterministic SQL | R2 |
| PostgreSQL inspection | QueryGenerationService, PostgresReadOnlyConnector | Granted EXPLAIN with real typed parameters on resolved destination | R2 |
| Catalog publication and validity | CatalogAuthoringRepository, SemanticCompilerService | Approved head, frozen manifest, revision compare, live validity checks | R3 |
| Discovery and proposals | CatalogSyncService, CatalogSpecModels | Exact object/index resolution, composite FKs, reviewed inference, description channels | R3/R4 |
| Context assembly and indexing | DocumentIngestionService, HybridRagService | Versioned TXT/Markdown originals, grants, embeddings, typed dependency hydration and citations | R4 |
| LlmRouteResolver / bounded generation | ChatModelRouter, NaturalLanguageQueryService, agent adapters | R5a provider foundation before drafting/embeddings; R5b grounded generation integration, explicit fallback and bounded calls | R5a/R5b |
| Deterministic artifact renderer | QueryController and enabled adapters | Consistent status/interpretation/parameters/citations; no model-owned security decisions | R5 |
| Required integration/evaluation suite | Existing unit/integration tests and new fixtures | Native PostgreSQL results, adversarial scope tests, two destinations and held-out questions | R6 |

### Test and delivery rules

- R0 records regressions without requiring their fixes to close G0. R1 and R2 may proceed independently; R3 uses fixture/compiler contracts. Deliver R5a provider infrastructure before R4 drafting/embeddings, then R5b integration; G6 closes the complete journey.
- Unit tests retain fast local feedback. Required integration verification must fail when its PostgreSQL environment is unavailable; skipped Testcontainers suites cannot satisfy G6.
- Test actual query results and access decisions, not just rendered SQL substrings, mocked controller returns or class existence.
- Qualify both configured LLM providers separately from deterministic tests; record models/routes, prompt versions, latency and usage without sensitive payloads.
- Keep existing V1–V4 intact; add sequential Flyway migrations and reviewed backfills. Do not reset user data as a migration strategy.
- Use the prioritized checklist and G0–G6 definitions in the patch as the work tracker. Every item starts open; the documentation update does not mark remediation implemented.

### Review revision 1 implementation constraints

- ResolvedConnectionContext is metadata-only for GENERATE; lazily obtain destination credentials/handles for DISCOVER/INSPECT. New-object discovery does not require a pre-existing binding.
- Add DISCOVER grants and issuer/subject-to-principal resolution. Existing grant tables and scoped services suffice; no policy framework is required.
- Add minimal catalog/policy/proposal review APIs and tenant upload/binding administration in R3.8. Existing sync/publish endpoints alone cannot complete onboarding.
- Source policy records need typed claim bindings, ordered composite lookup/join keys and explicit new-field access review. Restrict JOIN_LOOKUP to one qualified hop initially. Preserve quoted identifier components/case.
- Keep W snapshot hashes independent of private physical bindings; record WT binding versions in query manifests. Defer a general WT logical-catalog overlay engine; use separate authorized workspaces for incompatible logical models.
- Qualify row-preserving views only; discover other view metadata without claiming query support. Keep exact pgvector retrieval sufficient for the initial corpus.
- Update response schema/persistence together: known invalid inspection cannot retain READY; sanitize diagnostics and enforce artifact ownership on any exposed history reads.
- Gate the entire unfinished agent/SSE/conversation/MCP surface, not just execution calls. Implement its egress/transport repairs only before re-enablement.
- Separate deterministic CI from opt-in real-provider release qualification. Two intent calls total cover retry/repair/fallback; drafting/indexing has a separately bounded budget.
