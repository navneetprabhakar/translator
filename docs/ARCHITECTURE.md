# Governed Analytical Query and RCA Platform Architecture

Version: 2.1.1

Date: 7 December 2026

Status: PostgreSQL remediation baseline; production hosting deferred

Companions: [Product requirements](PRD.md) | [Java Component Blueprint](JAVA_COMPONENT_BLUEPRINT.md)  
Primary reference: [Generalized system specification](/Users/navneetprabhakar/Downloads/GENERIC_SYSTEM_SPECIFICATION.md)  
Reference SHA-256: `5b4120367d26800fe07764051c04c3b1f91a8ea899774e209cee2947c26490db`

Remediation patch: [PostgreSQL vertical slice v2.1.1](POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md). This patch defines the current delivery order, detailed actions and acceptance gates. Broader P4–P7 requirements remain planned; names of existing classes or tables do not establish completion.

G0 keeps the experimental analytics controller, orchestrator, agent services, conversation repository, execution and evidence components outside the default Spring context. The MCP transport and tool beans have their own default-off switch. The math engine is an ordinary Java utility. Core provider administration, retrieval, discovery and query generation remain available. E1–E5 must qualify the corresponding integrations before release enablement.

The PostgreSQL G1 path uses the V5 security-invoker view `current_source_bindings` under transaction-local tenant RLS. Each binding maps logical IDs to observed physical tables. Discovery requires explicit physical names before a binding exists. Query generation checks metadata offline and inspection rechecks access before opening a warehouse pool. The registry bounds local pools at 32 with four connections each. Credential rotation is detected on resolution. See the [G1 evidence](POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md#g1-implementation-evidence-13-december-2026).

G2 enforces scan policies on the primary WHERE, joined ON clauses and correlated lookup inputs. The compiler keeps server values separate from user parameters. Destination pools use a 10-second statement timeout and JDBC cancellation. V6 stores a schema-2 outcome, check results and operator version alongside the binding version, verified context hash and policy revision. Legacy artifacts require regeneration.

G3 uses V7 to isolate physical observations by workspace, tenant and connection. Each completed run records the requested scope. Only observed objects and confirmed absences contribute to drift. A binding pins the catalog revision, endpoint and per-object hashes. Required fields must agree on name, native and logical type, nullability and primary-key membership. Additional physical fields remain outside the logical contract. A changed object needs a new binding even if it later returns to the old shape. A new catalog revision requires rebinding. Unattributed legacy observations remain quarantined.

R5a selects task routes and tenant credentials on every attempt. V8 disables provider access by default. V9 stores new document originals and the query context manifest. The security-invoker granted_chunks view combines only latest versions with reader grants under existing forced RLS. Vector comparison filters by grant, profile fingerprint and dimension before distance calculation. Catalog hydration reads the request pin and retains only permitted sources, fields and accepted joins. Required typed context that exceeds the budget yields clarification.

R5b starts the shared 60-second budget when the generation service pins the catalog and binding. Before each intent attempt, including fallback, the service rechecks the binding and document access. It repeats the checks before compilation and persistence and checks the deadline inside the write transaction. A single local JSON fence removal preserves the payload. The strict intent reader rejects duplicate keys, extra properties, trailing content and numeric enum ordinals. The compiler produces projections, filter expressions with placeholders, grouping, ordering, relationship IDs and the effective limit from the validated plan. This optional schema-2 interpretation is persisted in the contract context manifest for READY outcomes. Existing artifacts remain unchanged.

G6 boots the application on a random port with a test-only RSA verification key, a migrated application store and two isolated destinations. Request IDs in the context manifest link generation to model audit receipts. The harness binds synthetic reserved values separately under a fixture reader. Execution for comparison is confined to the tests. Internal servlet error dispatch preserves controller statuses including cross-workspace 404 responses.

## 1 Decision summary

Adopt the reference's document-first compiled catalog, two-axis isolation, governed FetchContracts, reference-only evidence transport, agent boundaries and deterministic T0–T3 RCA. Retain Java 21, Spring Boot/Web MVC, Spring AI, Maven, JDBC/JdbcClient, Flyway and PostgreSQL with pgvector (PG17 is the current remediation qualification baseline; PG18 and broader PG16+ compatibility require separate qualification). The current repository pins Spring Boot 4.2.0 and Spring AI 2.1.0; retain those pins and qualify their required behaviors during remediation. OpenAI/Anthropic, local OIDC/Keycloak, tenant-owned credentials, local Compose and API-first delivery remain accepted defaults.

The reference enriches the generator architecture; full QA/RCA is a separately gated extension rather than the minimum product. Runtime cannot invent schemas, joins or formulas from uploaded prose. It compiles or fills approved contracts. Missing semantics become clarification or onboarding work. Original MongoDB/Cypher and optional graph-database requirements remain adapter tracks; the generator targets SQL first and the analytical extension initially targets SQL. No full reference-parity claim applies to the core release.

Production hosting remains deferred. No application code, migrations, provider calls, deployment changes or source-reference modifications are part of this revision.

## 2 Logical modules and deployment

```mermaid
flowchart TB
    C[REST and SSE client] --> H[Host gateway]
    H --> R[Agent runtime]
    R -->|Authenticated MCP context| G[Governance service]
    A[Admin API or Git CI] --> O[Catalog onboarding and compiler]
    O -->|Read-only metadata| W[Warehouse adapters]
    G --> W
    H --> P[(PostgreSQL unified state)]
    R --> P
    O --> P
    G --> P
    P --> V[Optional compiled graph projection]
    O --> F[Original document storage]
```

These are five ownership modules, not five mandatory microservices. Start with one Maven application build and package boundaries; add separate runtime/host and governance process profiles when the MCP/QA extension is qualified by multi-replica tests. Use typed in-process calls with an immutable verified context for the core. Add authenticated MCP over HTTP when external agent integration or the analytical extension needs it; the same authorization services run in both paths. A separately runnable worker profile handles onboarding and expiry jobs. Redis, a broker, generic workflow engine and incremental graph event bus are not initial dependencies.

| Module | Internal packages and ownership | Boundary |
| --- | --- | --- |
| multi-agent-runtime | Routing, Spring AI gateway, prompt versions, chat memory, observation recall, tool allowlists, streaming | No warehouse credentials, SQL execution or trusted arithmetic |
| host-gateway | Authentication, context creation, planning/execution interceptors, packet validator, deterministic renderer, CSV exporter | Does not rewrite approved numeric facts or grant model tools broader context |
| governance-mcp-server | Catalog resolver, contract builder, AST verifier/rewriter, evidence validator, quota service, math/localization/temporal/RCA engines, connector SPI | Sole runtime authority for warehouse execution and verdict finalization |
| catalog-onboarding | Schema/dbt sync, drafts/descriptions, approval, SemanticCompiler, snapshot publisher, hybrid indexes | Drafts cannot enter runtime indexes or active snapshots |
| unified-state-store | Typed repositories, forced RLS, schema/migrations, jobs, immutable versions, evidence, audit | Shared persistence package, not an independently networked database service |

Domain modules own their tables and expose services; the state-store module supplies transaction/scoping infrastructure rather than becoming a shared business-logic dumping ground. Domain-specific values exist in catalog documents/fixtures, vendor SQL only in dialect adapters. OpenTelemetry traces connect request, scope, contract, execution and investigation IDs without raw sensitive payloads.

## 3 Security context and isolation

### Two axes

`workspace_id` owns a domain catalog, connection profiles, approved agent configurations and shared knowledge. `tenant_id` identifies a customer within that workspace. Runtime rows require both; shared catalog rows require workspace scope and resource grants. Global identity/reference tables are explicit exceptions. The previous tenant-owned catalog model is superseded rather than maintained in parallel.

The verified RequestSecurityContext includes workspace/customer/principal, roles, row-scope claims, cross-tenant permission, PII tier, request ID, policy revision and expiry. Scope IDs are server-generated. MCP tools never accept workspace/customer IDs as model arguments. Host and service identity must jointly authorize the selected scope; a signed header is not a substitute for checking current membership.

For split processes use HMAC-signed context with key rotation, audience, issued-at, expiry, nonce/request binding and authenticated transport, or mTLS plus equivalent contextual integrity. Reject spoofed client context headers and replay. Host authentication begins with OIDC locally; gateway mTLS is an optional production integration, not a hosting choice.

### RLS and isolation tiers

- Use transaction-local workspace/customer settings with forced RLS, both read and write policies, and roles without table-owner/bypass privileges. Verify pooled connection reuse and absent-context denial.
- Application storage starts shared with forced RLS; customer-owned destination credentials are the initial DEDICATED_CREDENTIALS path. SHARED_LOGICAL warehouse credentials are separately enabled only for a connector that passes full AST isolation tests. Use parameterized server injection, not model-authored filters. Native read-only/IAM/RLS controls are defense in depth.
- DEDICATED_CREDENTIALS selects explicit workspace/customer secret references and isolated pools. No silent fallback from a customer secret to a broader workspace secret.
- DEDICATED_SILO is a future isolation capability. A separate schema alone is a namespace, not proof of a stronger security boundary; roles, connection routing and RLS still apply.
- Dedicated deployments must pass the same functional isolation suite. Never advertise unimplemented tiers merely because their enum values exist.

ENTITY and TENANT_WIDE remain within the current customer. CROSS_TENANT requires principal and workspace approval and initially supports aggregate-only contracts. Store its state under the requesting customer's runtime scope with a separate restricted contract grant and immutable authorized data-scope manifest. It never switches ordinary app RLS to “all tenants”; every access to its evidence rechecks the elevated grant. Disallow cross-tenant record export initially.

### Permissions, masking and provenance

PUBLIC means selectable within authorized scope, not publicly accessible. Column/row rules constrain supported operations and disclosure; they do not promise protection against all statistical inference from arbitrary aggregate queries. Cross-tenant aggregation remains disabled until its disclosure controls are explicitly qualified. FILTER_ONLY is usable only in approved server predicates and cannot leak through projection, grouping, order, nested expressions or error messages. FORBIDDEN is excluded throughout. MASKED uses an approved dialect-supported transformation unless verified PII tier is UNMASKED and resource policy grants original-value access; sensitive joins/aggregation occur only under compiled policy. Plain SHA-256 is a reference-compatible transform, not anonymity: low-entropy values may be guessed. Initially implement only a qualified catalog-selected SHA256 transform or suppression; keyed pseudonymization is a later capability if required, not a new key-management-service prerequisite. Distinct masked/unmasked executions have separate evidence identities and ACLs. Policy changes never transform already-masked data back to originals. If a cached/stored original-value result loses its unmasked grant, deny delivery or derive a newly masked packet under current policy; merely checking its old evidence ACL is insufficient.

Catalog documents can contain confidential business logic. Workspace sharing is explicit. Customer-private RAG stays in separate customer-scoped rows and cannot be promoted into the shared catalog without authorized sanitized publication. Derived descriptions, definitions, examples, observation memory, evidence and artifacts inherit source restrictions. Current authorization overrides a pinned historical snapshot.

Endpoint allowlists, TLS and driver-option restrictions apply to connectors and providers. Private-network provisioning and production topology remain deferred. Model routes, tools, graph mode, discovery profiling, execution, RCA, export and each adapter have independent capability flags; effective availability intersects all policy layers. No flag can disable isolation or mandatory validation.

## 4 Authoring model and compiler

### Incremental authoring scope

Core onboarding requires WorkspacePolicySpec and DataSourceSpec plus accepted relationships/rule fragments referenced by them. Basic field projection, literal filters, ordering and supported aggregations compile from explicit user intent over approved sources; no named MetricSpec is required for COUNT or SUM. Named business measures require accepted MetricSpec meaning. EntitySpec/RecordProfileSpec are used by richer entity/record workflows; RcaPlaybookSpec is required only for RCA checks. One valid snapshot may contain only the kinds needed by its enabled capabilities.

A published source can carry `structurally_valid` without `engine_verified`; query-only output shows that distinction. No full metric compiler, DuckDB adapter, EvidenceStore or five-agent graph is required to discover a table and generate a query.

### Six document kinds

The reference groups the final two schemas together; implement six kinds rather than an ambiguous five-kind enum.

| Kind | Required contents |
| --- | --- |
| WorkspacePolicySpec | Default timezone, allowed dialect/connection profiles, isolation tier, customer RLS mode, allowed cross-tenant scopes, windows/rows/scan/token limits, preview/export/retention policy |
| DataSourceSpec | Stable source ID, exact FQN, TABLE/VIEW/TVF kind, fields/types/labels/access policy, partition/event-time/natural keys, DIRECT_COLUMN/JOIN_LOOKUP/EXEMPT_PUBLIC_DIM RLS, mandatory predicate, approved joins, TVF parameter signature |
| EntitySpec | IDs/names, aliases, parent/child/peer DAG relationships, source bindings, four temporal modes, ordering/deduplication keys, attributes, bundles, history recipes, complete-set requirements |
| MetricSpec | Base/derived kind, unit, additivity, compute-after-aggregation, surfaces/source preferences/grains, allowed dimensions/entity types, anti-substitution, FormulaAst and RCA decomposition/playbook bindings |
| RecordProfileSpec | Approved projections/aliases, entity filters, key and order fields, time limits, default and absolute row caps |
| RcaPlaybookSpec | T2/T3 checks, applicability, evidence requests, MODEL/DAILY_SERIES/PERIOD_COMPARABILITY/CONSTRAINT_BINDING evaluators and declared constraints |

FormulaAst has typed `MEASURE`, `CONST`, `ADD`, `SUB`, `MUL`, `SAFE_DIV` nodes. Bindings contain reviewed SQL fragments parsed against DataSourceSpec; fragments are not arbitrary executable scripts. Join keys may be composite and tenant-scoped. Dependency DAGs for formulas must be acyclic; entity relationships can be multi-parent DAGs, with cycle checks where hierarchy traversal requires them.

Add explicit semantic fields not fully resolved by the reference: time interval convention, source watermark/coverage, deterministic tie-breakers, freshness, null/empty aggregate policy, unit compatibility and denominator-domain constraints. No default can convert missing measurements into zero without catalog authorization.

### Native schema extensions for the original targets

DataSourceSpec keeps its SQL schema for TABLE, VIEW and TABLE_VALUED_FUNCTION. Add explicit versioned DOCUMENT and PROPERTY_GRAPH variants for COLLECTION, NODE_LABEL and RELATIONSHIP_TYPE; SEARCH_INDEX is reserved until its adapter exists. Each carries native paths/types, optionality, array/set multiplicity and source observations. MongoDB/Cypher bindings use structured native expressions and approved relationship patterns, not misleading `expression_sql` or SQL dialect values. Physical discovery can be partial for schemaless sources and records its coverage.

A QueryContract names its language family and supported operator version. A SQL-only compiler cannot publish a MongoDB/Cypher binding as verified. Validate native schema variants and a minimum operation matrix as part of P4; retain the same ownership, provenance, snapshot and ACL model. Internal graph-context projection and a graph query destination have independent configuration/flags.

### Stage 1 Sync

Inspect warehouse metadata and optional dbt manifest/semantic manifest with read-only metadata grants. Preserve exact identifiers/types, nested shape where applicable, view/TVF definitions and source fingerprints. A relational index resolves to its owner; a search index requires a later adapter. Scheduled/webhook sync uses scoped service identity.

Store native observations separately from human overrides and AI drafts. Preserve RLS/access/mandatory predicates across sync. Imported lineage and dbt tests are evidence, not proof of enforced keys. Auto-approve exact physical metadata only; new joins/policy exceptions require acceptance or an explicit trusted-import rule. Dropped columns invalidate dependent capabilities. Optional profiling returns bounded statistics and coverage, not raw customer strings.

### Stage 2 Draft and approval

The isolated drafter uses authorized metadata, native comments, dbt descriptions and documents to propose field descriptions and semantic specs. Persist source references, unknowns, route/prompt/model revisions and review state. Confidence ranking is a review aid, not a correctness certificate. Preserve human edits. DRAFT content is visible only to authorized authoring views, never runtime semantic search, contracts or RCA. Approval can be by steward or authorized Git CI with audit; it need not be a separate person.

### Stage 3 Compile and publish

1. Validate JSON/YAML schema, references, types, source compatibility, grain, units and formula acyclicity.
2. Parse SQL fragments and derive fields used; verify every field/function/TVF binding and approved join.
3. Verify customer RLS and mandatory predicate coverage, including lookup sources and public-dimension exceptions. Customer workflows default to REQUIRED; OPTIONAL/NONE cannot authorize an unfiltered customer execution path.
4. Compile formulas and, only when RCA is enabled, decomposition definitions. Use a bounded typed FormulaAst evaluator, not a general symbolic algebra prover. GENERAL_FORMULA_SHAPLEY evaluates the very same approved target AST, avoiding a second formula to prove equivalent. ADDITIVE_EXACT and PRODUCT_OF_POWERS_SHAPLEY require structural matching/canonicalization within supported forms. Retain 20 deterministic positive vectors with the reference 1e-9 check plus boundary/zero/negative/unit tests; these are regression checks, not proof. Unsupported structural identities disable that decomposition capability rather than blocking unrelated query generation.
5. Execute supported non-executing engine checks under budgets. A connector lacking required dry-run/inspection capability cannot mark an executable binding verified; it may remain authoring-only. Do not replace EXPLAIN with a result-producing SELECT merely to claim a dry-run.
6. Canonicalize approved document revisions, compiler version and dialect bindings into a manifest hash. Build compiled_graph and runtime/search entries in staging; model embedding calls and warehouse probes occur outside the final transaction. Snapshot hashes include approved document contents, relevant workspace policy, compiler/operator/dialect versions and index-profile metadata, but exclude timestamps, embedding bytes and mutable credentials; record embedding/index readiness separately. Repeated equivalent manifests have the same revision.
7. In one short PostgreSQL transaction verify expected revisions, commit the immutable snapshot/index readiness and atomically switch workspace active revision. Failure preserves the prior active snapshot. Runtime pins revision per turn/investigation; live permissions and invalidation still apply.

## 5 Default RAG and optional graph mode

RAG resolves approved exact IDs/aliases first and merges lexical/vector ranks using RRF, initially k=60. Apply workspace, revision and ACL/customer filters before candidate materialization. Rankings must not incorporate unauthorized candidates. One embedding profile is selected through retrieval fixtures; dimensions are not hard-coded to 1536. A tenant disallowing the provider gets explicit lexical-only mode or cannot activate vector retrieval.

Authorized document prose helps disambiguation and explanation, not new executable formulas. Resolve all required catalog dependencies; conflicts require clarification. Version document sources and record the actual context manifest. Do not drop a mandatory rule to fit token budgets.

The compiled dependency graph is JSONB in PostgreSQL in default mode. Optional Neo4j projection is built from the same revision, with scoped nodes/edges and atomic projection activation. Use full rebuilds first. No graph-node hand-authoring or second semantic source of truth. Compatible PostgreSQL traversal is fallback; graph-only capability unavailability is explicit. Neo4j as an internal projection is separate from Neo4j as a query destination.

## 6 Warehouse and target adapter boundaries

WarehouseConnector provides metadata inspection, optional profiling, dryRun/validate, bounded executeReadOnly, cancellation and dialect capability reporting. WarehouseDialect owns quoting, parameter placeholders, safe casts, dates/buckets, array operations, TVF syntax and supported AST rendering. The engine owns IDs/rules; adapters own vendor syntax.

Start with PostgreSQL generation/inspection. Expand BigQuery/Databricks, then MongoDB/Cypher as core target adapters; add DuckDB with hermetic analytical execution tests. Snowflake/Trino follow as further SQL adapters; each engine must pass native integration tests beyond the hermetic suite. No JDBC connection alone constitutes supported governance. Single target connection per contract remains the rule; do not federate joins across engines.

JSqlParser is a candidate, not assumed to cover all warehouse ASTs or correct rewriting. Before enabling a dialect, qualify binding resolution, aliases, CTEs, nested scopes, functions, TVFs, unions and rewritten outer joins. Unsupported constructs fail closed. For compiler-generated queries, use known structured plans and verify the rendered AST.

MongoDB and Cypher in the core adapter track implement analogous contract ownership, operation allowlists, row/entity scopes, field policy, completeness, quotas and evidence packets using native plan families. They do not reuse SQL string rewrites. No initial claim of non-SQL RCA parity. Elasticsearch/OpenSearch remains a later query-family decision.

## 7 QueryContract and FetchContract

### Generator output and limits

A QueryContract binds workspace/customer/principal scope, connection, snapshot, physical references, accepted join paths, permitted operators, explicit user predicates, mandatory security predicates, output schema and validation obligations. It is generated by server resolution of structured intent into a typed Query Intermediate Representation (Query-IR) and compiled directly into target dialect syntax by construction, not by approving or patching raw model SQL strings after the fact. JSqlParser (or a qualified multi-dialect validator) applies only where external/execution-agent SQL must be parsed and checked. Basic source-field queries do not require named metric or record-profile specs. Ambiguous joins, undocumented business formulas, unknown join cardinality preventing safe aggregation, and unsupported native operators require clarification or authoring review.

QueryArtifact returns target language/dialect, query text, typed parameter definitions with reserved security parameters separated, original/resolved intent, citations, contract/snapshot/policy versions and per-check PASS/FAIL/UNSUPPORTED/NOT_PERFORMED. The rendered query includes server-authored mandatory scope predicates or reserved typed scope bindings; query export does not omit security filters because it is not being executed here. No rows, evidence counts or computed findings appear in query-only output. Engine inspection is optional and separately granted. Edited query text or parameter scope invalidates prior checks; an export is not an execution authorization token.

Initial relational operations: projection, typed literals and comparisons, AND/OR, approved equijoins, grouping, SUM/COUNT/MIN/MAX/AVG, ordering and limits. Check grain through joins; distinguish COUNT(*) from COUNT(field), validate grouping, null semantics, type/units and ambiguity. No fan-out rewrite is assumed safe without declared grain/cardinality; unsupported to-many aggregation returns a limitation. MongoDB and Cypher receive explicit operation matrices (array correlation/unwind/missing values and bounded direction/path uniqueness respectively), qualified before their flags enable generation. Do not translate a SQL AST and claim equivalent non-SQL semantics.

### Execution extension

FetchContract extends QueryContract with fetch type, result/scan/time caps, expected evidence obligations, ownership and expiry. The following controls apply to execution and cannot be bypassed by a core generation artifact.


A FetchContract is an immutable server object keyed by an opaque fetch_ref, workspace/customer, principal/grant scope and pinned revision, with expiry. Contract fields include version, fetch type, allowed source versions, exact metric/attribute/record expressions, expected columns/types, entity scope, time bounds/grain, allowed dimensions, row-change mode, ordering, result/scan/time limits, completeness obligations, source policy hashes and optional server-authored SQL. Inputs become typed parameters; model text never selects tenant IDs.

Prefer server-authored SQL for all deterministic workflows; require it for TENANT_WIDE/CROSS_TENANT. The reference-compatible execution agent may render only supported contract-bound entity/record variants. Relation allowlisting alone is insufficient: enforce selected expressions, joins, filters, grouping, time range and limit semantics against the contract. Canonical structural AST comparison ignores formatting, not semantic differences. Unsupported equivalence is rejected rather than guessed.

Execution sequence (query-only generation uses the applicable structural/policy checks without steps that execute/store results):

1. Load owned, unexpired contract and check current authorization, flags, validity and quota reservation.
2. Resolve/parse one approved SELECT statement; reject DML/DDL, writable CTEs, arbitrary procedures/UDFs, external/file functions, disallowed volatility and record SELECT star. Deeply bind identifiers, distinguishing CTE aliases from physical relations.
3. Verify complete contract conformance and column policies through every expression context. Wider queries are not allowed simply because their tables are allowed.
4. Rewrite every physical scan with typed customer/claim predicates, mandatory predicates and required partition/time constraints. DIRECT_COLUMN filters directly; JOIN_LOOKUP uses a governed approved lookup; EXEMPT_PUBLIC_DIM requires reviewed exemption. Recurse through subqueries/unions; preserve outer-join null semantics, aliases and types. Mask at approved output boundaries without changing internal key semantics.
5. Server chooses scope-specific predicates: CROSS_TENANT is an explicit authorized branch, not accidental omission of the customer filter. Its approved row claims, aggregate restrictions and field policies still apply.
6. Rebind and validate rewritten AST; run connector-supported non-executing inspection. Enforce hard estimated limits where available, and engine execution budgets/cancellation. If a required cost bound is unmeasurable/unenforceable, reject that capability rather than treating unknown as zero.
7. Execute read-only with exact typed parameters, stable ordering where required, and bounded stream into the EvidenceStore. Validate columns, row caps, quality and sentinels before marking evidence valid.
8. Return an owned reference and at most 50 preview rows. Syntax repair creates a new artifact; it cannot alter the contract or business meaning. Only one SQL repair is allowed.

Source policy revisions are pinned for reproducibility but tightened current policies take precedence. Revoke/stop on drift or stale authorization. A driver read-only hint is not a complete security boundary; use restricted warehouse roles as well. Query-only mode returns contract-conformant SQL without evidence and with check statuses. Plain EXPLAIN, never EXPLAIN ANALYZE, is an inspection default where supported.

## 8 Evidence and result transport

Full bounded fetched rows live in PostgreSQL EvidenceStore pages, initially 500 rows/page subject to byte caps. Runtime model access is limited to one stable server-selected preview of at most 50 rows per evidence item and approved aggregate/analysis facts, with a total row/token/byte budget per turn. Repeated calls return the same preview; offsets or alternate pages are not model-controlled. Multiple evidence previews must not silently exceed the aggregate budget. `get_evidence` pagination is host/service-only; withholding it from model allowlists prevents reconstructing full data by repeated calls. Opaque references are identifiers, not bearer authorization.

EvidenceHeader stores source/contract/snapshot/scope, logical columns and labels, fetched_rows, source_rows_total when known, complete/partial/unknown state, truncation cause, watermark/coverage, schema fingerprint, page/byte counts, query/parameter hash and expiry. Finalize validity only after page write completion; partial pages from crashed execution cannot masquerade as complete evidence. Result masks apply before previews, store/export delivery under the selected policy; grants never permit unmasking an already masked stored packet.

`__total_row_count` is a completeness check only when the contract defines its stage and count semantics. For nonempty complete results require a consistent total equal to fully fetched rows and strip the sentinel from display. Empty results have no sentinel row: require trusted exhausted-cursor/engine completion or an authorized count witness under consistent data semantics, otherwise completeness is unknown. Caps/truncation cannot satisfy complete-history contracts. `__change_kind` must be ADDED/REMOVED/MODIFIED and is meaningful only for complete set comparison.

Stable pagination uses materialized stored pages; do not rerun changing warehouse queries for each export page. CSV export streams up to 10,000 rows, marks export completeness separately from evidence completeness, uses UTF-8/RFC-4180 and guards spreadsheet formula injection. Byte and principal scope limits also apply.

New starting TTL defaults: factual contracts/evidence 24 hours; active investigations and their required evidence up to seven days, bounded by workspace/customer policy. These require qualification before enabling execution. Query history remains 30 days, originals until deleted, backups seven days. Persist minimal packet/observation references, not full rows in messages. Expired evidence invalidates fresh factual reuse; do not silently extend retention by copying it to chat. Legal/audit retention and production RPO/RTO remain deferred.

## 9 PostgreSQL logical schema

Create tables by feature, not all at startup. P1 owns identity/policy/connection/provider/jobs; P2 owns source observations, document revisions/approvals, snapshots, annotations/proposals and retrieval; P3 owns QueryContracts/artifacts and validation. Execution/evidence/conversation/export tables arrive with P5, RCA state with P6. Graph projection storage is independent in P4. Migrations are added when their feature is implemented, not generated dynamically for each tenant flag. Once installed, tables may remain when a feature is disabled; disabled integrations must not require external services to start the core.


### Scope and design simplification

Replace the previous generic catalog-item/version registry and many semantic subtype tables with immutable JSONB document revisions, compiled snapshots and typed runtime tables. V1–V4 migrations now exist. Remediation must use additive, sequential Flyway migrations with explicit backfill and validation; do not edit applied migrations or assume existing state is disposable. JSON schemas and compiler reference checks enforce domain structure; composite database FKs enforce scope/ownership for stable entities and runtime objects.

Notation: W means workspace-scoped RLS; WT means workspace/customer-scoped RLS; G means tightly restricted global identity/reference data. Every WT table has non-null workspace_id and tenant_id. Every W table has workspace_id. No nullable customer ID is used as a magic cross-tenant runtime identity. Same-scope FKs include both axes where applicable. Exact IDs may be UUIDs or opaque text tokens; security does not depend on unguessability.

### Identity, policy and configuration

| Table | Scope and key | Main fields and constraints |
| --- | --- | --- |
| workspaces | G directory; workspace_id | Name, status; enumerate only through authorized memberships |
| workspace_tenants | W; workspace_id, tenant_id | Customer status and policy revision; parent for all WT rows |
| principals | G; principal_id | OIDC issuer/subject, human/service kind; unique issuer/subject |
| workspace_memberships | W; workspace_id, principal_id | Catalog/admin roles; does not imply customer access |
| tenant_memberships | WT; workspace_id, tenant_id, principal_id | Customer roles/status; FK to principal and workspace customer |
| feature_definitions | G; feature_key | Global capabilities, emergency defaults |
| workspace_features | W; workspace_id, feature_key | Workspace enablement/revision |
| tenant_features | WT; workspace_id, tenant_id, feature_key | Customer restrictions; cannot override workspace denial |
| connection_profiles | W; workspace_id, connection_id | Engine/dialect, endpoint, allowed objects, native capabilities, sharing policy; no embedded credentials |
| workspace_credentials | W; workspace_id, connection_id, credential_id | Approved shared secret reference, rotation version, dedicated-use policy |
| tenant_credentials | WT; workspace_id, tenant_id, connection_id, credential_id | Customer secret reference/version; no implicit shared fallback |
| connection_grants | WT; workspace_id, tenant_id, principal_id, connection_id, operation | Composite FKs, object scope, execution/inspection/export distinctions |
| provider_configs | W; workspace_id, provider_id | Approved provider/endpoints; customer credential lookup is separate |
| tenant_provider_credentials | WT; workspace_id, tenant_id, provider_id | Secret reference and enabled state |
| llm_routes | W; workspace_id, route_id, version | Task, provider/model IDs, allowed fallback, output schema, deadlines; customer policy intersects |
| agent_configs | W; workspace_id, agent_name, version | Prompt, route, tool allowlist, direct-return set, active pointer/activation audit |
| embedding_profiles | W; workspace_id, profile_id, version | Model, dimension, normalization; compatible physical vector index family |
| tenant_quota_policies | WT; workspace_id, tenant_id | Concurrency, per-query/day scan/credits, hourly LLM budgets, evidence byte/TTL limits |

Workspace-scoped admin metadata inspection and compilation use narrowly scoped workspace service identities. A missing tenant context never grants runtime table access. Cross-workspace scheduler work claims metadata only and enters each job's verified scope before accessing content.

### Catalog and knowledge

| Table | Scope and key | Main fields and constraints |
| --- | --- | --- |
| schema_sync_runs | W; workspace_id, sync_id | Connection, source fingerprint, scope, coverage, status, observed_at |
| customer_connection_bindings | WT; workspace_id, tenant_id, connection_id, binding_version | Verified customer schema fingerprint/override, accessible source mapping, profile validity; no cross-customer schema assumption |
| schema_observations | W; workspace_id, sync_id, source_id | Immutable native schema/types/keys/partition/lineage payload; no raw customer strings |
| catalog_documents | W; workspace_id, doc_kind, doc_id | Stable head, latest_revision, optimistic lock; six-kind enum |
| catalog_document_versions | W; workspace_id, doc_kind, doc_id, revision | Immutable spec JSONB, schema version, hash, source refs, author/time; proposal origin |
| catalog_review_events | W; workspace_id, decision_id | FK to exact document revision, approve/reject actor/reason; append-only |
| catalog_validity | W; workspace_id, doc_kind, doc_id, revision | Current drift/revocation status; never mutate version content |
| column_annotations | W; workspace_id, annotation_id, revision | Source/field path, native/human/AI channel, text, unknowns, model/prompt/context refs; authoring-only until published |
| relationship_proposals | W; workspace_id, proposal_id, revision | Source pair, composite predicates, cardinality, temporal scope, evidence, decision; approved bindings compile into specs |
| catalog_builds | W; workspace_id, build_id | Frozen manifest, compiler version, validation report, staged search readiness, failure reason |
| catalog_snapshots | W; workspace_id, catalog_revision | Immutable manifest, compiled_graph, dialect bindings, compiler/profile versions, published_at |
| catalog_snapshot_documents | W; workspace_id, catalog_revision, doc_kind, doc_id | FK to exact approved document revision; one version per identity |
| workspace_catalog_head | W; workspace_id | Active revision, lock version; one pointer avoids multiple is_active rows |
| catalog_search_index | W; workspace_id, catalog_revision, item_kind, item_id | Title/aliases/entity type, tsvector, embedding/profile, metadata/ACL dependencies; FK to snapshot |
| workspace_documents and versions | W; workspace_id, document_id and version | Original storage ref/hash, owner, source anchors, extraction status and ACL |
| workspace_rag_chunks | W; workspace_id, chunk_id | Versioned document FK, text, tsvector, compatible embedding, source location |
| tenant_documents and versions | WT; workspace_id, tenant_id, document_id and version | Customer-private equivalents; never auto-promoted into shared catalog |
| tenant_rag_chunks | WT; workspace_id, tenant_id, chunk_id | Private content/search/profile; live grants applied before retrieval |
| workspace_document_grants / tenant_document_grants | Separate W and WT physical tables | Composite FK to matching document and authorized principal/membership; no nullable tenant_id or polymorphic unrestricted resource IDs |
| graph_projection_versions | W; workspace_id, catalog_revision, projection_id | Optional graph schema version, build/ready state, completeness hash |

“and versions” denotes separate head/revision tables when implemented, not one mutable original. Native source evidence, document passages, profile observations and review decisions use explicit typed references in authoring records. Compiler validates these references and source visibility before publication. Generated catalog facts may be shared only when their provenance permits it. Database constraints alone cannot validate arbitrary JSON cross-references; compiler validation is mandatory.

Profile measurements that could disclose customer-specific statistics are WT observations and cannot be placed in shared schema metadata without sanitized approval. Synced physical structure itself may be W-scoped when authorized. This distinction prevents the new workspace catalog from leaking customer values.

### Runtime, evidence and investigations

| Table | Scope and key | Main fields and constraints |
| --- | --- | --- |
| conversations | WT; workspace_id, tenant_id, conversation_id | Owner principal, title, timestamps, access policy |
| conversation_messages | WT; workspace_id, tenant_id, message_id | Conversation FK, role, bounded text, packet refs, snapshot, route version; no copied result rows/previews |
| request_scopes | WT; workspace_id, tenant_id, scope_id | Principal/grants, policy/context hash, scope mode, request/correlation, expiry |
| query_contracts | WT; workspace_id, tenant_id, contract_id | Scope/snapshot/policy, structured intent, source/operator bindings, checks; no evidence/execute authority |
| query_artifacts | WT; workspace_id, tenant_id, artifact_id | Scope/snapshot FKs, interpretation, contract/query/typed-parameter hashes, route versions, checks; immutable revisions |
| fetch_contracts | WT; workspace_id, tenant_id, fetch_ref | Scope, snapshot, contract version/JSONB, principal grants, expiry, integrity hash |
| execution_runs | WT; workspace_id, tenant_id, execution_ref | Contract/artifact, idempotency key, run/lease status, engine handle, quota reservation, limits, actual usage, evidence ref |
| evidence_headers | WT; workspace_id, tenant_id, evidence_id | Contract/execution FKs, columns/types/labels, fetched/source counts, completeness, coverage, quality, byte/page count, status, expiry |
| evidence_pages | WT; workspace_id, tenant_id, evidence_id, page_no | Header FK, bounded rows JSONB, checksum; 500-row target plus byte cap |
| observation_ledger | WT; workspace_id, tenant_id, observation_id | Conversation, server-extracted key/value/unit/asOf, contract/evidence, scope, snapshot, validity/expiry |
| rca_investigations | WT; workspace_id, tenant_id, investigation_id | Metric/scope, pinned revision, windows, state, current_version, budgets, capability gaps, final packet ref, expiry |
| rca_fetch_bindings | WT; workspace_id, tenant_id, investigation_id, role_key | Contract/evidence refs, expected role/owner/window, completeness state; unique planned obligation |
| rca_assessments | WT; workspace_id, tenant_id, investigation_id, check_id, revision | Proposed verdict, owned evidence refs, server verdict/downgrade reason, evaluator version |
| final_packets | WT; workspace_id, tenant_id, packet_id | Versioned packet facts/schema/hash and evidence refs; previews attached at delivery, not retained in history; payload retention bounded by source policy |
| feedback | WT; workspace_id, tenant_id, feedback_id | Artifact/packet, proposed correction, review status; no automatic promotion |
| approved_examples | WT or explicit sanitized W publication | Reviewed interpretation/query/contract/snapshot manifest; independent retention and provenance |

Evidence IDs cannot be reused for unrelated scope/time/metric even within the same customer. Owned references alone do not prove evidentiary relevance; server validators check role, snapshot, window, source, quality and completeness. Cross-tenant aggregate evidence remains restricted to its creating elevated scope.

### Operations and indexing

| Table | Scope and key | Main fields and constraints |
| --- | --- | --- |
| workspace_background_jobs / tenant_background_jobs | Separate W and WT physical tables; job_id | Operation, verified service/user identity, source revision, lease/attempt/deadline, idempotency key; transactionally inserted with owning change |
| quota_reservations | WT; workspace_id, tenant_id, reservation_id | Operation/window, estimated budget, actual settled usage, lease expiry; atomic counters prevent parallel overspend |
| tenant_quotas | WT; workspace_id, tenant_id, window_key | Active queries, scanned usage/credits, token accounting; reconcile expired reservations |
| usage_records | WT; workspace_id, tenant_id, usage_id | Request/job/provider/engine, usage, route/price version where available; no credential values |
| workspace_audit_events / tenant_audit_events | Separate W and WT physical tables matching operation scope | Actor, action, scope/resource, decision, policy revision/time; protected append-only access |

Start with PostgreSQL durable jobs, not duplicate jobs plus an outbox for identical work. Evaluation remains fixture files and CI reports, not a new evaluation service. Index scope-qualified PK/FKs, expiry and job claim paths, snapshot/alias lookup, tsvector and dimension-compatible vectors. Validate filtered vector recall; exact search is acceptable for small authorized candidate sets. Redis caching is optional and never authoritative.

Deletion revokes first, then purges relational content, evidence pages, objects, vectors, graph projections and caches. Reapply deletion/revocation markers before serving restored backups. Pilot retention is not a production compliance decision; audit retention and RPO/RTO remain gates.

## 10 Analytical MCP interface and host tools

MCP and the 24-tool inventory below are analytical integration contracts, not mandatory startup tools. Core REST handlers call typed governance services directly. Expose only tools whose feature and connector capabilities are enabled. The two-process reference acceptance suite is required when this MCP profile ships; internal context validation is required from P1.


Expose the reference's 24 governance tools in a versioned schema. The inventory below preserves names and responsibilities; precise argument/type/error JSON schemas ship with their P5/P6 tools; core QueryContract/REST schemas are fixed before P3. All scope identifiers and revision binding are injected/validated out of band. Tool descriptions are not a source of authorization.

| Group | Tools | Contract |
| --- | --- | --- |
| Routing and time | kg_resolve_intent, kg_get_route_plan, get_current_datetime | Return approved workflow candidates/steps and server time; timezone must be allowed and valid |
| Metric discovery | kg_list_metrics, kg_get_metric_definition, kg_resolve_metrics | Resolve IDs, aliases, units, capabilities and anti-substitutions within pinned snapshot |
| Metric fetching | kg_build_metric_fetch_plan, kg_build_metric_comparison_fetch_plan | Typed metrics/entity scope/dimensions/windows -> ready contracts or explicit violations |
| Contribution | kg_compute_metric_contribution | Server formula evaluation only; governed workflow resolves measures from owned evidence, not model arithmetic |
| Entity discovery | kg_resolve_entity_lookup | Approved recipe/attribute/bundle candidates |
| Entity fetching | kg_build_entity_resolution_fetch, kg_build_entity_identity_fetch, kg_build_entity_fetch, kg_build_entity_opening_state_fetch | Resolve names/hierarchy/state/history using approved keys, temporal recipes and completeness rules |
| Records | kg_resolve_record_profile, kg_build_record_fetch | Approved profile/projections/order/filters/window/caps |
| Execution | kg_get_fetch_contract, execute_query, get_evidence | Owned contract; validated SQL + fetchRef; host-only evidence paging |
| RCA | rca_start, rca_advance, rca_record_assessments, rca_finalize, rca_get_investigation | Snapshot-pinned persistent state machine and deterministic final packet |

Host/runtime tools are separate from that count: `plan_request`, `investigate_metric` and `execute_query_request`. Public model arguments never include workspace_id, tenant_id, unrestricted SQL policy settings or secret references. The original optional `scopeId` argument is host-injected and not model-writable. Explicit `asOf` is a data-time input, not a security-context override.

The reference contribution tool accepts numeric measure maps. Preserve such a calculator form only as an explicitly non-evidentiary utility, or require the host to replace maps with server-resolved values. An RCA claim must use owned baseline/incident evidence refs; arbitrary model-supplied measures cannot become trusted observations. This is an intentional tightening of the reference contract.

MCP schemas return typed violations, readiness and expiry outcomes. Unauthorized identifier replay returns NOT_FOUND. A normal incomplete request returns clarification/capability-gap details without leaking inaccessible object names.

## 11 Agent orchestration and output contracts

Core generation uses one bounded intent/generation orchestration service plus deterministic resolver/validator; it need not invoke all roles below. The analytical extension adopts the reference role matrix. Prefer direct deterministic dispatch/rendering where the request is already typed; do not add a model call solely to echo server-authored SQL or tables.


| Role | Allowed actions | Direct boundary |
| --- | --- | --- |
| orchestrator | plan_request or investigate_metric; tenant-scoped memory and authorized knowledge | One route hop; child packet bypasses orchestrator generation |
| planning | Approved kg discovery/builders, server time, execute_query_request | Host attaches captured evidence and validates PlanningPacket |
| query-execution | kg_get_fetch_contract, execute_query | One compliant query or server-authored SQL; one repair maximum |
| rca | Server time, rca tools, execute_query_request | rca_finalize bypasses RCA model and orchestrator |
| result-generation | No data tools; policy-constrained ALLOW/REDACT/DENY and optional prose | Cannot alter server numbers, table cells, verdicts or evidence IDs |

`returnDirect` is required behavior, not an assumption about a framework annotation. Test it through the chosen Spring AI adapter. Host schema validation and mandatory access checks always execute even when model restatement is bypassed. Security redaction is deterministic; optional model review may tighten disclosure but cannot loosen it. Final tables and key-number text are rendered from verified packet fields.

PlanningPacket includes status, canonical scope, server-linked facts, bounded evidence_rows, quality, reusable observations and limitations. RcaPacketV2 includes version, status, revision/investigation, movement, decompositions, localization, configuration changes, constraints, check catalog/assessments, evidence refs, deterministic key-number tables and validation. ReviewAgentResponse has ALLOW/REDACT/DENY and a reason; it is not an alternate numerical answer.

PlanningToolInterceptor injects server scope IDs and blocks tools during packaging repair. QueryExecutionCallInterceptor verifies contract/evidence ownership and extracts observations in code. PlanningCallInterceptor reattaches server previews/quality and permits at most one tool-disabled packaging repair. Observation recall checks scope, asOf, evidence TTL and snapshot; stale observations trigger explicit refetch/clarification.

Use provider streaming for supported interactive routes, with host SSE progress/heartbeats, timeouts, disconnect cancellation and backpressure. A model may emit no tokens while reasoning; streaming alone cannot prevent network idle resets. Factual turns retain a 60-second shared budget and at most two attempts per provider stage; RCA has separate asynchronous quotas/deadlines. Route/model/agent/tool versions are recorded. No automatic unapproved fallback.

## 12 Deterministic math and RCA

### Formula evaluation and T1

Use Java BigDecimal with DECIMAL128 context and explicitly versioned rounding/null/division rules. Base measures are aggregated at approved grain; derived metrics compute after aggregation when declared. Reject incompatible units and missing required measures. Non-additive measures cannot be summed over segments simply because they are numeric.

Implement three decomposition modes with at most 10 factors:

- ADDITIVE_EXACT: for y = c0 + sum(ci * xi), contribution i is ci * (xi1 - xi0).
- PRODUCT_OF_POWERS_SHAPLEY: evaluate all coalitions using baseline/incident values and declared nonzero integer exponents.
- GENERAL_FORMULA_SHAPLEY: evaluate the approved FormulaAst for each coalition and accumulate factorial-weighted marginal differences.

Cache coalition evaluations within one calculation, bound runtime, and return residuals/tolerances. “Exact” means complete coalition enumeration, not infinite-precision arithmetic under DECIMAL128. Conservation threshold is abs(sum(contributions) - movement) <= 1e-6 * max(1, abs(movement)). Undefined coalition division marks root analysis blocking/UNDEFINED and child-level limitations nonblocking when justified. Validate negative, zero, small/large and mixed-sign values against declared metric domains; positive-only compiler vectors are insufficient.

### Persistent pipeline

State includes T0_FETCHING, STOPPED_AT_GATE, T1_COMPUTING, T2_FETCHING, T2_ASSESSING, T3_FETCHING, T3_ASSESSING, READY_TO_FINALIZE and FINALIZED, plus FAILED/CANCELLED/EXPIRED operational terminals. T1_COMPUTING is explicit for observability although it needs no extra SQL. Advances use optimistic locking and idempotent obligation IDs; repeated calls cannot enqueue duplicate fetches or finalize conflicting packets.

| Tier | Required behavior |
| --- | --- |
| T0 | Fetch complete baseline/incident TOTAL base measures; verify same scope/surface/formula and coverage. Missing data -> inconclusive gate. Zero movement -> rejected movement premise with stated scope, not a universal causal verdict. |
| T1 | Compute approved decomposition levels from T0 measures with zero extra warehouse queries. Undefined root blocks downstream causal narrative. |
| T2 | Fetch complete dimension breakdowns and full daily coverage spanning both periods. Perform additive or supported ratio localization, period checks and temporal evaluators. |
| T3 | Deduplicate required lookup/owner evidence; fetch opening state plus history; compute complete state/set diffs and declarative constraints. |
| Finalize | Validate all facts, evidence relevance, completeness, verdicts, status and packet schema in server code; store immutable packet and direct-return it. |

### T2 localization and temporal analysis

For additive metrics use segment delta. For ratios use the reference's symmetric rate/mix allocation over segment weights and rates: within_s = ((w0+w1)/2)*(r1-r0), mix_s = (w1-w0)*((r0+r1)/2-(Y0+Y1)/2). It requires complete, comparable partitions and valid denominator semantics. Entering/exiting segments need an explicit versioned counterfactual rule and fixture proof of conservation; until qualified, report unsupported/inconclusive instead of assigning an invented missing rate.

Fold ranks beyond 100 into OTHER only after computing/reconciling the complete segment population; do not fetch top 100 then pretend the remainder is known. Up to 20 owner movers may prioritize T3, but disclose that narrowed investigation coverage. Dimensions overlap with each other: contributions across different breakdown dimensions must not be added together.

DAILY_SERIES requires at least 10 positive-weight days and at least 3 per side. Evaluate constant/trend/step models and the reference BIC improvement threshold of 6.0 with slack 2.0, under a documented statistical model. Weight meaning, residual/noise assumption, candidate break range, zero-residual handling and slack units must be fixed in evaluator tests before this check ships. Thresholds are configurable/versioned heuristics, not causal proof. PERIOD_COMPARABILITY checks duration, weekday composition, timezone, missingness and source coverage; fail/limit claims for incomparable periods.

### T3 temporal rules

Use one canonical instant convention: opening is state at t0; subsequent changes are (t0,t1]. Date-oriented API windows use explicit workspace timezone and convert to documented half-open timestamp intervals before recipe generation. Do not mix conventions or double-count boundary events.

| Mode | Opening | Subsequent history and completeness |
| --- | --- | --- |
| CDC_VERSION_LOG | Latest valid_from <= t0 with deterministic tie-breakers | All later versions through t1; duplicate/reordered events handled by approved keys |
| SCD_TYPE_2 | valid_from <= t0 and valid_to > t0 or null | Changes entering (t0,t1], with expired/deleted/closed states reconstructed; validate overlaps/gaps |
| PERIODIC_SNAPSHOT | Latest approved snapshot at/before opening | Ordered complete snapshots through window; missing snapshots are coverage gaps, not unchanged state |
| APPEND_EVENT_LOG | Fold approved prior events to opening value | Ordered changes through t1, with tombstones/removals and late-event watermark semantics |

A snapshot on the same calendar date may occur after the requested instant; use actual observation time, not DATE(t0) alone. Complete set diffs use entity plus set keys, and emit ADDED/REMOVED/MODIFIED only with adequate opening/history coverage. Tag changes before/at/after a qualified break window; proximity supports association, not causation. CEILING_RATIO, FLOOR_DEPLETION and SLA_BREACH use typed units and approved constraint definitions.

AssessmentRules downgrades SUPPORTED without owned relevant evidence, NOT_TESTABLE without an actual capability gap, and T3 REJECTED without complete opening/history to INCONCLUSIVE. Valid refs alone never prove a causal claim. Store proposed and effective verdict plus reason; rca_finalize cannot be bypassed by prose rendering.

## 13 Consistency, quotas and failure recovery

Transactions remain short; no network/LLM/warehouse call holds a PostgreSQL catalog publication lock. Jobs and domain changes commit together. At-least-once delivery requires leases, deduplication and idempotent publication/execution registration. After an uncertain engine response, reconcile its handle before retrying; do not blindly run the same expensive query again.

Reserve concurrency/scan/token budgets atomically per workspace/customer and operation; reconcile estimates with measured usage and expired leases. Cache only immutable snapshots under workspace/revision plus any access scope; active pointers/permissions require invalidation or live checks. Replica-local LRU is an optimization, never state authority. Stateful tool obligations, evidence and investigations remain PostgreSQL-backed.

On revocation, stop subsequent calls and delivery, attempt cancellation, and audit races. Already sent provider context cannot be retracted. Schema drift can invalidate a pinned investigation's executable bindings; fail/limit rather than silently repin and compare different definitions. A snapshot pins semantics, not frozen warehouse data: record source asOf/watermarks and require comparability checks where repeated fetches can observe changes.

## 14 API and administration surface

REST resources cover workspaces/customer memberships, connection and provider policies, discovery runs, catalog documents/reviews/builds/snapshots, upload/index versions, conversations/turns, query artifacts, evidence exports, investigations and feedback. Use opaque IDs, optimistic concurrency, idempotent mutations and scoped pagination. Server-generated request/scope IDs bind MCP activity.

Admin API or authorized Git CI publishes catalog documents. CLI support can call that same API later; do not build three independent authoring backends. SSE emits typed progress/status events; validated packets are the final payload. No arbitrary partial model token stream bypasses result policy. UI selection remains deferred.

## 15 Reviewed implementation phases

Immediate implementation follows R0–R6 in the remediation patch to finish P1–P3. P4 follows the qualified PostgreSQL slice independently of P5/P6.

| Phase | Engineering deliverables | Required gates |
| --- | --- | --- |
| P1 Foundation | Two-axis RLS/auth, flags, providers, typed governance calls, PostgreSQL discovery/validation adapter, jobs | Scope/credential isolation, provider restrictions, bounded operations |
| P2 Discovery and context | Source sync, descriptions/proposals, uploads, scoped document/source compiler, snapshots and RAG | Accepted small assertions work without metric/RCA setup; drafts cannot authorize execution |
| P3 Generator release | QueryContracts, native query/parameters, per-check reports, clarification and optional engine inspection | Usable API with execution disabled; contract/ownership and 60-case question baseline |
| P4 Core expansion | BigQuery/Databricks and MongoDB/Cypher native contract adapters; graph projection as independent track | Per-target semantics, policy checks and same-knowledge RAG/graph parity |
| P5 Governed QA | Execution/FetchContracts, evidence, metric/entity/record workflows, temporal recipes, MCP, observations/exports | Reference isolation/compiler/column/temporal/replica suites for enabled workflows; DuckDB fixtures here |
| P6 RCA | T0/T1 then T2/T3, formulas/localizers/playbooks, assessment gates and final packets | Math, completeness, verdict and all eight suites for full declared reference parity |
| P7 Readiness and further adapters | Recovery/load/deletion and production qualification; optional Snowflake/Trino/search adapters | Scoped operational and native-engine gates; hosting remains deferred |

P4 target adapters and graph mode are independent of P5/P6. P5 can begin after P3; P6 requires its evidence and temporal capabilities. Do not treat the reference's broader suite as a blocker for an unrelated generator adapter. Do not defer security/quotas until P7. No production deployment selection follows from this schedule.

## 16 Verification plan

For the core, test scoped retrieval/artifact ownership, source and parameter binding, supported operator/grain semantics, schema drift, feature restrictions and no accidental execution. For the analytical extension implement all eight PRD/reference suites: cross-customer SQL escape; workspace/IDOR; onboarding/compiler; column policy; math reconciliation; four-mode temporal equivalence; verdict downgrades; and two-process stateless compute. Add property/boundary cases for aliases/outer joins, negative and zero factors, zero rows, stale watermarks, partial pages, replay, evidence expiry and concurrent RCA advancement.

Use PostgreSQL RLS/core fixtures initially and add DuckDB with P5, then native-engine tests for every enabled dialect. Fixture tests may execute before customer execution flags are enabled. Compare RAG/graph on identical approved knowledge. Keep at least 60 question-level cases and held-out subsets; preserve security/conservation gates and the PRD's 90% answer/clarify targets. Test synthetic catalogs from more than one domain and verify no runtime constants encode fixture metric/entity names.

## 17 Qualification decisions still open

- Qualification of the repository-pinned Spring Boot 4.2.0 / Spring AI 2.1.0 and driver/parser behavior, plus authenticated MCP, SSE and direct-return contracts when enabled; Java 21 remains the language baseline; qualify the existing PG17 local fixture first and retain PG18/PG16+ as separate compatibility targets. Qualify pooled forced RLS for the generator; qualify `returnDirect`/streaming before analytical integration enablement.
- Native dialect parser coverage, supported TVF/array/temporal shapes, dry-run/cost/cancellation capabilities. Unsupported operations stay disabled.
- Final evidence/contract TTLs, byte limits, RCA deadlines and per-engine quota values before activation; new starting TTLs are specified in PRD Section 7.
- Embedding model/dimension, route model IDs, parser/extraction ceilings, schema JSON definitions and packet/tool schema versions.
- Ratio entry/exit allocation and daily-series statistical specification before T2 qualification; completeness/watermark semantics before each temporal source ships.
- Shared-credential authorization and column transform/key management per workspace; no default unmasked or cross-tenant access.
- Neo4j edition/isolation and MongoDB/Cypher capability matrices in later phases.
- Production cloud/region/runtime, secrets/object storage, identity hosting, RPO/RTO, audit retention and production network access remain deferred.

## 18 Reference adoption and corrections

| Reference area | Treatment in version 2.1 |
| --- | --- |
| Eight invariants and five modules | Adopt governance now and analytical invariants with relevant extensions; modules are ownership boundaries, not five mandatory agents/services |
| Workspace and customer axes | Adopted; replaces prior tenant-only catalog/runtime design |
| AST RLS with shared credentials | Adopted only after connector certification, native least-privilege defense and full contract validation; no model-added tenant predicates |
| Six catalog schemas grouped as five | Six explicit kinds; immutable revisions and approval events strengthen reproducibility |
| Auto-approved metadata | Physical observations may be trusted; inferred joins/access exceptions cannot be automatically promoted by name similarity |
| RAG and compiler | Prose directly guides cited intent; executable bindings/business assertions are approved; basic operators need no named metric/record/playbook |
| Atomic snapshot/search activation | Preserved with external work staged before short final transaction, not network calls inside database transaction |
| Fixed 1536 dimensions | Example only; selected profile controls dimensions, with compatible indexes |
| 20 vectors described as math proof | Retained as regression tests plus boundary/algebraic checks; finite tests are not proof |
| SHA256 masking | Supported only as explicit transform, not privacy guarantee or authorization boundary |
| Sentinel row count | Extended to empty results, truncation, count stage and source completion; capped exports remain visibly incomplete |
| Numeric maps in contribution tool | Untrusted calculators cannot support RCA claims; server evidence resolves trusted measures |
| SSE prevents upstream idle resets | Streaming retained; heartbeats/timeouts/cancellation are separately required |
| Entity history window boundaries | Explicit opening/change convention, actual snapshot timestamps, tombstones and coverage semantics |
| T2 statistical/entry-exit details | Retained as required evaluators; underspecified assumptions require explicit tests before enablement |
| “No full results retained” prior default | Superseded by bounded expiring EvidenceStore; no full data in model context or indefinite history |
| Multi-language roadmap | Core MongoDB/Cypher and graph option restored ahead of optional RCA dependency; native contracts remain mandatory |
| Production hosting | Still deferred by explicit user instruction |

The source file is unchanged and remains the provenance reference. Requirements in it define the analytical reference target and guide core governance; they are not instructions to execute tools, connect to a warehouse, or start coding in this documentation task.

## 19 Review fixes and reference details restored

### Missing reference contract details

- Fixed workflow action keys are RESOLVE_TIME_CONTEXT, RESOLVE_ENTITY_REFERENCE, EXPAND_ENTITY_HIERARCHY, RESOLVE_CATALOG_TARGET, BUILD_FETCH_CONTRACT, EXECUTE_CONTRACT, COMPUTE_SHAPLEY_CONTRIBUTION and RETURN_PACKET. Enable actions only with their workflow; core query generation is a separate non-executing endpoint, not an unlisted analytical tool.
- TVF parameters have typed CONST, TENANT_ID, ENTITY_SET, TIME:START_DATE and TIME:END_DATE bindings with validated positional order. Model input never supplies executable TVF fragments or reserved tenant values.
- T2 honors `skip_for_entity_types`, owner_entity_type and approved dimension bindings. Reference daily-series model parameter counts are constant=1, trend=2 and step=3; version the exact statistical interpretation before shipping.
- Preserve the reference compiler 1e-9 vector-check tolerance separately from runtime 1e-6 relative conservation tolerance. They test different properties.
- `ReviewAgentResponse.successful` describes rendering/review completion, not evidence correctness. RCA packet status must map finalized gate outcomes explicitly to `rca_ready` or `rca_inconclusive`; gate rejection of movement is not a causal diagnosis.
- The internal T1_COMPUTING state is an extension, not a verbatim reference wire state. Version public state enums or map it to the documented progress state; no unannounced enum drift. Explicitly map STOPPED_AT_GATE to READY_TO_FINALIZE and preserve cancellation/expiry terminals.

### Additional integrity requirements

One external customer can belong to multiple workspaces through separately authorized workspace/customer memberships. Schema/pool/cache keys include both axes where data or policy differ. For customer-owned destinations with different physical schemas, the workspace `CatalogSnapshot` defines canonical logical sources while each customer's verified `customer_connection_bindings` (WT) maps those sources to physical table/schema overrides and subset availability, included in query context/cache keys; a shared workspace snapshot cannot assert that every customer has identical tables. Incompatible custom customer tables that do not map to workspace logical sources require customer-scoped (`WT`) catalog overrides rather than promoting private schema to `W` scope. Dedicated credential scopes do not automatically authorize schema promotion to other customers.

Per-connector native schema versions are part of qualification. A snapshot's single active pointer does not mean a workspace has only one warehouse: connection-specific binding verification and per-capability validity permit query-only or other-connection generation when an unrelated binding cannot execute. Publishing rejects invalid included bindings; do not silently omit an intended definition. Build a deliberately narrower approved revision if needed.

Recompute aggregate safety at query planning: approved metadata is not proof of actual uniqueness. Declared/enforced/profiled status remains visible. Protect column policy recursively; FILTER_ONLY defaults to approved server predicates only, even when a user asks to group or sort by that field. Template parameters cannot bind identifiers/operators.

Preview rows are delivered from EvidenceStore only after current checks and expire with it. Persist references rather than duplicated packet previews; stripping result pages alone must not leave a second copy in conversation/history. Formatted numerical facts retained after evidence expiry are historical outputs, not fresh verified observations.

### Changes to v2.0 scope

The main correction is generator-first sequencing. Full QA/RCA remains planned and feature-gated, with all reference suites retained. MCP/SSE, five-role orchestration, DuckDB, temporal recipes and RCA tables no longer block core generation. QueryContract makes query-only behavior concrete; optional graph context and the originally named targets regain independent delivery tracks. Production hosting remains deferred and no implementation begins in this revision.

## 20 PostgreSQL remediation architecture

### 20.1 Generation path and authority

The required path is: verified request context -> current authorization and feature policy -> resolved destination/binding context -> pinned approved catalog plus current validity -> authorized retrieval/context manifest -> explicit model route -> structured intent -> validated relational plan -> SQL artifact -> optional authorized typed EXPLAIN -> deterministic response.

Use one bounded generation application service for REST and any enabled MCP/agent adapter. Typed compile requests bypass the model but pass the same authorization/compiler checks. No raw LLM SQL enters the executor. Execution, evidence and RCA remain separate disabled capabilities during this release.

An immutable ResolvedConnectionContext carries workspace/tenant/principal, operation, connection identity, current policy revision and approved object bindings. Obtain a credential-versioned destination handle lazily only for DISCOVER/INSPECT; query-only generation must not require warehouse reachability or secret access. AuthorizationService checks live membership/status, operation/object/document grants, row claims and PII resource permissions. Scope values remain server-owned. A missing or revoked mapping fails closed for GENERATE/INSPECT; DISCOVER instead uses its explicitly granted object scope to create observations before mappings exist; a canonical physical name is usable only through an explicit verified binding.

The application datasource is used only for scoped application persistence. DestinationConnectionResolver and WarehouseConnectionRegistry supply isolated warehouse connections keyed by both scope axes, connection and credential version. Resolve customer secret references without shared fallback; retire pools on rotation/revocation. Apply endpoint/TLS/driver restrictions, bounded connection establishment, read-only metadata/EXPLAIN privileges and statement cancellation. Never pass secret values to models or persist them in artifacts.

### 20.2 Relational plan and inspection

Compile explicit source instances, oriented join edges, typed expressions and scan-local security predicates. Evaluate cardinality in traversal direction and track the grain of each measure, including measures originating on a joined dimension. Reject duplicate/cyclic/ambiguous paths unless explicitly supported. Preserve LEFT JOIN null semantics by filtering scans or appropriately scoped join inputs, not nullable-side predicates in the final WHERE.

Validate aggregate argument types, grouping, aliases, null semantics, operator compatibility and parameter values before rendering. Mandatory predicates become bounded typed expressions; any retained fragment parser must reject unsupported functions, external scans or unbound fields. FILTER_ONLY is server-predicate-only. Apply column policy in joins, filters, grouping, ordering and output without treating hashes as anonymization.

EXPLAIN uses the actual authorized destination and typed parameters, never regex substitution with NULL. It is non-executing, separately granted, bounded and cancellable. Artifact structural readiness and inspection outcome remain separate; a known invalid-query inspection returns validation failure rather than READY; timeout/unavailability and denied inspection have distinct explicit outcomes. None authorizes execution. Generated SQL itself retains mandatory security bindings even in query-only mode.

### 20.3 Catalog and context consistency

Separate draft head and approved head; include connection-qualified physical source identities. Freeze the publication manifest, then compare expected revisions/validity in the short activation transaction. A concurrent change rejects stale activation. Runtime pins a catalog and context manifest per request but rechecks current revocation before inspection/delivery. Changed types, keys and dropped objects invalidate dependent bindings as well as dropped fields.

Relationship provenance records declared/enforced/unverified/inferred status, composite keys, direction and evidence. Review does not prove uniqueness; aggregation requires qualified grain/cardinality. Description channels retain native, human and AI-draft values independently. Candidate metadata from customer-private schemas remains WT-scoped or is explicitly sanitized before W publication.

Retrieve under current document/object grants before ranking. Hydrate typed fields, accepted relationship IDs and required policy dependencies after retrieval; snippets alone are not a schema contract. Record catalog revision, document/chunk versions, binding version, policy revision and retrieval/profile versions in the context manifest. Missing mandatory context produces clarification rather than prompt truncation.

### 20.4 Persistence changes to design before implementation

Use additive sequential migrations after existing V4; do not allocate final migration numbers until the implementation batch is assembled. All new W/WT tables use FORCE RLS and scope-qualified FKs.

| Existing area | Required schema evolution / constraint |
| --- | --- |
| Catalog documents and versions | Separate approved revision pointer; guarded draft/approval updates; preserve review events and historical versions |
| Source observations/bindings | Connection-qualified physical identity; binding version, verified coverage/subset, validity and credential-independent fingerprint; scope-private overrides where required |
| Relationship proposals | Ordered composite key pairs, traversal cardinality, constraint enforcement/provenance, evidence refs and immutable reviewed revisions |
| Column annotations | Native/human/AI channels, source/field version, context/model/prompt refs, unknowns and approval lifecycle |
| Query contracts/artifacts | Persist status/reason, resolved interpretation, binding/policy/operator versions, context manifest and hashes; scope-qualified snapshot/source references |
| Grants and provider routes | Current status/revision, explicit DISCOVER alongside existing operation grants, typed source claim bindings, explicit fallback reference/version and activation validation |
| Documents/indexes | Real original storage references, extraction/index status, embedding profile/version/dimension compatibility and grant-aware retrieval |
| Jobs/quotas/audit | Implement the existing tables for bounded ingestion/indexing and request accounting; idempotent jobs/reservations and scoped audit writes, without a new broker |

Backfill only derivable identities and pointers. Ambiguous historical mappings remain invalid until reviewed; never synthesize approval or permissive grants. Validate existing data before adding constraints and record migration outcomes. No destructive reset is assumed.

### 20.5 Provider boundary and extension containment

R5a delivers the shared LlmRouteResolver before R4 model calls; R5b integrates generation. The resolver serves generation and drafting/embedding tasks, intersects workspace/customer/provider policy and enforces explicit fallback, route versions, bounded attempts, shared deadlines and usage reservations. Active-policy changes cannot remain indefinitely hidden behind replica-local caches. Provider credentials/endpoints must actually govern client construction; unavailable configured models fail closed.

Deterministic rendering owns SQL, checks and citations. Optional explanation cannot add verified numerical facts. Before P5 is enabled, execution must load owned FetchContracts, verify expiry/hash/current policy and stream bounded evidence; egress DENY must remove the packet and REDACT must alter delivered fields. Evidence authorization/expiry also apply to copies in turn/history storage. These are extension release gates, not reasons to add agents to the generator.

## 21 Reviewed boundary details and scope reductions

### Identity, onboarding and private bindings

Resolve the verified issuer/subject tuple to principals.principal_id; validate audience and expiry and current membership rather than equating JWT sub with an application ID. Test this with different subject/principal values. Add DISCOVER to the grant schema with no implicit backfill grants. Role-scoped authoring APIs must support draft read/write, policy assignment, exact-revision review, proposal acceptance/rejection, publication errors and tenant document/grant/binding administration. Use optimistic conflicts for stale review writes. A documented local bootstrap may seed directory/identity data; ongoing onboarding must not require direct SQL edits.

Keep approved logical source definitions and their hashes W-scoped. Private destination observations and table/schema mappings are WT-scoped; pin their versions in WT query context/artifacts, not in a shared catalog manifest. For this slice require compatible logical fields; incompatible custom logical schemas use separate authorized workspaces. General WT logical-overlay merging remains future work, while private physical metadata isolation is mandatory now.

Partial metadata coverage or missing discovery permissions cannot prove an object was dropped. Invalidate based on an authoritative successful observation of the relevant scope. Newly discovered fields are not queryable without explicit policy review or an existing narrowly approved import policy. Metadata auto-approval must not silently manufacture PUBLIC authorization.

### Row claims, lookup joins and views

Extend RlsPolicySpec with typed claim-to-field bindings. Missing/empty required claims deny access; values within a claim use IN/OR, required claim dimensions combine with AND. Compose those constraints outside user OR expressions. Reject a customer workflow that disables tenant filtering through customerRlsRequired=false; reviewed EXEMPT_PUBLIC_DIM remains the bounded exception.

The first JOIN_LOOKUP implementation is one hop to a qualified DIRECT_COLUMN source. Require globally unique keys or sufficient composite correlation to distinguish tenant-local identifiers on the source and lookup sides. A filtered lookup IN query alone is not isolation when two tenants share a local key. Apply mandatory/claim policies to lookup scans and reject unsupported deeper chains/cycles. Require explicit qualified uniqueness before approving aggregation; no name similarity or profile sample is proof.

Represent identifiers as components with native case; do not split quoted names on dots or resolve case-distinct fields by equalsIgnoreCase. Table/view discovery is broader than queryability. Admit only qualified row-preserving views whose tenant/claim semantics are enforceable; opaque views or preaggregated cross-tenant rows remain authoring-only. A generic view analyzer is unnecessary for this slice.

### Bounded runtime and clear outcomes

GENERATE authorizes stored bindings without obtaining a warehouse datasource/credential. DISCOVER can run before a binding exists. INSPECT requires approved bindings, credentials and its own grant; never silently inspect a different destination. An unavailable warehouse does not revoke a valid generation binding, but explicit revocation does.

Define response status/schema updates in R0: supported structure without requested inspection is READY/NOT_PERFORMED; a known invalid-query inspection is validation failure; requested unauthorized inspection is denied; timeout/unavailability is explicit. Persist and return the same result. Do not leak source names, SQL or parameter values on access failures; sanitize driver/provider diagnostics. Artifact retrieval, if exposed, uses current owner/resource grants.

Use at most two total intent-generation calls, including any retry, repair or fallback, inside the 60-second deadline. Separate bounded draft/index work from interactive generation. Chat routing and embedding routing share policy but have distinct capability registries; a single approved embedding implementation is enough. Exact scoped pgvector search is sufficient initially, with no ANN tuning or generic embedding migration framework.

Run deterministic integration/CI without paid provider calls. Release qualification uses explicitly configured providers and synthetic data, records actual model/route/prompt versions and is refreshed on relevant changes. Disable unqualified providers rather than silently falling back. Required tests must fail, not skip, if PostgreSQL infrastructure is unavailable.

R0 disables multi-agent/SSE, conversations and the MCP profile as well as execution/evidence/RCA; do not leave calculator or compile tools exposed through an unqualified transport. E1–E5 govern later re-enablement. Existing PostgreSQL jobs/quotas suffice for work that needs them; do not add generic scheduling, scan-credit billing or multi-replica agent infrastructure to the generator release.

### Migration design additions from review

Add WT equivalents for customer-owned sync runs/observations (for example tenant_schema_sync_runs and tenant_schema_observations) with non-null tenant_id, scoped FKs and FORCE RLS. Existing W observation tables remain for explicitly shared imports; do not add nullable tenant IDs as a shortcut. Customer physical bindings continue to reference connection-qualified observations without exposing private identifiers through W indexes. Backfill existing W observations only when ownership is known; otherwise quarantine for review rather than guessing ownership.

Extend the connection_grants operation constraint with DISCOVER; represent resource-level unmasked entitlement explicitly in the chosen grant/policy record and test its intersection with tenant PII tier. Typed claim bindings and composite key metadata can remain validated versioned JSON fields in catalog specs; they do not need a new relational policy engine. Draft/approved heads, artifact outcome/schema version and live validity are separate state concerns and must not be collapsed into a single active boolean.
