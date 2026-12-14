# Governed Analytical Query and RCA Platform Product Requirements

Version: 2.1.1

Date: 7 December 2026

Status: PostgreSQL remediation in progress

Owner: Navneet Prabhakar

Companion: [Architecture](ARCHITECTURE.md) | [Java Component Blueprint](JAVA_COMPONENT_BLUEPRINT.md)  
Primary reference: [Generalized system specification](/Users/navneetprabhakar/Downloads/GENERIC_SYSTEM_SPECIFICATION.md)

Remediation patch: [PostgreSQL vertical slice v2.1.1](POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md). This patch defines the current delivery order, detailed actions and acceptance gates. Broader P4–P7 requirements remain planned; names of existing classes or tables do not establish completion.

G0 limits the supported release to [PostgreSQL generation and optional inspection](../README.md#postgresql-generation-scope). A fresh workspace starts without connection grants. Only explicitly granted principals can use reviewed and bound sources. Analytical turns, conversation and evidence routes, RCA and MCP remain outside the supported release. A successful artifact conveys no execution rights.

The PostgreSQL G1 milestone covers authorized discovery, offline generation and optional inspection with fixture bindings. The [G1 evidence](POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md#g1-implementation-evidence-13-december-2026) records the tested scope.

G2 covers PostgreSQL generation with reviewed tenant and claim rules, composite joins, bounded filters and optional plan inspection. Only READY responses contain SQL. Missing grants deny access. Requested inspection that times out or is disabled returns INSPECTION_UNAVAILABLE. An invalid plan returns VALIDATION_FAILED. Generation grants no permission to execute.

G3 lets stewards discover authorized PostgreSQL tables, draft logical sources with explicit field and row policies, review exact revisions of sources, descriptions and relationships, and publish a consistent catalog. Workspace admins bind the published revision separately for each tenant. New warehouse columns remain unavailable until reviewed. The [local walkthrough](../README.md#publish-and-bind-the-local-sample) starts after identity and connection provisioning.

G4 adds exact table, view and index lookup, reviewed relationship suggestions and draft column explanations. The workspace catalog remains the authority for fields, access and joins. Versioned business definitions provide context and citations. Search reports HYBRID or LEXICAL_ONLY. Unsupported meaning and detected conflicts require clarification. AI features are opt-in and require active tenant credentials.

G5 requires the same authorization, compilation, optional inspection and final artifact for equivalent typed and natural-language requests. READY includes a server-generated plan interpretation and citations. It makes no claim about result values. A malformed answer cannot trigger a semantic rewrite. Both live chat providers require separate release evidence before enablement.

G6 separates deterministic application verification from live language quality. The orders and support corpus contains 40 supported and 20 adverse cases, including 16 reserved for held-out scoring. Compare the same SQL on two data distributions, require the expected refusal status on adverse cases, and report false refusals independently. Steward review and live provider evidence remain release requirements.

## 1 Product purpose and release boundary

Build the originally requested multi-language query generator with default document-backed RAG, optional graph-backed context, auto-discovery and generated field descriptions. Apply the reference system's governance principles to this core. Metric/entity/record QA and T0–T3 RCA remain planned, separately enabled extensions; they are not prerequisites for generating a query. Models resolve intent against grounded knowledge; server code owns binding, authorization, supported transformations and validation. Numerical answers and RCA require the execution/evidence extension.

The supplied generalized specification is the functional reference for governance and analytical extensions; it does not erase the original generator scope. Its descriptions of an existing system are not treated as verification of this project's implementation. Version 2.1 retains two-axis scope but corrects the v2.0 release sequence; the repository now contains a partial implementation whose migrations and existing state must be considered during remediation.

The original product requirements remain: default RAG, an optional graph database extension, automatic schema and relationship discovery, LLM-generated descriptions, feature-controlled connectors, multiple LLM providers, and SQL/MongoDB/Cypher target support delivered in the core adapter track. The first slice generates PostgreSQL queries, followed by BigQuery/Databricks and MongoDB/Cypher as core adapter deliverables independently of RCA. MongoDB and Cypher require their own contract validators; SQL AST controls cannot be claimed to secure them.

## 2 Retained technology and operating defaults

| Area | Accepted baseline |
| --- | --- |
| Application | Java 21; current repository baseline Spring Boot 4.2.0 and Spring AI 2.1.0; Spring Web MVC. Retain pins during remediation and qualify compatibility. |
| Build and persistence | Maven, Spring JDBC/JdbcClient, Flyway; explicit SQL, no default JPA |
| State | PostgreSQL 17 is the current local/remediation qualification baseline with pgvector, full-text search, JSONB and forced RLS. PG18 upgrade and PG16+ portability remain separate qualification targets. |
| Development | Docker Compose PostgreSQL and Keycloak, local application, filesystem uploads and environment-resolved secret references |
| Authentication | OIDC locally with Keycloak; service authentication for the governance boundary |
| LLMs | OpenAI and Anthropic adapters; one configured primary, explicitly permitted fallback, pinned models after evaluation |
| Credentials | Customer-owned credentials by default; workspace-shared credentials only under explicit workspace policy and qualified isolation |
| Embeddings | One approved model/profile initially; dimension selected by evaluation, not fixed to the reference example's 1536 |
| Parsing | Server-side typed Query-IR compilation for core generation; JSqlParser candidate only for bounded SQL fragment/query validation where dialect support is qualified |
| Uploads | First PostgreSQL slice: TXT and Markdown, 20 MB/file with bounded extraction/chunking. CSV dictionaries, DOCX and text PDF remain planned follow-ups; 200-page ceiling where applicable, no OCR. |
| Interface | API-first REST with polling initially; SSE and authenticated MCP are analytical/client integration extensions |
| Deployment | One build with in-process typed governance calls initially; split governance/MCP profile when that extension ships; Redis deferred |
| Production | Cloud, region, hosting, object store, secret manager, production IdP and topology explicitly deferred |

Current dependency pins are retained; model choices, extraction ceilings and declared dialect capabilities still require qualification. No infrastructure selection is implied by the local defaults.

### Capability boundaries

| Capability | Delivery contract |
| --- | --- |
| Core generator | Object discovery, relationship proposals, descriptions, context uploads, RAG, query contracts, native query text/parameters, validation and ambiguity handling |
| Core connector breadth | PostgreSQL first, then BigQuery/Databricks and MongoDB/Cypher; not blocked by temporal QA or RCA |
| Graph context option | Compiled approved relationships/rules in a graph database; may ship after the first generator slice, independently of RCA |
| Execution and factual QA | Feature-controlled execution, EvidenceStore, packets, history/exports and metrics/entities/record workflows |
| Analytical RCA | Six workflow family coverage, temporal evaluators, Shapley/localization, playbooks and verdict gates; explicit later acceptance |

No claim of full reference parity is made until all analytical extension gates pass. Reference tool counts, five agent roles, DuckDB and SSE do not define the minimum generator deployment.

## 3 Governing product invariants

1. **No invented semantics:** physical bindings, business joins, mandatory predicates and named business formulas come from approved catalog knowledge; explicit user operations are compiled from a supported operator set. Missing definitions produce clarification, unsupported, or an onboarding proposal—not guessed SQL.
2. **Two isolation axes:** `workspace_id` selects a domain/catalog; `tenant_id` selects customer data within it. Both come from verified server context, never model tool arguments.
3. **Server-enforced queries:** every executed query passes contract ownership, structure, authorization, row-scope, column-policy, cost, and result checks. A leading SELECT check is insufficient.
4. **Document-first authoring:** synchronized schemas and reviewed JSON/YAML specs compile into immutable `CatalogSnapshot` versions. Users do not wire low-level graph edges manually.
5. **Reference-only results:** complete fetched rows live temporarily in an owned EvidenceStore. Models receive scoped references and a stable preview of at most 50 rows per evidence item, subject to a total turn budget, never unrestricted evidence pagination.
6. **Direct packet boundaries:** finalized child and RCA packets bypass model restatement. Rendering cannot introduce new numbers or change verdicts.
7. **Deterministic claims:** formula evaluation and decompositions are server-owned. Unsupported model assessments are downgraded; missing or truncated opening/history evidence cannot justify rejecting a configuration-change hypothesis.
8. **Domain-independent core:** business names and metric/entity definitions live in catalog content. Vendor syntax is isolated to dialect adapters; synthetic domain names are permitted in fixtures.

These are enforceable design requirements, not claims of absolute correctness. Statistical association and arithmetic attribution are not causal proof.

## 4 Users, tenancy and modes

| Role | Responsibilities |
| --- | --- |
| Workspace administrator | Manage catalog, policies, approved connectors/models, membership and credential-sharing policy |
| Customer administrator | Manage membership, credentials and quotas within the authorized workspace/customer scope |
| Steward | Review descriptions, relationships, metric/entity/record/playbook specs; compile and publish snapshots |
| Analyst | Resolve catalog concepts, generate queries, obtain permitted answers and RCA, inspect evidence and export |
| Platform operator | Operate services and global flags; no implicit access to customer content |

Application state initially uses shared PostgreSQL with forced RLS. Destination credentials default to customer-owned (the reference's DEDICATED_CREDENTIALS behavior); SHARED_LOGICAL warehouse credentials are a separately enabled, certified capability. Dedicated silos remain deferred. This distinguishes application storage topology from warehouse credential strategy. Workspace membership does not grant access to all customer data. Cross-customer analysis is disabled by default and requires both an explicit principal grant and workspace policy, with aggregate-only outputs initially.

Knowledge modes remain independent of workflow:

- **Default RAG:** approved catalog search plus authorized document retrieval; compiled dependency graph stored in PostgreSQL JSONB.
- **Graph extension:** optional database projection of the same snapshot for dependency/impact traversal. It does not change definitions or bypass compilation.

Uploaded prose can directly guide intent resolution, aliases and explanation with citations, and can draft structured relationship/rule assertions. It cannot by itself authorize an executable business formula or join. A steward can accept individual extracted assertions in one batch without authoring a complete MetricSpec or RCA playbook. Draft definitions, inferred joins, and unapproved descriptions cannot become execution authority. This replaces the earlier grounded-draft path that allowed executable interpretation directly from prose. Query-only output is the core product: a validated QueryContract binds discovered approved sources, accepted joins, user-requested supported operators and system policies. Basic projection/filter/count/group requests do not require named MetricSpec or RecordProfileSpec objects. FetchContract extends this contract only when execution is requested. Unsupported business meaning still triggers clarification; no evidence or computed-answer claim is attached to query-only output.

## 5 User journeys

### Discover and onboard

Select workspace/connection and enter an object name. Resolve ambiguity, inspect metadata and optional dbt artifacts, propose relationships, and generate editable descriptions without raw customer strings. Preserve human policies across syncs. Activate reviewed DataSource bindings and accepted relationship/rule assertions for query generation. Entity, Metric, RecordProfile and RCA playbook specs are required only for workflows that use them. Inspect relevant compiler failures and activate a snapshot; no RCA setup is required for onboarding a table.

A relational index name resolves to its owning table where possible. Search-engine indexes need a dedicated later connector. MongoDB collection shapes and graph labels are core adapter-track capabilities, not simulated relational schemas.

### Generate a query

Select connection and knowledge mode, enter a question, inspect any ambiguity, and receive target syntax, typed parameters, interpretation, cited definitions and validation status. The server builds a QueryContract without invoking an executor, evidence store, RCA agent or model result renderer. A count request returns a COUNT query, not an invented count value. Engine inspection is optional and separately granted; absent inspection is labeled NOT_PERFORMED, not a false validation pass.

### Ask a factual question with the execution extension

The host binds security context; the orchestrator routes once to planning. Planning resolves time, entity identity, metric/lookup/profile, and scope. Governance creates a FetchContract. Query execution generates or reuses only contract-permitted SQL; the server validates, rewrites, and optionally executes it. The host validates a PlanningPacket, adds verified observations, and renders facts. Query-only users receive the authorized query artifact without evidence claims.

### Investigate metric movement

Resolve approved metric, customer/entity scope, baseline and incident periods. Start a snapshot-pinned investigation. Server code verifies comparable complete totals, computes decomposition, plans segment/time analysis, and requests opening-state plus configuration history. Models assess only permitted checks against owned evidence. The server validates assessments and finalizes an RCA packet with limitations. Missing data gives an inconclusive result, not a fabricated cause.

### Review and export

Inspect definition versions, contracts, quality flags, query artifacts, and evidence references. Download paginated CSV through the host with current authorization. Exports exceeding 10,000 rows are explicitly capped, not represented as complete datasets. Follow-up questions can reuse server-extracted observations only while their scope, evidence, snapshot, and time remain valid.

## 6 Functional requirements

Version 2.0 requirement IDs are preserved. SEC/CAT/KNW and generation portions of QRY are core; EVD/AGT and factual-QA portions of QRY apply with P5; RCA applies with P6. OPS applies to each feature when introduced. Gate only the implemented capability while retaining all reference extension requirements.

| ID | Requirement and acceptance |
| --- | --- |
| SEC-01 | Bind workspace, customer, principal, roles, row claims, PII tier, request and scope IDs from verified context. Model-supplied identity fields are rejected. |
| SEC-02 | Apply workspace RLS to shared catalog and workspace/customer RLS to runtime state; all same-scope references use composite FKs. Cross-workspace/customer token replay returns NOT_FOUND. |
| SEC-03 | Propagate signed context or authenticated service context across MCP, including freshness and replay controls. Authorization is rechecked on tool entry and evidence delivery. |
| SEC-04 | ENTITY and TENANT_WIDE queries remain within caller customer scope. CROSS_TENANT requires dual authorization and cannot become an unrestricted customer session. |
| SEC-05 | Enforce PUBLIC, FILTER_ONLY, MASKED and FORBIDDEN across all expression/output contexts. A verified UNMASKED PII tier plus resource permission permits the unmasked path; otherwise mask. Existing masked evidence cannot be unmasked. |
| SEC-06 | Connector/provider availability intersects implementation, platform, workspace, customer and principal policy. Fallback cannot bypass these controls. |
| SEC-07 | Bound endpoint access, driver options, TLS, result sizes, concurrency, scanned usage and LLM usage. Native warehouse limits supplement AST controls. |
| CAT-01 | Sync exact schema and optional dbt metadata; preserve policy overlays; distinguish declared relationships from inferred candidates and unenforced constraints. |
| CAT-02 | Profiling is optional, scoped and budgeted. Sample-based cardinality stays provisional; no raw customer strings enter the semantic drafter. |
| CAT-03 | Generate descriptions with source references and unknowns. Preserve native comments and human edits in separate channels. |
| CAT-04 | Draft Entity, Metric, RecordProfile and RcaPlaybook specs are isolated from runtime. Human review or authorized CI approval is required. |
| CAT-05 | Support six catalog kinds in the complete design; compile only the kinds needed by enabled workflows. Query-only publication requires structural/policy checks; engine verification is separate. Unqualified bindings cannot execute. |
| CAT-06 | Changed/dropped columns invalidate affected capabilities. In-flight turns keep a revision but must still obey revocation and current validity checks. |
| CAT-07 | Customer-owned databases may have different schemas. Verify customer-specific physical bindings and restrict their metadata; workspace catalog sharing cannot assume identical tables or leak private schema. |
| KNW-01 | Version original uploads, source anchors, access scopes and chunks; enforce file/extraction budgets. No OCR in the initial scope. |
| KNW-02 | Search exact IDs/aliases, lexical and vector candidates within authorized workspace/revision using RRF with initial k=60. Missing required dependencies fail closed. |
| KNW-03 | Shared workspace and customer-private knowledge are separate scopes; derived artifacts inherit restrictions unless explicitly sanitized and republished. |
| KNW-04 | Optional graph projection is compiled from the same snapshot; edits flow through document authoring. Projection lag has compatible fallback or explicit unavailability. |
| QRY-01 | Core supports query generation and catalog discovery. The analytical extension adds the reference's six fixed workflows: metric observation, metric contribution, entity lookup, record lookup, catalog discovery and metric RCA. No user-authored workflow graph is required. |
| QRY-02 | Build an owned QueryContract for generation, extended to versioned owned FetchContracts for execution, with sources, expressions, scope, time, expected columns, budgets and completeness requirements. SQL cannot widen the contract. |
| QRY-03 | Server-authored SQL is required for wide scopes and preferred for deterministic plans. An execution agent may fill only supported contract-bound SQL; at most one SQL repair. |
| QRY-04 | Distinguish query-only generation, engine inspection and actual execution permissions. Inspection cannot silently execute a query to obtain rows. |
| QRY-05 | Support additive/base and derived metrics with typed FormulaAst, compute-after-aggregation behavior, anti-substitution rules, surface/grain selection and compatible source coverage. |
| QRY-06 | Resolve entity IDs/names, parent/child/peer DAGs, attributes/bundles, AS_OF and WINDOW requests, and opening state for four temporal representations. |
| QRY-07 | Record profiles declare projections, keys, filters, ordering and row/window caps. Reject SELECT * and unauthorized fields. |
| QRY-08 | MongoDB/Cypher contracts use native schema and operator variants, not SQL-shaped placeholders; query generation includes applicable mandatory scope and field policies even when execution is disabled. |
| EVD-01 | Store execution evidence by reference, with at most 50 model-visible preview rows and 500-row storage pages. Quotas include bytes, not just row counts. |
| EVD-02 | Capture quality, fetched row count, completeness status, truncation and source total when known. Never infer full completeness from a limited preview. |
| EVD-03 | Server-extract ObservationLedger values; scope and expire them with supporting evidence. Models cannot insert copied scalar values as trusted observations. |
| EVD-04 | Host exports authorized RFC-4180 CSV up to 10,000 rows; neutralize spreadsheet-formula injection and disclose caps. |
| AGT-01 | In the analytical extension, orchestrator, planning, query-execution, RCA and result-generation roles have explicit tool allowlists. Roles need not be five processes or five model calls on every turn. |
| AGT-02 | Child packets and finalized RCA packets use direct-return semantics. One tool-disabled packaging repair is permitted; immutable numbers/verdicts are reattached by the host. |
| AGT-03 | Stream supported interactive model calls; use host heartbeats, deadlines and cancellation. Provider streaming alone is not a keep-alive guarantee. |
| RCA-01 | T0 gates complete baseline/incident evidence and zero movement before deeper analysis; absence of movement is not rejection of every possible business issue. |
| RCA-02 | T1 computes additive and exact coalition Shapley decompositions in DECIMAL128 for at most 10 factors, with conservation and undefined-coalition checks. |
| RCA-03 | T2 performs additive and ratio localization, complete-tail grouping, daily-series break checks and period comparability. Do not derive localization from truncated evidence. |
| RCA-04 | T3 reconstructs opening-plus-window history for CDC_VERSION_LOG, SCD_TYPE_2, PERIODIC_SNAPSHOT and APPEND_EVENT_LOG, including complete set diffs. |
| RCA-05 | Validate MODEL, DAILY_SERIES, PERIOD_COMPARABILITY and CONSTRAINT_BINDING checks; downgrade unsupported verdicts to INCONCLUSIVE. |
| RCA-06 | Finalized packets distinguish arithmetic contribution, localization, association and supported check findings; do not assert causal proof merely because evidence is present. |
| OPS-01 | All durable runtime state is shared PostgreSQL state. Sequential tool calls can move across two governance replicas without sticky sessions. |
| OPS-02 | Lease jobs, idempotency, quota reservations and state transitions survive retries/crashes; execution retry cannot silently double-count usage or attach evidence twice. |
| OPS-03 | Version provider routes, agent prompts, allowlists and output schemas. Audit all execution and evidence access without persisting secrets or unrestricted raw prompts. |

## 7 Evidence, retention and deadlines

Query-only generation requires no warehouse execution or result retention. The factual-QA extension requires qualified execution and evidence; it is disabled for new customers until explicitly enabled. Execution is not a prerequisite for the first generator release.

The earlier “no full result retention” default now means no indefinite retention. Complete bounded fetched results are stored temporarily for packet validation, paging and RCA. Proposed operational starting TTLs are 24 hours for factual evidence/contracts and seven days for active RCA evidence/investigations, configurable downward by policy. They are new design defaults requiring capacity/security qualification before activation. History remains 30 days, originals until deletion, backups seven days; no full rows are copied into conversation messages. Expired evidence cannot support a new factual claim; return expired/unavailable or refetch explicitly.

Generation has a 60-second shared deadline and at most two intent-model calls total, including any retry, repair or approved fallback. With the factual-QA extension, permit one SQL repair and at most two provider attempts per stage under the shared factual-turn budget; one tool-disabled packaging repair shares that budget. RCA runs asynchronously with progress and a separately configured wall-clock/query/scan/token budget. Drafting/indexing has separately bounded work budgets.

## 8 Acceptance and evaluation

Core generator gates cover isolation, catalog visibility, reference binding, supported operator semantics, no unauthorized disclosure and per-target query validation. All eight reference suites remain mandatory for the analytical features they cover; they do not block unrelated generator adapters. Add PostgreSQL plus DuckDB hermetic execution fixtures with the QA extension and native tests for every enabled target.

| Suite | Required outcome |
| --- | --- |
| Cross-customer AST escape | OR predicates, UNION, CTE shadowing, aliases and joins cannot escape contract row scope |
| Workspace and IDOR | Replayed contract, evidence, investigation, conversation and search references fail closed |
| Onboarding and compiler | Drafts invisible, missing policies/invalid formulas rejected, revision switch preserves pinned investigations |
| Column policy | Nested references, filters, projections, grouping and exports obey policy; masked values are not treated as anonymized |
| Mathematical reconciliation | All three decomposition modes and localizers pass boundary, zero-denominator, entry/exit and conservation cases |
| Temporal equivalence | Four source representations produce equivalent logical histories; incomplete coverage never produces a definitive negative |
| Verdict downgrade | Invalid evidence ownership, missing capability gaps and truncated history cause deterministic downgrade |
| Multi-replica state | Tool calls and investigation advancement work across two independent governance processes without duplicated transitions |

Retain at least 60 question-level cases, including at least 20 clarify/refuse/access/stale-context cases and a held-out subset. All deterministic security and conservation gates must pass. Target at least 90% semantically correct steward-reviewed query artifacts for supported generator cases, and correct evidence-backed answers for enabled QA cases and 90% correct clarify/refuse behavior; report false refusals, connector coverage, latency and cost. These are acceptance targets, not existing results. Add synthetic non-commerce catalog fixtures to prove the runtime does not hard-code the first evaluation domain.

## 9 Reviewed implementation phases

The immediate release is the R0–R6 remediation sequence in the patch, completing the P1–P3 PostgreSQL journey. Existing P5/P6 components do not advance this release gate.

| Phase | Deliverable | Exit gate |
| --- | --- | --- |
| P1 Foundation | Two-axis RLS, local OIDC, flags, provider routes, typed in-process governance, PostgreSQL adapter and jobs | Scope/credential isolation, provider restrictions and bounded requests |
| P2 Discovery and context | Object-name discovery, inferred relationships, descriptions, uploads, source/policy compilation and RAG | Human edits preserved; approved assertions usable without metric/RCA setup; drafts cannot authorize execution |
| P3 Generator release | PostgreSQL QueryContracts, native query/parameters, validation/clarification API, optional non-executing inspection | First usable generator; question-level gate and artifact ownership tests pass with execution disabled |
| P4 Core expansion | BigQuery/Databricks and MongoDB/Cypher native contracts; optional graph-context track | Each enabled target passes its own binding/operator/policy tests; graph and RAG use identical semantics |
| P5 Governed QA extension | Qualified execution, FetchContracts/EvidenceStore, metrics/entities/records, MCP/direct packets, observations and export | Reference escape/column/IDOR/compiler suites; temporal and replica tests when those features activate |
| P6 RCA extension | T0/T1 then T2/T3, playbooks, reconciliation, completeness and verdict gating | All eight reference suites for declared full SQL QA/RCA parity |
| P7 Readiness and further adapters | Capacity, restore/deletion drills, production qualification; optional Snowflake/Trino/search adapters | Connector-specific and operational gates; no production hosting selection implied |

P4 target adapters and graph context can proceed independently after P3. P5 may begin after P3; P6 depends on its evidence and temporal capabilities. Required MongoDB/Cypher generation is not gated on SQL RCA. Snowflake/Trino breadth comes after the originally named targets unless explicitly reprioritized. No initial claim of non-SQL RCA parity. Security and resource limits start with their owning features, not only P7. Production hosting remains deferred.

## 10 Remaining qualification and scope limits

- Qualify Java parser rewriting for initial PostgreSQL SQL, later DuckDB QA fixtures and each later dialect. No unsupported syntax may bypass enforcement.
- Freeze FetchContract, packet and MCP schemas; qualify selected Spring AI support for streaming/direct-return behavior through application tests.
- Finalize evidence TTL/byte budgets, RCA deadlines, quota accounting, local extraction limits and model/profile choices before their phases activate.
- Define source-specific time coverage, watermark, tie-breaking, empty-result and zero-denominator semantics in catalog specs.
- Select graph engine edition/isolation only when projection use cases justify it; Neo4j remains the first candidate.
- Production hosting, IdP hosting, cloud/region, secrets, object storage, RPO/RTO and production retention remain deferred.
- No write queries, arbitrary scripts, cross-connection federation, workflow-builder product, model training, OCR, unrestricted ad hoc execution or causal-proof promise.

## 11 Reference reconciliation

The reference supplies governance and an analytical extension specification. Version 2.1 corrects v2.0's unnecessary coupling: core generation does not require full analytical onboarding, five agents, MCP transport, execution or RCA. Two-axis isolation, document-first compilation and safe evidence handling remain. RCA is retained as planned scope, not silently removed or forced ahead of the original connectors. See Architecture Section 18 for an explicit adoption/qualification map, including adjustments to ambiguous or unsafe source details. The supplied file remains unchanged.

## 12 Review findings resolved in version 2.1

| Finding | Correction |
| --- | --- |
| Full QA/RCA displaced the requested generator | Generator-first release and independently gated analytical extensions |
| MongoDB/Cypher and graph option buried behind RCA | Core expansion track immediately after first generator slice |
| Upload workflow required complete business modeling | Direct cited intent context plus small accepted assertions; named specs only for relevant workflows |
| Five agents, MCP, SSE and all six specs became startup prerequisites | Typed in-process services and workflow-specific implementation; protocol/agents added with their features |
| Shared logical default contradicted customer credentials | Separate app storage isolation from warehouse credential mode |
| Query-only was described without a concrete output contract | QueryContract and required artifact/check statuses, independent of execution |
| Unmasked tier and preview reuse were underspecified | Explicit privileged unmasked path, stable previews and aggregate model-context budgets |
| Semantic validation relied on vague approval/proof | Bounded operator/grain checks and deterministic typed formula evaluation; no universal theorem prover |
| Reference fields/controls were omitted | TVF binding enum, skip rules, fixed action keys, protocol mapping and mathematical tolerances restored in architecture |
| Relational metadata and JSON plan versioning were underspecified | Same-scope FKs, atomic snapshot hashes, normalized grants and execution-policy version checks |

## 13 PostgreSQL remediation release contract

The first release is generation-only: select an authorized tenant-owned PostgreSQL destination, resolve a table/view or relational index, discover metadata, review relationship/description proposals, add business context, and obtain grounded SQL with typed parameters and optional separately authorized EXPLAIN. No warehouse result rows or RCA conclusions are required.

| Area | Required for this release | Explicit boundary |
| --- | --- | --- |
| Connections | Current membership/grants and verified bindings; lazy destination/credential acquisition only for discovery/inspection | No shared-credential fallback, federation or implicit canonical mapping |
| Compiler | Projection, typed comparisons, null predicates, IN, AND/OR, approved equijoins, grouping, COUNT/SUM/MIN/MAX/AVG, order and limit | Reject unsupported syntax/types and unproven fan-out; preserve LEFT JOIN semantics |
| Onboarding | Exact object resolution, composite declared FKs, reviewed inferred candidates, provenance-backed column drafts, human-overlay preservation | No automatic promotion of inferred joins or business meaning |
| Knowledge | TXT/Markdown, scoped versioned originals/chunks, exact/lexical/vector retrieval with one approved profile, dependency-complete typed context | Explicit lexical-only mode when vector retrieval is unavailable/disallowed; no silent quality equivalence claim |
| Providers | OpenAI/Anthropic qualification, explicit routes/fallback, current restrictions, bounded retries/deadlines/usage | No first-available-provider fallback; no mandatory multi-agent chain |
| Output | Query artifact, resolved interpretation, citations/context manifest, per-check status | No execution authority; known invalid-query inspection cannot return READY |

SEC/CAT/KNW/QRY requirements apply through these supported capabilities. Resource authorization is distinct from W/WT RLS. Row claims must constrain queries, FILTER_ONLY permits approved server predicates only, and unmasked access requires both verified tier and resource permission. Retrieval filters grants before candidate materialization.

Release gates are G0–G6 in the patch. They include zero skipped required integration tests, result-based compiler regression tests, two isolated destination databases, current permission/revocation checks, and at least 60 question-level cases (at least 20 adverse/clarify/refuse/stale-context cases and a held-out subset). Meet the existing 90% semantic correctness and clarify/refuse targets and report false refusals separately. Deterministic security tests must all pass; quality averages cannot compensate for a security failure.

Warehouse execution, evidence delivery/export and RCA must remain unavailable to customer-facing REST/MCP paths until their owning extension gates pass. Gate enforcement itself is remediation work, not an assertion about current code. Retain the existing deterministic math and fixture utilities. Production hosting remains deferred.

## 14 Pre-implementation review decisions

The reviewed patch (review revision 1) corrects the following release contracts:

- R5a provides provider-policy/credential/budget infrastructure before R4 drafting/embeddings; R5b integrates generation afterward. G0 contains unfinished features and records regressions; it does not require R2 fixes to exist already.
- Add explicit DISCOVER permission. New-connection discovery precedes approved query bindings. Generation from still-valid approved bindings needs no live warehouse connection or secret access; requested inspection is independently authorized. Revoked connections/bindings/grants still deny generation.
- The release includes minimal REST authoring: inspect/edit source policies, review/accept/reject descriptions and relationships, approve exact revisions, publish and inspect failures; tenant document upload and scoped grant/binding administration are required. No UI, GitOps workflow or manual database editing is required.
- Exact physical metadata may be auto-imported, but new fields do not silently gain PUBLIC access. Missing required row claims deny access. A workspace boolean cannot switch off required tenant filtering.
- Discovery supports view metadata; generation supports only views with qualified row-preserving isolation. Opaque/cross-tenant/preaggregated views remain explicitly unsupported. Initial customer mappings cover table/schema differences under the same logical field contract; incompatible models use separately authorized workspaces in this slice. General WT logical overlays remain future capability.
- A known invalid-query inspection returns validation failure, not READY. Requested but unauthorized inspection is denied; timeout/unavailability is explicit. Errors must not expose inaccessible schema or raw provider/driver payloads.
- Interactive generation has at most two intent-model calls total, including repair/retry/fallback, within its shared deadline. Drafting/indexing uses separately bounded work budgets. One approved embedding provider is sufficient; chat-provider support does not imply embedding capability.
- Keep MCP, multi-agent/SSE, conversations, execution/evidence and RCA surfaces disabled for this release unless their own gates are qualified. Maintain core REST generation; avoid repairing unused analytical orchestration as a generator prerequisite.

Production hosting remains deferred. These are planned requirements, not assertions that the current code enforces them.
