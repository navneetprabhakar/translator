# PostgreSQL Vertical Slice Remediation Patch

Patch version: 2.1.1

Date: 7 December 2026

Owner: Navneet Prabhakar

Status: Implementation in progress. Gates remain open until all associated criteria pass.

Review revision: 1 (7 December 2026); versioned filename retained for existing links

Applies to: [PRD 2.1.1](PRD.md), [Architecture 2.1.1](ARCHITECTURE.md), [Java Component Blueprint 1.0.1](JAVA_COMPONENT_BLUEPRINT.md)

## 1. Decision, authority and scope

Finish a trustworthy generation-only PostgreSQL journey before expanding agents, execution or RCA. The journey is: authorized destination selection -> object discovery -> reviewed relationships/descriptions -> business-context ingestion -> grounded structured intent -> correct parameterized SQL -> optional separately authorized EXPLAIN.

This is a separate patch specification and implementation action plan, not a source-code diff. It updates delivery order and acceptance without discarding the original multi-language/RAG/graph product. It governs immediate release scope where older phase descriptions are broader. PRD defines product behavior; Architecture defines technical invariants; Blueprint maps Java responsibilities; this patch owns the detailed remediation checklist and gates. Keep the four documents aligned as changes are implemented.

Checkboxes track acceptance. Production deployment remains out of scope. Production cloud, region, topology, secrets service, object store and IdP hosting remain deferred.

### Implementation sequence for 13 December 2026

This work queue follows the release gates below. Steps 1–3 have local G1 and G2 evidence below.

| Order | Work | Dependency and acceptance |
|---|---|---|
| 1 | Protect measure grain, bind grouping to projected expressions and centralize compiler failure handling | Run the PostgreSQL 17 fixture with repeated orders, overlapping tenant keys and an alias that shadows an input. Reject unsafe aggregates and invalid grouping without returning SQL. |
| 2 | Finish R1 destination checks and consolidate connector resolution | Exercise the production resolver from integration tests. Verify explicit shared and dedicated mappings, missing bindings, disabled profiles and rotation before removing direct constructors. |
| 3 | Complete remaining R2 type, predicate and lookup rules | Use the R1 fixtures for G2. Check parameter types, composite keys, nullable joins and policy outcomes against actual results. |
| 4 | Consolidate test setup and repeated hashing, then simplify document ingestion | Preserve separate databases per suite, independent W and WT transactions and existing hash formats. Compare Java line counts and run all suites with zero skips. |
| 5 | Continue the R3–R6 catalog, retrieval and evaluation gates | Follow the dependency table below, including R5a before R4. Keep agent expansion and additional dialects deferred. |

### Included in the first release

- Java 21, Spring Boot/Web MVC, Spring AI, Maven, JdbcClient, Flyway and application PostgreSQL with forced RLS.
- Retain current repository Spring Boot 4.2.0 / Spring AI 2.1.0 pins during remediation; qualify required behavior rather than combining remediation with framework upgrades.
- Application PostgreSQL and warehouse PostgreSQL are separate connection concerns. Existing local fixtures use PostgreSQL 17; the broader PG16+ portability / PG18 intended local baseline is not a tested compatibility claim. Record the actual tested version; do not make a database-version upgrade a prerequisite for fixing the slice.
- Customer-owned destination credentials, current authorization, connection/object bindings and feature flags.
- Table/view metadata discovery and relational-index ownership resolution; declared composite FKs; reviewed inferred relationship candidates; provenance-backed column descriptions.
- TXT/Markdown originals and business definitions, authorized exact/lexical/vector retrieval, one approved embedding profile and explicit lexical-only mode.
- Projection, supported typed comparisons, null checks, IN, AND/OR, accepted equijoins, grouping, COUNT/SUM/MIN/MAX/AVG, ordering and limit.
- Typed query artifacts, resolved interpretation, citations, current policy/binding versions and per-check outcomes; optional EXPLAIN without result execution.
- OpenAI and Anthropic generation qualification through explicit routes and policy-permitted fallback.

### Deferred, not removed

- CSV dictionaries, DOCX and text-PDF extraction, dbt import, richer profiling, scheduling integrations, TVFs and complex type/operator coverage beyond the qualified matrix.
- P4: BigQuery/Databricks, MongoDB/Cypher native contracts and optional graph context. Begin after the PostgreSQL release gate, independently of RCA.
- P5: warehouse execution, evidence delivery/export, metrics/entities/records, analytical MCP and multi-agent orchestration. Existing fixture utilities may remain internal.
- P6: persistent T0–T3 RCA, temporal histories, playbooks and verdict gating.
- No arbitrary SQL execution, write queries, federation, workflow-builder product, new broker, Redis requirement or mandatory microservice split.

## 2. Audit baseline and evidence

The audit read all 79 authored repository files (11,650 lines), including dirty/untracked work, plus the generalized reference. Generated build output and Git internals were excluded from that file count. This is a baseline snapshot, not a count expected to remain unchanged after documentation updates.

- `mvn test-compile` and `mvn test` succeeded: 33 tests passed, 6 PostgreSQL integration tests skipped because Docker was unavailable. No claim of verified live PostgreSQL isolation follows from that run.
- Temporary compiler/DuckDB probes reproduced: LEFT JOIN dropping an unmatched order (2 instead of 3); reversed MANY_TO_ONE aggregation returning 200 instead of 100 with GRAIN_SAFETY=PASS; invalid ungrouped aggregation returned READY; empty result losing column metadata.
- Static tracing found application-datasource warehouse access, unused grants/credentials, discarded JWT row claims, unsafe provider fallback, incomplete live validity enforcement, ineffective egress DENY/REDACT, and execution that does not reload its stored FetchContract.
- P1–P3 are partial; P4 is absent; P5 has components; P6 has deterministic math but no RCA pipeline. No complete phase exit gate was demonstrated.

Retain typed compilation, scoped JDBC transactions, separate W/WT knowledge storage, snapshot publication and pure Java math. The remediation fixes their boundaries and behavior rather than replacing the stack.

## 3. Priorities, dependencies and completion rules

Priority P0 denotes a correctness/security blocker for the slice, P1 a required product capability, and P2 deferred extension work. These priorities are distinct from the original P1–P7 phase identifiers. R0–R6 are work-package IDs; G0–G6 are acceptance gates.

| Package | Priority | Dependencies | Deliverable | Gate |
| --- | --- | --- | --- | --- |
| R0 | P0 | None | Scope containment and regression baseline | G0 |
| R1 | P0 | R0 | Authorized destination resolution | G1 |
| R2 | P0 | R0; R1 for native inspection | Correct relational plan/compiler | G2 |
| R3 | P0 | R1; integrate compiler contract from R2 | Catalog identity, publication and validity | G3 |
| R5a | P0 | R0, R1 | Shared provider-policy foundation (R5.2, R5.3, R5.5, R5.7) | G5a |
| R4 | P1 | R3, G5a for model/embedding calls | Object onboarding, descriptions and contextual retrieval | G4 |
| R5b | P1 | R2, R4, G5a | Generation integration (R5.1, R5.4, R5.6) | G5 |
| R6 | P0 | R1–R5 | Full journey qualification | G6 |
| E1–E5 | P2 | G6 and owning extension dependencies | Safe re-enablement of analytical features | GE |

R1 and compiler-local R2 changes can proceed independently after R0. Implement and qualify R5a before R4 makes drafting/embedding calls; R5b integrates the completed context/compiler. R3 lifecycle work does not wait for all compiler operators. R1/G1 validates authorization and destination selection with fixture bindings; generated row-claim/grain correctness is G2 and integrated validity is G3/G6. No gate depends on a later gate to establish its own fixtures. No calendar or effort estimate is implied. Batch related implementation, documentation and tests into the fewest practical review/CI units; do not trigger CI per checklist item.

A gate passes only with recorded test evidence, all mandatory cases passing and no unresolved blocker in its scope. G0 is a containment/baseline gate: reproducing a failing regression is evidence there, not a requirement that downstream defects are already fixed. Those regressions must pass by their owning G1–G5 gate and G6. A database table, enum, mocked test or documented design alone cannot close an item. Checked items have supporting implementation and test evidence.

## 4. R0 — Establish the release boundary

### Implementation checklist

- [x] R0.1 Record supported PostgreSQL operations/types and explicit unsupported outcomes; keep generation independent from execution/evidence/RCA.
- [x] R0.2 Add server capability gates for incomplete execution, evidence reads/exports and RCA across REST, MCP and internal dispatch. For this slice disable the existing multi-agent turns/SSE, conversation/evidence routes and MCP server profile by default, including calculator tools; keep core REST generation. Verify direct service execution/RCA gates too. Conditional registration or pre-dispatch denial must occur before side effects; do not rely on UI hiding or prompts. Full egress/MCP repair is not a G0 prerequisite.
- [x] R0.3 Add regression fixtures for LEFT JOIN null preservation, reverse fan-out, invalid grouping, row claims, destination selection and containment of the unsafe egress path; defer internal egress repair tests to E1.
- [x] R0.4 Add a required integration profile/CI command that fails on missing infrastructure or skipped mandatory suites; preserve optional local unit-only feedback.
- [x] R0.5 Define reproducible local bootstrap for identities, tenants, grants, feature definitions, destination credentials and catalog fixtures. Seed no permissive customer grants by accident.

### G0 acceptance

1. Core REST starts with analytical beans/transports disabled; a preapproved fixture can return a typed artifact without invoking analytical services. Full tenant onboarding is G6, not G0.
2. Direct REST/MCP attempts cannot activate gated execution/evidence/RCA.
3. Record reproducible failures for the audited defects and assign their owning gates. Do not require those failures to pass to close G0; no expected-failure exemption survives into G6.
4. Required integration verification fails if Docker/PostgreSQL prerequisites are absent. Documentation distinguishes optional developer checks from the release command.

### G0 evidence, 14 December 2026

The [supported operations and types](../README.md#postgresql-generation-scope) define the generator boundary. The [fresh bootstrap](../README.md#required-postgresql-verification) provisions scoped identities, two destination readers, features and an empty grant set. The signed journey grants only the named objects and logical sources, reviews and binds them, then compiles a READY artifact without inspection or model use.

| Original failure or risk | Regression and owning gate |
| --- | --- |
| Wrong destination or implicit fallback | G1 P2P3PostgresIntegrationTest verifies selected warehouse, tightening and rotation. |
| LEFT JOIN drops unmatched rows or row claims leak through OR | G2 G2PostgresIntegrationTest checks native results with nullable composite keys and scoped disjunctions. |
| Reversed fan-out duplicates measures or grouping misses projected dimensions | G2 PostgresQueryCompilerTest rejects unsafe reverse paths and invalid groups before rendering. |
| Unreviewed packets could escape through agent or evidence paths | G0 G6JourneyIntegrationTest checks absent dispatch beans, signed HTTP 404 responses for agent, SSE, history, evidence and MCP, and zero analytical side effects. E1 still owns egress repair. |
| Direct calls before capability checks | G0 P5AgentPostgresIntegrationTest exercises disabled fetch, execution, storage, read and export. MultiAgentOrchestratorTest checks disabled RCA without evidence or artifact. G3CatalogIntegrationTest rejects a valid analytics route before transport. |

The [required verifier](../scripts/verify-postgres) exited with status 1 when Docker was stopped. With Docker running, 74 tests passed with zero failures, errors or skips. Replay matched 40 supported queries and 20 adverse outcomes. The default runtime is qualified for containment only. Experimental integrations remain outside release scope until their extension gates pass.

## 5. R1 — Resolve authorized destinations

Affected areas: SecurityContextResolver, gateway controllers, ConnectionProfileRepository, FeatureFlagService, PostgresReadOnlyConnector, QueryGenerationService and HybridRagService. Proposed responsibilities: AuthorizationService, ResolvedConnectionContext, DestinationConnectionResolver and WarehouseConnectionRegistry; combine classes where that is simpler.

### Implementation checklist

- [x] R1.1 Resolve principal_id by verified (issuer, subject), not by assuming JWT sub equals the application primary key; validate issuer/audience/expiry, membership/status and current policy revision. Preserve verified row claims; never accept scope from model arguments or request bodies.
- [x] R1.2 Enforce connection operation grants (GENERATE/INSPECT/EXECUTE/EXPORT), object restrictions, document grants and resource-level unmasked permission. Add a DISCOVER operation to the existing grant constraint/API; require it for metadata reads/sync, separate from GENERATE and INSPECT. Restrict catalog/grant administration to scoped administrator/steward roles; no generic policy engine is required.
- [x] R1.3 Resolve customer secret references into destination clients; never use the application JdbcClient for warehouse metadata or EXPLAIN. DISCOVER/INSPECT fail on missing/disabled credentials; no implicit workspace fallback. GENERATE resolves authorized metadata/bindings without opening a warehouse connection or resolving a warehouse secret. Warehouse unavailability does not block offline generation from a still-valid approved binding; explicit source/connection/grant revocation does.
- [x] R1.4 Key destination pools by workspace, tenant, connection and credential rotation version. Bound pool cardinality/concurrency and connection timeouts; close retired pools on rotation/revocation.
- [x] R1.5 Require verified source/subset mappings for GENERATE/INSPECT. DISCOVER on a new connection uses its credential and authorized object scope to create observations before bindings exist; it cannot generate or authorize queries from those observations. An explicitly verified canonical mapping is valid; absence of a mapping is not permission to use canonical names.
- [x] R1.6 Apply endpoint allowlists, TLS/driver-option constraints and least-privilege metadata/EXPLAIN permissions. Keep secret values outside logs, artifacts and model context.
- [x] R1.7 Intersect implementation capability, global/workspace/customer flags and principal permissions on every entry path. Permission tightening must not remain indefinitely hidden by local caches.
- [x] R1.8 Audit authorization decisions with scoped identifiers/revisions; implement applicable bounded request accounting using existing quota tables, not a second quota subsystem.

### G1 implementation evidence, 13 December 2026

The PostgreSQL 17 fixture passed `mvn clean test -B` with 52 tests and zero skips. The service started against a separate fresh database with V1 through V5. Health returned UP and unauthenticated context access returned 401. These checks qualify the destination authorization slice. They do not qualify production hosting, an external identity provider or analytical execution.

| Evidence | Coverage |
|---|---|
| `P2P3PostgresIntegrationTest` | Different issuer subject and principal ID, role intersection, policy and membership revocation, region lists, wrong audience and expiry. Two warehouse databases share a table name with different columns. A restricted reader tests discovery and plan inspection separately from application storage. |
| `P2P3PostgresIntegrationTest` and `RlsIsolationIntegrationTest` | Current binding and object scope, stale fingerprint, connection and feature disablement, two principals, tenant credentials, explicit shared opt-in, concurrent rotation, endpoint restrictions, document revocation, audit decisions, minute limit and pooled RLS. |
| `PostgresQueryCompilerTest` and `P5AgentPostgresIntegrationTest` | Explicit mappings including joins and lookup dependencies, source-specific unmasking, offline generation without credentials, execution and export denials followed by scoped grants. |
| Gateway and MCP tests | Controller role checks, cross-workspace rejection, JWT-only context and tool argument boundaries. |

V5 requires fresh observations for legacy bindings. The latest relevant sync must match the connection endpoint and stored fingerprint. The active binding remains an administrative assertion of the reviewed logical mapping. G3 adds binding compatibility, catalog publication and revocation checks. G2 applies explicitly bound region claims. Access accounting caps authorization checks at 600 per tenant per database minute. One request can invoke multiple checks. Provider token and warehouse usage accounting remain separate gates.

### G1 acceptance

- Two independent warehouse databases contain the same object name with different schemas; discovery and inspection always use the selected destination.
- Test two tenants with different credentials and two principals with different grants in the same tenant, plus cross-workspace attempts.
- Missing/revoked credentials, connections, mappings and memberships fail closed. Rotation changes the resolved client and invalidates old pool use.
- GENERATE-only principals cannot trigger EXPLAIN; discovery permissions are tested separately.
- Identity tests use a JWT subject different from principal_id and reject wrong audience/expiry. G1 preserves typed region claims and derives resource permissions; G2 verifies emitted predicates. UNMASKED tier alone never grants raw access. GENERATE succeeds against valid fixture bindings with the warehouse offline and without secret access; DISCOVER can bootstrap an authorized new connection without a binding.
- Database instrumentation confirms no warehouse query uses the application datasource. RLS tests use the non-superuser runtime role and pooled connection reuse.

## 6. R2 — Correct the relational compiler

Affected areas: PostgresQueryCompiler, QueryContractModels, PostgresWarehouseDialect, QueryGenerationService and PostgreSQL inspection.

### Implementation checklist

- [x] R2.1 Build an explicit relational plan with source instances, aliases, oriented joins, typed expressions and scan-local policy predicates before SQL rendering.
- [x] R2.2 Evaluate join cardinality in traversal direction and aggregate safety at the measure's source grain. Reject unqualified fan-out, ambiguous/disconnected paths and unsupported duplicate/cyclic/self-join patterns.
- [x] R2.3 Preserve outer-join semantics by filtering inputs or appropriately scoped ON expressions, not nullable-side predicates in the final WHERE. Initially permit only a validated one-hop JOIN_LOOKUP to a DIRECT_COLUMN source; reject cycles/deeper chains. Require composite correlation or a verified globally unique lookup key: filtering a lookup by tenant is insufficient when the same local ID exists in different tenants. Mandatory and claim predicates apply to lookup inputs too.
- [x] R2.4 Validate projection/grouping consistency, aggregate argument types, alias uniqueness, ordering, supported null behavior, IN arrays and logical-to-PostgreSQL parameter conversion.
- [x] R2.5 Support bounded AND/OR expression trees; compose security predicates outside user disjunctions. Bind values as data, never identifiers/operators.
- [x] R2.6 Enforce PUBLIC/FILTER_ONLY/MASKED/FORBIDDEN in every supported context. FILTER_ONLY is server-predicate-only; sensitive joins and aggregate/masking behavior require explicit compiled policy. Add typed claim-to-field bindings to source policy; missing/empty required claims deny access, values within a claim use OR/IN and distinct required claims combine with AND. Unknown required claim bindings fail closed. A customerRlsRequired=false flag cannot authorize an unfiltered tenant query; only reviewed public-dimension exemptions apply in this slice.
- [x] R2.7 Convert mandatory predicate fragments to a bounded validated expression form. Reject unbound fields, external scans, unapproved functions and unsupported syntax; do not implement an arbitrary SQL equivalence engine.
- [x] R2.8 Replace regex EXPLAIN parameter substitution with real typed binding against the resolved destination, with hard timeout/cancellation and no EXPLAIN ANALYZE.
- [x] R2.9 Persist truthful artifact status/reason, interpretation, context/binding/policy/operator versions and per-check outcomes. Use the outcome rules in Section 14: READY means supported structural validation passed with no known semantic/engine validation failure, never executed or execution-authorized. Persist failure status/reason, not empty SQL masquerading as success; do not report READY plus a known invalid-query inspection result.

### G2 acceptance

- LEFT JOIN retains all three orders including the unmatched row. Test mandatory and tenant predicates on both inputs.
- Reverse MANY_TO_ONE traversal cannot approve a customer total of 200 where the correct customer total is 100; either reject the unsafe plan or produce a separately proven safe plan.
- Also test dimension-origin measures on forward joins, composite keys, multi-hop direction, duplicate paths and null join keys.
- Invalid ungrouped aggregates and unsupported aggregate types fail before inspection. Compare supported queries with hand-authored expected result sets, not just SQL substrings.
- Test typed decimal/timestamp/boolean/array parameters and EQ/null semantics. Quotes and SQL-like text inside literals remain inert data.
- Attempts to filter/group/order/join on restricted fields fail according to policy. OR cannot widen mandatory scope. Test empty/missing required claims, composite tenant-local IDs in JOIN_LOOKUP, lookup mandatory predicates and attempts to disable tenant filtering via workspace policy.
- Masked queries with PostgreSQL casts survive typed EXPLAIN. INSPECT denial, timeout and engine errors have explicit outcomes; no result-producing SELECT is substituted for inspection.

### G2 implementation evidence, 13 December 2026

- `mvn clean test -B` on Java 21.0.10 and PostgreSQL 17.12 passed 60 tests with zero skips. `G2PostgresIntegrationTest` compares rows as a SELECT-only warehouse role. The composite LEFT join retains IDs 1, 2 and 3. The lookup returns only 1 and 6 despite overlapping tenant keys, a deleted parent and a user disjunction covering every row.
- Native tests exercise masked casts, decimal IN lists, booleans, offset timestamps, null tests, quoted data and cancellation under a table lock. `PostgresQueryCompilerTest` covers direction, repeated measures, rejected paths, restricted fields, policy grammar, missing policies and expression bounds.
- `P2P3PostgresIntegrationTest` verifies authorization, real EXPLAIN with reserved claims, disabled inspection, unsupported aggregates, failed planning and V6 outcomes through tenant-scoped JDBC. Successful contracts store structured intent. Failed contracts retain identifiers and checks without intent values. Pre-compile authorization refusals use the decision ledger.
- Qualification is limited to reviewed fixtures. Global uniqueness requires explicit catalog attestation and a sole primary key. G3 verifies primary key membership and binding compatibility. Composite FK inference remains R4. Claim-bound execution remains disabled.

## 7. R3 — Repair catalog identity and lifecycle

Affected areas: CatalogSpecModels, CatalogSyncService, CatalogAuthoringRepository, SemanticCompilerService, scoped persistence and new migrations.

### Implementation checklist

- [x] R3.1 Separate stable logical source IDs from connection-qualified physical observations; keep customer-private physical observations/mappings WT-scoped without publishing private schemas into workspace knowledge. Initially support table/schema mappings to the same logical field contract; use a separately authorized workspace for incompatible logical schemas rather than introducing general catalog-overlay merging in this slice.
- [x] R3.2 Separate latest draft and approved heads; retain exact versioned review events. A newer draft cannot remove the last approved definition.
- [x] R3.3 Preserve native metadata, human overlays and AI drafts independently. Auto-approval applies only to physical observations, not access policy. New columns must remain non-queryable pending explicit policy review or a previously approved narrowly scoped import policy; never silently assign PUBLIC to new sensitive fields. Detect dropped objects/columns, changed types and keys, and invalidate affected capabilities.
- [x] R3.4 Stage a frozen W catalog manifest of approved logical source/policy/compiler versions; keep private physical binding versions in the WT query context manifest, not in the shared snapshot; compare expected revisions/validity during activation. Reject stale concurrent publication and preserve the existing head on failure.
- [x] R3.5 Pin one snapshot/context per request while rechecking current revocation before inspection and delivery. Pinning semantics does not freeze authorization or warehouse data.
- [x] R3.6 Make sync status honest: RUNNING until all required writes finish; SUCCEEDED only on completion; failed/partial observations retain coverage and cannot masquerade as a full sync. Make retries idempotent.
- [x] R3.7 Plan additive migrations/backfills after V4 with FORCE RLS and scoped FKs. Backfill only unambiguous identities/approved pointers; flag ambiguous existing rows for review. Preserve existing data and applied migration checksums.
- [x] R3.8 Provide scoped REST authoring endpoints to list/read/edit drafts, assign source policies, review/accept/reject relationships and descriptions, approve exact revisions, inspect build errors and publish with expected revision. Provide tenant document upload and grant/binding administration under appropriate roles. Bootstrap identity/features via a documented local setup command; no UI or GitOps system is required.

### G3 acceptance

- Same-named objects on different connections do not overwrite each other.
- A newer draft remains invisible to runtime while the earlier approved revision remains available.
- Two concurrent publishers cannot install a stale head; failed builds preserve the prior active revision.
- Revocation blocks new use even under an older pinned snapshot; changed/dropped fields invalidate affected bindings.
- A revoked customer mapping does not fall back to the workspace FQN or an older permissive version.
- Using fixture proposals at G3 (automated drafting arrives in R4), a fresh tenant can discover, assign policy, review proposals and publish using supported APIs, without editing tables directly; stale review writes return a conflict. Failed sync is not recorded as successful. Retry does not duplicate approved versions unnecessarily.
- Upgrade fixtures apply V1–V4 plus new migrations without data loss; ambiguous backfills remain unqualified. Rediscovering a new sensitive column never makes it selectable before review. Partial/permission-limited discovery cannot classify an unseen table as dropped; invalidate only against a successful authoritative observation of the relevant scope.

### G3 implementation evidence, 13 December 2026

- `mvn clean test -B` passed all 63 tests with zero skips on PostgreSQL 17.12. [G3CatalogIntegrationTest](../src/test/java/com/translator/query/G3CatalogIntegrationTest.java) migrates an existing V4 database through V7, retries the local bootstrap and exercises MockMvc with a test JWT, real memberships, scoped JDBC and read-only warehouse metadata. External OIDC login and live model calls are outside this test.
- The fixture verifies separate draft and approved heads, explicit review decisions, stale writes, two competing publishers, retained publication on failure, tenant upload, mapping compatibility and revocation after pinning. A forced mid-sync failure rolls back all observations and leaves a failed run. The fixture distinguishes lost permission from a confirmed drop, rejects a new sensitive column from the published contract and checks key and type changes. P2P3PostgresIntegrationTest also verifies same-named objects on separate connections and sibling tenant isolation.
- V7 preserves old rows. Approval history without an exact decision is flagged REVIEW_REQUIRED. Legacy observations with no tenant and pre-manifest snapshots cannot authorize generation. [README](../README.md#publish-and-bind-the-local-sample) documents requalification. Use the versioned catalog document API for proposal review. Automated relationship and description drafting remain R4.
- The initial implementation accepts base tables, positive grants and exact PostgreSQL names in the existing supported identifier subset. Every distinct published catalog revision requires a fresh binding. Discovery uses an authorized workspace metadata credential. Inspection uses the tenant credential rules from G1.

## 8. R4 — Complete onboarding and contextual retrieval

Affected areas: connector discovery SPI, CatalogSyncService, relationship/annotation storage, DocumentIngestionService, HybridRagService and context assembly.

### Implementation checklist

- [x] R4.1 Resolve exact qualified table/view names and relational indexes to owners; preserve native identifier case/types and request clarification for ambiguous names.
- [x] R4.2 Extract declared composite FKs and key enforcement/provenance. Create inferred candidates from bounded authorized metadata with evidence, direction, confidence/unknowns and review state.
- [x] R4.3 Require acceptance before an inferred relationship becomes query authority. Treat confidence or steward review as distinct from verified uniqueness/grain safety.
- [x] R4.4 Draft column explanations using authorized metadata/comments/documents, never raw customer strings. Persist source refs, unknowns, prompt/model/context versions and separate native/human/AI channels.
- [x] R4.5 Store versioned TXT/Markdown originals and anchors, not synthetic storage URIs with no corresponding original. Bound bytes/chunks and extraction work; reject unsupported formats explicitly.
- [x] R4.6 Apply grants before retrieval/ranking. Add embeddings under one approved profile with dimension/version checks and idempotent indexing; retain exact/lexical ranking and RRF. Expose lexical-only mode when vectors are unavailable or disallowed.
- [x] R4.7 Hydrate typed catalog dependencies, field policies and accepted relationship IDs after search. Record the actual context manifest and citations; required context cannot disappear to fit a prompt budget.
- [x] R4.8 Keep user prose as intent/explanation context, not executable formula authority. Conflicting definitions and unsupported business meaning require clarification or review.

### G4 acceptance

- Exact names resolve, ambiguous names clarify, and a relational index resolves to its owning table. Quoted mixed-case identifiers and dots inside names are represented as identifier components, not split/normalized strings. Native SQL fixtures verify quoting. Views are discoverable but queryable only with qualified row-preserving tenant/claim semantics; preaggregated/opaque or cross-tenant views remain unsupported. Do not add a general view SQL analyzer to this slice.
- Composite FK extraction preserves key ordering and provenance; same-name columns alone never authorize a join.
- Human descriptions and policies survive rediscovery and redrafting. AI draft content cannot become execution authority before approval.
- Document ACL tests cover same-tenant principals, sibling tenants and workspaces; unauthorized candidates never enter ranking or provider prompts.
- Uploaded business terminology improves defined evaluation cases with source/version citations; conflicting prose cannot override approved semantics.
- Embedding/profile changes do not mix incompatible vectors; exact pgvector search is acceptable for the small scoped fixture corpus, with no ANN tuning requirement. Lexical-only mode is visibly recorded and evaluated independently.
- Missing relationship/policy dependencies fail closed; text snippets alone cannot substitute for typed catalog metadata.

### G5a and G4 implementation evidence, 13 December 2026

- The provider foundation passed deterministic checks before drafting and embedding integration. V8 requires explicit task and provider flags, active versioned routes, supported endpoints and a tenant credential. Each call rechecks live authorization. A named fallback shares the remaining budget. SDK retries are disabled. Quota reservations bound concurrent requests and hourly tokens. Failed calls with unknown consumption are charged the conservative estimate.
- [G3CatalogIntegrationTest](../src/test/java/com/translator/query/G3CatalogIntegrationTest.java) checks versioned fallback, tenant restrictions, revoked or retired routes, cancellation, concurrent limits, revocation during a call, usage and release. [G4KnowledgeIntegrationTest](../src/test/java/com/translator/query/G4KnowledgeIntegrationTest.java) covers HTTP discovery, mixed-case dotted identifiers, native EXPLAIN, ambiguous owners, composite key order, inference, draft isolation, document versions, principal grants, idempotent vector indexing, dimension rejection, profile changes, citations and explicit definition conflicts.
- The clean Maven suite passed 68 tests with zero skips on Java 21.0.10 and PostgreSQL 17.12. Spring AI output conversion and application routing used deterministic transport fixtures. No live provider qualification is claimed. R5b and R6 were pending at this checkpoint.
- Exact lookup covers the supported quoted identifier subset. Inference uses a singular entity suffix, compatible type and a single-column target primary key. Proposals remain private until explicitly submitted as logical drafts. Approval cannot substitute for primary-key coverage. Views remain discovery-only. AI explanations use reviewed logical metadata and human notes. Warehouse comments remain private to discovery.
- V9 stores original text for new uploads and anchors references by version and chunk. The lexical and vector branches use reader grants. Context includes the authorized catalog dependencies and bounded retrieved references. Explicit contradictory term definitions trigger clarification. Arbitrary semantic contradiction detection and real-provider interpretation quality remain unqualified. See the [operator walkthrough](../README.md#enable-model-backed-features-explicitly).

## 9. R5 — Unify provider policy and generation

Affected areas: NaturalLanguageQueryService, ChatModelRouter, AgentConfigCacheService, generation entry points, route/credential repositories and deterministic rendering.

### Implementation checklist

- [x] R5.1 Use one generation application service across simple NL, typed compilation and any enabled adapter; typed compilation skips only the model stage, not authorization or validation.
- [x] R5.2 Resolve explicit active provider/model/task routes, actual endpoints and scoped credentials. Remove arbitrary-first-model fallback and class-name-based selection as an authorization mechanism.
- [x] R5.3 Validate explicit fallback route/version and intersect tenant/provider restrictions; invalid/missing/retired routes fail closed. Revalidate cached configurations under current policy.
- [x] R5.4 Use one bounded structured-intent flow; no mandatory orchestrator/planning/result-review chain for query-only output. Add at most one bounded intent repair without changing the original authorization or approved business meaning.
- [x] R5.5 Enforce the shared 60-second generation deadline, at most two total intent-generation calls (initial plus retry, repair or approved fallback combined), concurrency/token budgets and bounded context. Repairs/fallbacks share the deadline and quota; do not reset budgets per attempt.
- [x] R5.6 Render status, SQL, parameters, citations and interpretation in server code. Optional explanations cannot change artifact facts or introduce verified numerical answers.
- [x] R5.7 Record request/route/model/prompt/context versions, latency and usage without secrets or unrestricted prompt payloads. Release reservations after failure/cancellation.

### R5b implementation evidence, 13 December 2026

- [G5GenerationIntegrationTest](../src/test/java/com/translator/query/G5GenerationIntegrationTest.java) exercises the HTTP endpoints against PostgreSQL. It compares typed and model-generated plans, checks the applied limit, validates fallback provenance and one persisted artifact, and rejects malformed, scope-bearing and unapproved proposals. It also checks revocation before fallback and delivery, shared timeouts and reservation release.
- The clean Java 21 Maven suite passed 72 tests with zero skips, including four G5 PostgreSQL cases.
- Repair is limited to unwrapping one JSON code fence. No model can revise a failed plan. The analytics adapter uses the common service and remains disabled by default.
- **G5 remains open for release.** [LiveProviderQualificationIT](../src/test/java/com/translator/query/LiveProviderQualificationIT.java) requires explicit opt-in and authorized credentials for both providers. See the [release procedure](../README.md#opt-in-release-check). Deterministic results do not qualify a live provider.

### G5a provider foundation and G5 integrated acceptance

G5a requires route/credential selection, policy/feature intersection, explicit fallback, timeout/attempt accounting and revocation tests with deterministic clients, before R4 provider use. Real-provider structured-output and end-to-end grounded generation qualify G5/G6. Chat providers and embedding providers are separate capabilities: Anthropic chat support does not imply an Anthropic embedding implementation. One approved embedding provider/profile is sufficient.

- Disabled/unavailable providers fail closed without contacting an unapproved provider. Approved fallback is exercised explicitly and records the actual provider/model used.
- Tenant restrictions apply equally to generation, drafting and embeddings; caches cannot preserve a revoked route indefinitely.
- Document prompt injection cannot supply scope, add unauthorized objects, relax policy or convert prose into an approved join.
- Malformed/no-tool model responses yield bounded clarification/failure; retry limits and shared deadline are verified with controllable slow/error clients.
- Both configured real chat providers pass a bounded opt-in structured-output qualification using synthetic data and authorized credentials; no paid calls are required for ordinary CI. Record model/route/prompt versions. Deterministic fixtures run on every required CI build; real-provider qualification is a release requirement and is refreshed on relevant configuration changes. An unavailable provider remains disabled and cannot be claimed qualified.
- Generation works with analytical integrations disabled. Output does not depend on an LLM reviewer echoing server-authored SQL.

## 10. R6 — Qualify the complete journey

### Implementation checklist

- [x] R6.1 Build reproducible application-DB plus two independent destination-DB fixtures, at least two workspaces, two tenants and multiple same-tenant principals. Include overlapping object names, different schemas, restricted fields, composite joins, unmatched rows and drift.
- [x] R6.2 Exercise onboarding through generation/inspection through public APIs with verified identities, not only direct service calls or mocked controller results.
- [x] R6.3 Require native PostgreSQL result-based compiler tests and forced-RLS pooled-connection tests; DuckDB regressions supplement rather than replace PostgreSQL validation.
- [ ] R6.4 Establish at least 60 reviewed questions with at least 20 clarify/refuse/access/stale-context cases and a held-out subset. Include a second synthetic domain and business-context questions.
- [x] R6.5 Score semantic correctness, clarification/refusal accuracy and false refusals separately. Report provider/route, retrieval mode, target capability, latency and usage. Pin evaluation artifacts and expected interpretations.
- [x] R6.6 Test permissions tightening, credential rotation, failed publication/sync recovery, repeated/concurrent requests and timeout/reservation cleanup.
- [x] R6.7 Document a fresh local bootstrap and the exact required verification commands; remove undocumented manual database edits from the supported onboarding path.

### G6 deterministic evidence, 14 December 2026

[Required command and onboarding transcript](../README.md#required-postgresql-verification) · [Signed HTTP test](../src/test/java/com/translator/query/G6JourneyIntegrationTest.java) · [Evaluation](../src/test/java/com/translator/query/G6Evaluation.java) · [Questions and expected interpretations](../src/test/resources/g6/questions.psv)

The clean Java 21 suite passed 73 tests with zero skips, including native PostgreSQL 17.12 result checks, pooled forced RLS, credential rotation, migration through V9 and legacy observation quarantine. The journey creates an application store and two independent warehouses. It verifies denied sync recovery, failed publication recovery, grant tightening, eight concurrent compilations and isolated drift. Real HTTP testing caught a cross-workspace 404 rewritten to 403 by error dispatch. The corrected path preserves 404 and rejects invalid tokens with 401.

| Replay split | Supported matching both datasets | Correct adverse status | False refusals |
| --- | ---: | ---: | ---: |
| Development | 30/30 | 14/14 | 0/30 |
| Held-out partition | 10/10 | 6/6 | 0/10 |
| Total | 40/40 | 20/20 | 0/40 |

Corpus SHA-256 `aba9c2cf17125dd7ec6f668d730994fb1ed2f258bc638cc1334ec96d7f74dac5`. The deterministic transport used `replay-v1` on `INTENT@1` with `intent-v3`, LEXICAL_ONLY and PostgreSQL EXPLAIN. Maximum observed ask latency was 88 ms. The 1,020 simulated tokens incurred no provider cost. The test runner checks both data distributions against expected rows and verifies citations for business terms. It records the artifacts, manifests and per-case timings in `target/g6-replay.json`.

**Release remains open.** R6.4 needs independent steward review of the questions, proposed interpretations and expected outcomes. The reserved partition was exercised with fixed proposals. It supplies no evidence of model generalization. Live G5 qualification and scored G6 runs need authorized OpenAI and Anthropic credentials.

### G6 release decision

All G0–G5 gates must pass. All deterministic security/correctness tests must pass with zero skipped required integration suites. The PRD targets are at least 90% semantically correct supported query artifacts and 90% correct clarify/refuse behavior; record denominators and held-out results and report false refusals separately. Numerical averages cannot compensate for access violations or known wrong-answer compiler defects.

Release evidence includes test reports, fixture versions, migration/backfill validation, provider qualification results, scored question results and a reproducible onboarding transcript with sensitive values removed. Do not claim production readiness or select production hosting from this gate.

## 11. Deferred extension remediation before re-enablement

Existing analytical code is retained but does not earn acceptance by existing. These actions become mandatory when its capability is scheduled.

| ID | Required action | Dependency / acceptance gate |
| --- | --- | --- |
| E1 Egress | Enforce DENY by withholding the original packet; REDACT transforms delivered fields. Deterministic renderer owns numbers/verdicts; identifier substring checks are insufficient. | Before any reviewed analytical packet is delivered: denial returns no protected artifact/preview; redaction cannot be bypassed via raw JSON or SSE; fabricated numbers with valid IDs are rejected. |
| E2 Execution | Load owned FetchContract by reference; verify principal/grant, expiry/hash, snapshot/binding/current policy, expected query/parameters and execution permission. Use qualified connector execution, cancellation, idempotency and quotas. | After G6: altered artifacts, mismatched/expired references and revoked grants fail before warehouse access; retries do not duplicate execution/usage. No caller-supplied artifact may override the stored contract. |
| E3 Evidence | Stream bounded rows/pages with byte caps, retain empty-result schema, validate completeness/quality, enforce current permissions on reads/exports and expire/delete copies. Store refs rather than previews in turn/history records. | After E2: truncated/limited results cannot claim full-source completeness; zero rows retain schema; revoked/unmasked permissions deny or safely remask delivery; expiry leaves no reusable preview copy. CSV caps and formula safety verified. |
| E4 Agents/MCP/SSE | Enforce bounded tool calls/direct returns; authenticate transport/context with audience/freshness/replay controls, no default shared HMAC secret; qualify protocol behavior. Add heartbeats, deadlines, disconnect cancellation and multi-replica state tests. | Before exposing the analytical integration profile: real protocol tests and two-process calls pass; SSE timeout/disconnect stops work; route/allowlist revocation is honored. |
| E5 RCA | Bind math to approved metric ASTs and owned evidence; implement persistent T0–T3, temporal recipes, completeness and deterministic verdict gates. Bound AST depth/exponents and validate factor coverage. | After E2/E3 and metric/entity/record capabilities: all applicable eight reference suites pass; a math calculator or always-inconclusive route is not RCA completion. |

Conversation access must enforce principal ownership or explicit sharing before that surface is re-enabled. Evidence hashes without verification, storage TTLs without cleanup, and disabled agents with callable tools do not satisfy GE. Each extension declares and passes its own subset of GE; none silently activates the others.

## 12. Requirement and defect traceability

| Audit gap / original requirement | Remediation | Acceptance |
| --- | --- | --- |
| Selected connection ignored; credential tables unused | R1.2–R1.6 | G1 two destinations, rotation, missing credential denial |
| Incorrect joins/grain/grouping; regex EXPLAIN binding | R2.1–R2.9 | G2 result fixtures and typed native inspection |
| Row claims/grants ignored; FILTER_ONLY misuse | R1.1–R1.2, R2.6, R4.6 | G1/G2/G4 principal and policy tests |
| Draft head hides approved source; stale publication/validity | R3.2–R3.6 | G3 draft, concurrency, revocation and drift tests |
| Auto discovery, inferred relationships and descriptions missing | R4.1–R4.4 | G4 exact/index/composite/provenance/review tests |
| Lexical-only retrieval, missing file lifecycle and typed context | R4.5–R4.8 | G4 mode, ACL, context/citation tests |
| Inconsistent provider paths and silent fallback | R5.1–R5.7 | G5 disabled/retired/tenant policy and real-provider tests |
| Green tests skip PostgreSQL; no question-level gate | R0.4, R6 | G6 zero required skips and scored evaluation |
| Egress/execution/evidence protections incomplete | R0.2 now; E1–E3 before enablement | G0 containment; GE extension tests |
| Agent/MCP streaming and RCA claims exceed implementation | E4–E5 | Protocol/replica/temporal/verdict gates |
| Original target languages and graph option deferred behind RCA | P4 immediately after G6 as independent tracks | Per-target operator/policy tests; same-snapshot RAG/graph semantics |

## 13. Documentation patch actions completed

This section records documentation edits only; it does not close any implementation checkbox.

- PRD advanced from 2.1 to 2.1.1: explicit PostgreSQL release contract, upload boundary, current stack pins, remediation sequence and release gates.
- Architecture advanced from 2.1 to 2.1.1: destination authorization, relational plan, live validity, context consistency, schema evolution and extension containment.
- Java blueprint advanced from 1.0 to 1.0.1: corrected milestone order, Java responsibility mapping and required verification rules.
- This separate patch adds the audit baseline, prioritized work breakdown, dependencies, concrete tests, traceability and re-enablement gates.
- Application code, tests, build configuration and migration files are outside this documentation edit. Preserve existing working-tree changes. No commits, deployment or external provider calls are part of this patch.

## 14. Review corrections and bounded contracts

### Findings corrected before implementation

| Finding | Code or requirement evidence | Resolution |
| --- | --- | --- |
| R4 needed providers delivered only after R4 | Description drafting and vector generation require the provider policy absent from current router | Split R5a provider foundation from R5b integration; G4 consumes G5a |
| G0 required downstream failures already fixed | Audit reproductions are intentionally failing before R2 | G0 records failures and contains paths; owning gates fix them |
| Discovery required a binding it must create | CatalogSyncService has a discovery-first flow; bindings are later query inputs | DISCOVER authorization independent of approved query bindings |
| Query-only required a live destination handle | Original generator separates generation and optional inspection | Lazy destination acquisition for DISCOVER/INSPECT only |
| Review journey had no public authoring path | CatalogController exposes sync/publish/uploads/search, not policy/spec/review CRUD | Add minimal scoped authoring/admin REST contracts in R3.8 |
| Claims and new-column policies insufficiently specified | RlsPolicySpec lacks claim bindings; sync defaults new fields to PUBLIC | Typed claim rules, fail-closed missing claims and reviewed access for new fields |
| Tenant-local lookup keys could leak rows | Existing JOIN_LOOKUP uses single-key IN and only filters the lookup side | One-hop bounded lookup with composite/global-uniqueness proof; collision tests |
| Identity subject assumed to be application ID | Resolver uses JWT sub; principals schema keys by principal_id with issuer/subject | Resolve verified issuer/subject to application principal |
| Broad catalog overlay/view analyzer implied | Existing catalog is W-scoped and compiler has a small supported operator set | Private WT physical metadata; separate workspace for incompatible logical schemas; opaque views authoring-only |
| READY could coexist with known invalid SQL | Existing inspection changes checks but preserves READY | Explicit outcome semantics below |
| Original local defaults contradicted fixtures | Docs name PG18; Compose/tests use PG17 | PG17 is current slice qualification baseline; PG18 upgrade/PG16+ portability remain separately tested targets |
| Retry/provider evaluation scope unclear | Existing routing has arbitrary fallback; tests use mocks | Two intent calls total; separate embedding capability; bounded release qualification outside ordinary CI |

### Query outcome and disclosure rules

- Authorized, valid supported structure with inspection not requested: READY with ENGINE_INSPECTION=NOT_PERFORMED.
- Requested inspection without grant: deny the inspection before any warehouse access; do not silently downgrade the request to an inspected success. A separate generation-only request remains permitted.
- Inspection unavailable/timeout: return an explicit inspection-unavailable outcome; structural validity may be reported independently, but not as a successful full validation. No automatic execution or retry with broader credentials.
- Inspection finds invalid syntax/types/bindings: return validation failure, not READY. Define the final response enum/schema during R0; keep persisted and returned status identical.
- Ambiguous permitted meaning: CLARIFICATION_REQUIRED with authorized candidates. Unsupported operators: UNSUPPORTED. Missing resource access: NOT_FOUND without inaccessible names, SQL or driver detail; action denial on a visible resource may be FORBIDDEN.
- Restrict provider/driver error text to safe diagnostic codes. Failed or denied artifacts must not disclose protected schema, parameter values or source identifiers. Existing response clients and stored artifacts require explicit schema-version handling when statuses change.

### Keep the slice small without weakening its guarantees

Use existing PostgreSQL repositories for grants, flags, jobs and quotas. Implement only generation, discovery/inspection and ingestion/drafting/embedding budgets now; warehouse scan-credit settlement belongs to execution. Use bounded synchronous onboarding for small requests and existing PostgreSQL jobs only when work exceeds the request budget; no general scheduler is required. Drafting/indexing has its own bounded job budget, not the 60-second interactive generation budget.

One approved vector profile and exact filtered vector search suffice. No generic embedding migration framework, ANN benchmark project, catalog overlay engine, arbitrary view parser or multi-replica agent platform is required for G6. Do retain grant checks, current validity and byte/token/concurrency caps.

Supported user requests must select an explicit connection; implicit multi-connection routing is deferred. Connection profiles must identify POSTGRES; registering an enum for another engine cannot route it into this compiler. Unsupported engines return capability-unavailable before model or warehouse calls.

### Additional acceptance cases

- Core starts with MCP/agent integrations and unused LLM providers disabled; disabled integrations require no keys or external service startup.
- Authoring API tests include privilege boundaries, same-tenant document grants, stale approval conflicts and a complete no-manual-SQL onboarding journey.
- Generation with a valid binding makes zero destination/secret calls when inspection is off; revoked policy still blocks it.
- Query ambiguity can be resolved by an explicit corrected request with authorized source/relationship IDs; conversation memory is not required.
- Query history/artifact retrieval, if exposed, rechecks owner/resource grants and current disclosure policy; do not add a sharing UI to this slice.
- Deleting/revoking uploaded knowledge immediately excludes its chunks and derived drafts from new retrieval; purge original/chunk/vector data under the documented lifecycle. Already published approved definitions require explicit dependency validity review rather than silently changing semantics.
- Freeze the held-out subset before tuning; report the supported-query and clarify/refuse denominators separately for each enabled primary route and declared retrieval mode. At least 60 total questions is the minimum; tiny denominator results are not evidence of broad accuracy. Access-denial tests remain 100% deterministic requirements.

### Source locations used for this review

- [CatalogSpecModels](../src/main/java/com/translator/onboarding/CatalogSpecModels.java): missing claim bindings, scalar join keys and PUBLIC field defaults.
- [CatalogSyncService](../src/main/java/com/translator/onboarding/CatalogSyncService.java): discovery-first flow, workspace-scoped observations and new-field defaults.
- [CatalogController](../src/main/java/com/translator/gateway/CatalogController.java): existing sync/publish/upload/search surface and missing review operations.
- [SecurityContextResolver](../src/main/java/com/translator/gateway/SecurityContextResolver.java) and [V1 schema](../src/main/resources/db/migration/V1__p1_foundation.sql): subject/principal identity mismatch and missing DISCOVER operation.
- [QueryGenerationService](../src/main/java/com/translator/query/QueryGenerationService.java): optional inspection, fallback mappings and preserved READY on inspection failure.
- [ChatModelRouter](../src/main/java/com/translator/runtime/ChatModelRouter.java): current provider selection/fallback boundary.

This review used current source inspection and the previous recorded audit probes. No application tests or provider calls were run for the documentation-only review; the earlier audit results are historical evidence, not newly executed qualification.
