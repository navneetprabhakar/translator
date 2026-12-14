# Governed Query Platform

Turn a question or a structured request into a parameterized PostgreSQL query. An analyst can review the SQL, referenced sources, parameters and validation results before deciding whether to use it. The query endpoints return an artifact. They do **not** run the query or return sales figures.

The current development target is PostgreSQL. The service uses Java 21, Spring Boot 4.2.0, Spring AI 2.1.0, Spring JDBC and Flyway. The application database stores the catalog, business documents and query history. The destination database supplies warehouse metadata and optional plan inspection.

## PostgreSQL generation scope

The supported configuration keeps `translator.analytics.enabled` and `spring.ai.mcp.server.enabled` off. Leave `MCP_ENABLED` unset. The API generates one parameterized SELECT against one approved connection. Optional inspection uses non-executing EXPLAIN. The server has no default routes for agent turns, SSE, conversations, evidence, exports or MCP. A tenant flag alone cannot activate these features.

| Operation | Supported contract |
| --- | --- |
| Projection and measures | Explicit approved fields, masked where required. COUNT including COUNT(*) on the primary source, SUM and AVG on numbers, MIN and MAX on numbers, strings, dates and timestamps. |
| Filter types | STRING for text, char and varchar. NUMBER for integers, numeric, decimal, real and double precision. BOOLEAN, DATE and TIMESTAMP with ISO values, including an offset for timestamptz. Other native types may be discovered as UNKNOWN and have no typed value conversion. |
| Predicates | EQ, NEQ, GT, GTE, LT, LTE, IN, IS_NULL and IS_NOT_NULL on PUBLIC fields. At most 512 user parameters. Server policies apply independently. |
| Relationships | Up to 12 approved INNER or forward LEFT joins with up to eight equality keys per relationship. No estimated or document-only joins. |
| Grouping and sorting | Group by primary fields or projected dimensions. Sort by output alias or permitted primary field, ASC or DESC. Up to 100 entries in each of select, groupBy and orderBy. The catalog bounds the result limit. |

A reverse LEFT join, cyclic path, unsafe repeated measure or incompatible aggregate produces `UNSUPPORTED`. Missing context, invalid grouping and malformed filter values require clarification. Restricted access yields a denial. Unknown enum values can fail request validation before compilation. Raw SQL, arbitrary expressions, windows, subqueries supplied by users, DML, DDL and execution are outside the request contract. See the [outcome guide](#reading-the-generated-plan) and the [G0 evidence](docs/POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md#g0-evidence-14-december-2026).

## Try it without an identity provider or model key

Install JDK 21 and Maven, start Docker, and run these commands from the repository root.

```bash
mvn -version
mvn -B -Dtest=PostgresQueryCompilerTest test
mvn -B -Dtest=P2P3PostgresIntegrationTest,G3CatalogIntegrationTest,G4KnowledgeIntegrationTest,G5GenerationIntegrationTest test
```

The first suite exercises SQL generation without Docker. The second uses disposable PostgreSQL 17 with pgvector and provisions its own sample data. Check that **Skipped is zero**. The [integration fixture](src/test/java/com/translator/state/P2P3PostgresIntegrationTest.java) shows the required catalog approvals, grants, mappings, document ingestion and inspection.

| Use case | Expected behavior |
| --- | --- |
| Group gross sales by order status | Emit a tenant-filtered sum grouped by status. |
| Add a second order for the same buyer | Sales rise from 10 to 30. Maximum customer credit stays 100. |
| Sum customer credit once per customer after joining orders | Refuse the unsafe sum with `UNSUPPORTED` and no SQL. The compiler cannot infer a deduplication rule. |
| Search for a private tenant definition | Only the owning tenant sees that document. |

Run `mvn clean test` for the full suite. Without Docker, the PostgreSQL isolation, P2/P3, G2, G3, G4, G5, G6 and P5 suites can skip. Testcontainers manages the test databases separately from Compose.

## Required PostgreSQL verification

From a fresh checkout with Java 21, Maven, Python 3 and Docker running, use the following command. It runs a clean Maven suite and fails if a required PostgreSQL suite is missing, any test skips or the 60-case replay is incomplete.

```bash
./scripts/verify-postgres
```

To rerun just the signed HTTP journey, use `mvn -B -Dtest=G6JourneyIntegrationTest test`. The test starts three isolated pgvector/PostgreSQL 17 containers and a local server on a random port. It provisions test identities, credentials and connection profiles automatically. No Compose, Keycloak, model keys or manual database edits are needed. Testcontainers removes its containers after the JVM exits.

The [journey](src/test/java/com/translator/query/G6JourneyIntegrationTest.java) uses the following sequence for orders and support tickets.

1. Send a signed JWT. Confirm discovery fails before grants. Set DISCOVER, GENERATE and INSPECT grants through the API, then sync the allowed objects.
2. Draft and approve a policy, source and composite relationship. Verify publication fails until the missing label source is reviewed. Publish and bind the approved revision to the tenant's destination.
3. Upload a private definition of Priority, ask the [versioned questions](src/test/resources/g6/questions.psv) with inspection and retain the returned artifacts. Only the test harness runs the compiled SQL using the fixture reader. It compares sorted rows including duplicates and nulls, then repeats with additional records using the same artifacts.
4. Check workspace mismatch, same-tenant document access and grant revocation, concurrent compilation and schema drift in one destination.

Inspect `target/g6-replay.json` and `target/surefire-reports/` before another clean build. The report contains synthetic artifacts, request-linked usage, HTTP latency, catalog and context versions, retrieval mode, route and split scores. Replay supplies the proposed intent using the question key. Its token counts are fixture values. It measures the application path and cannot establish live language accuracy. The hold split is reserved for independent model evaluation.

## Run the HTTP service locally

```bash
docker compose up -d
docker compose ps
mvn spring-boot:run
```

In a second terminal run `curl -fsS http://localhost:8080/actuator/health`. Use `Ctrl-C` in the first terminal and `docker compose down` when finished. Compose retains the PostgreSQL data volume. The development defaults in [compose.yaml](compose.yaml) are for local use only.

| Setting | Purpose |
| --- | --- |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Application PostgreSQL on port 5432. Keep the runtime role `translator_app` subject to forced RLS. |
| `FLYWAY_USER`, `FLYWAY_PASSWORD` | Migration account. Match the Compose admin password if overriding it. |
| `OIDC_ISSUER_URI` | Defaults to `http://localhost:8180/realms/translator`. |
| `OIDC_AUDIENCE` | Expected audience, default `translator`. |
| `POSTGRES_ALLOWED_HOSTS` | Comma-separated exact destination hosts. Defaults to `localhost,127.0.0.1`. Remote URLs require `?sslmode=verify-full`. Other driver options are refused. |
| `OPENAI_API_KEY`, `ANTHROPIC_API_KEY` | Spring starter settings alone do not authorize calls. The governed adapters use the scoped references below. |

**Compose starts infrastructure only.** It does not import a Keycloak realm, seed a workspace, approve catalog entries or provision a warehouse. The quickstart tests above work from an empty checkout. For the HTTP walkthrough, provision a local OIDC user with the claims below. After Flyway has run, seed the disposable Compose database with that user’s subject. This creates a demo workspace, memberships, feature flags, a local read-only role, sample tables and a connection. It creates zero connection grants. Complete the grant, review, publication and binding steps below before compiling. Use only on a fresh development database.

```bash
docker compose exec -T postgres psql -U translator_admin -d translator -v ON_ERROR_STOP=1 \
  -v subject="${OIDC_SUBJECT:?Set the local user subject first}" < docker/postgres/bootstrap-local.sql
```

Use workspace `ws_1`, tenant `ten_1`, policy revision `1` and roles `["WORKSPACE_ADMIN","ANALYST"]`. The bootstrap uses the default issuer and maps this identity to `usr_1`.

1. Configure the issuer and a client that issues signed access tokens with `sub`, `workspace_id`, `tenant_id`, expiry and a top-level `roles` list. The verified `iss` and `sub` must match one principal. Include the configured audience in `aud` and the tenant’s integer `policy_revision`. Optional `row_scope_claims` accept string lists such as `{"region":["south","west"]}`. To require that scope, the approved source must include `"claims":[{"claim":"region","column":"region","logicalType":"STRING"}]` under `rlsPolicy`. Missing, empty or mistyped required claims deny generation. Each binding allows any listed value and all bindings must hold. Keep JWT authentication enabled.
2. Provision the workspace, tenant, principal, active tenant membership and active PostgreSQL connection. Workspace roles also require a current workspace membership. The resolver intersects directory roles with token roles. Use a separate read-only warehouse account. Discovery reads a workspace credential. Inspection uses a tenant credential or an explicitly shared credential on a shared profile.
3. Enable `discovery.schema_sync` and give the steward an exact `DISCOVER` grant. A steward can sync metadata using `POST /connections/pg_local/sync?schemaPattern=public` under the workspace URL below. Review the private observation, author the logical schema and row policy, approve their exact revisions and publish using the API below.
4. Give the principal a `GENERATE` grant scoped to the approved source IDs. Grant scopes are JSON arrays of logical IDs such as `["src_public_sample_orders"]`. An empty grant scope authorizes no sources. If the profile has a nonempty `allowed_objects` list, use physical `schema.table` names there. The newest tenant binding must be active, match the latest successful observation’s schema fingerprint and endpoint and explicitly map each source, including lookup dependencies, to its physical table. For example, `{"src_public_sample_orders":"public.sample_orders"}`. Inspection also requires `INSPECT`, the `query.engine_inspection` flag and a working destination credential.

## Use the API

Set `TOKEN` to a valid access token in your shell. Use the workspace in that token. The following example starts with the local seed above.

```bash
API=http://localhost:8080/api/v1
WS="$API/workspaces/ws_1"
api() {
  curl --fail-with-body -sS -H "Authorization: Bearer ${TOKEN:?Set TOKEN first}" \
    -H 'Content-Type: application/json' "$@"
}
api "$API/context"
api "$WS/connections"
```

### Authorize an analyst

A workspace administrator replaces one principal’s grant in the current tenant. The path uses the application principal ID. Pass an empty `objects` array to revoke. Give discovery to the person running the sync. This example assumes one person handles both steps.

```bash
GRANTS="$WS/connections/pg_local/grants/usr_1"
api -X PUT "$GRANTS/DISCOVER" -d '{"objects":["public.sample_orders"]}'
api -X PUT "$GRANTS/GENERATE" -d '{"objects":["src_public_sample_orders"]}'
api -X PUT "$GRANTS/INSPECT" -d '{"objects":["src_public_sample_orders"]}'
```

Only `DISCOVER` uses physical names. The other operations use logical source IDs. Raw masked fields require `UNMASK` for the source and `UNMASKED` in both token and tenant membership. The experimental evidence path also checks `EXECUTE` and separately `EXPORT`.

### Publish and bind the local sample

Use a fresh local fixture and the grants above. Sync returns tenant-private metadata. Only the explicitly reviewed fields below enter the workspace catalog. Use `jq` to extract the publication revision.

```bash
api -X POST "$WS/connections/pg_local/sync?schemaPattern=public"
DOCS="$WS/catalog/documents"
api -X PUT "$DOCS/WORKSPACE_POLICY/default" -d '{
  "expectedRevision":0,
  "spec":{"dialect":"POSTGRES","customerRlsRequired":true,"defaultLimit":100,"maxLimit":1000}
}'
api -X PUT "$DOCS/DATA_SOURCE/src_public_sample_orders" -d '{
  "expectedRevision":0,
  "spec":{
    "id":"src_public_sample_orders","objectKind":"TABLE",
    "rlsPolicy":{"mode":"DIRECT_COLUMN","tenantColumn":"tenant_id"},
    "fields":[
      {"name":"order_id","nativeType":"text","logicalType":"STRING","primaryKey":true,"accessPolicy":"PUBLIC"},
      {"name":"tenant_id","nativeType":"text","logicalType":"STRING","accessPolicy":"FILTER_ONLY"},
      {"name":"status","nativeType":"text","logicalType":"STRING","accessPolicy":"PUBLIC"},
      {"name":"order_total","nativeType":"numeric","logicalType":"NUMBER","accessPolicy":"PUBLIC"}
    ]
  }
}'
api "$DOCS"
api -X POST "$DOCS/WORKSPACE_POLICY/default/1/review" -d '{"decision":"APPROVE"}'
api -X POST "$DOCS/DATA_SOURCE/src_public_sample_orders/1/review" -d '{"decision":"APPROVE"}'
REV=$(api -X POST "$WS/catalog/publish?expectedVersion=0" | jq -er '.catalog.catalogRevision')
api -X PUT "$WS/connections/pg_local/binding" -d "$(jq -nc --arg rev "$REV" \
  '{expectedVersion:0,catalogRevision:$rev,mappings:{src_public_sample_orders:"public.sample_orders"}}')"
```

- Stewards and workspace admins can list documents, read history at `GET /catalog/documents/{kind}/{id}`, and edit by sending the latest revision as `expectedRevision`. Use `APPROVE` or `REJECT` on a pending revision. Use `REVOKE` on an approved revision to invalidate snapshots using it.
- The same workflow accepts `RELATIONSHIP` and `DESCRIPTION` proposals. For example, use `{"expectedRevision":0,"spec":{"sourceId":"src_public_sample_orders","field":"status","channel":"HUMAN","text":"Current order state"}}` at `PUT /catalog/documents/DESCRIPTION/order_state`. The [G3 HTTP fixture](src/test/java/com/translator/query/G3CatalogIntegrationTest.java) shows a two-table relationship and an AI draft rejection.
- Read `GET /catalog/head` for the publication version and `GET /catalog/builds` for validation reports. After a conflict (409), reload and review changes. A successful publication with a different catalog revision requires a new binding.
- Only workspace admins manage bindings. Read `GET /connections/{connectionId}/binding`, then PUT the full mapping with that version. An empty `mappings` object revokes the binding. Schema changes invalidate affected mappings. A partial sync does not prove an unseen object was dropped.
- Upload tenant terminology with `POST /tenant/documents` using the same body as `POST /documents`. The latter is workspace-scoped.

**Upgrading to V7.** Flyway preserves earlier rows. Unattributed physical observations remain available only to migration administrators. Review legacy logical documents marked `REVIEW_REQUIRED` or carrying a physical FQN, create new revisions, then approve and publish. Re-enter legacy relationship and annotation proposals through the review API. Rediscover and bind each tenant before generating. Only compatible PostgreSQL base tables qualify.

**Upgrading to V6.** Flyway preserves legacy artifacts as `LEGACY_UNKNOWN` (schema 1). Regenerate them to obtain schema 2 and an explicit outcome. Update clients for `INSPECTION_UNAVAILABLE` and nullable SQL. Review existing catalogs before rollout. Every source needs a policy, including when `customerRlsRequired` is false. A lookup requires a direct target and either `localTenantColumn` or reviewed `globallyUniqueLookupKey: true` on the target’s sole primary key. Mandatory predicates accept up to 16 AND-connected field tests using `= TRUE`, `= FALSE`, `IS NULL` or `IS NOT NULL`.

**Upgrading from V4.** Flyway V5 grants no new principal access. Re-sync the permitted objects, review the resulting fingerprint and create a new active binding for each tenant. Old observations lack an endpoint hash. Existing documents need explicit reader grants. Regenerate old artifacts before using the experimental evidence path.

### Compile sales by status without an LLM

```bash
api "$WS/queries/compile" --data-binary @- <<'JSON'
{
  "connectionId": "pg_local",
  "inspectEngine": false,
  "intent": {
    "primarySourceId": "src_public_sample_orders",
    "select": [
      {"column": "status", "agg": "NONE", "alias": "status"},
      {"column": "order_total", "agg": "SUM", "alias": "total_sales"}
    ],
    "groupBy": ["status"],
    "limit": 50
  }
}
JSON
```

For a direct tenant policy without additional claim bindings, a `READY` artifact contains SQL equivalent to the following.

```sql
SELECT t0."status" AS "status", SUM(t0."order_total") AS "total_sales"
FROM "public"."sample_orders" t0
WHERE t0."tenant_id" = :sys_tenant_id
GROUP BY t0."status"
LIMIT 50
```

To include paid and shipped orders, add this property to `intent`.

```json
{
  "where": {
    "logic": "OR",
    "filters": [
      {
        "column": "status",
        "op": "EQ",
        "value": "paid"
      },
      {
        "column": "status",
        "op": "EQ",
        "value": "shipped"
      }
    ]
  }
}
```

The equivalent single filter is `{"column":"status","op":"IN","value":["paid","shipped"]}`. Nested `groups` support AND/OR up to six levels and 64 total nodes including top-level filters. IN accepts 1–100 values. EQ and NEQ with null use SQL null tests. Top-level filters and the entire tree combine with AND. Only PUBLIC fields accept user filters. Tenant, mandatory and claim restrictions always apply independently.

The server owns `sys_tenant_id` and `sys_claim_*`. Do not send scope fields in the request. Set `inspectEngine` to true to request PostgreSQL `EXPLAIN`. Check `checks.ENGINE_INSPECTION` separately. A valid plan does not prove a business calculation is correct.

### Resolve an object and propose relationships

Give the steward DISCOVER on the exact owning tables first. For example, add both `public.sample_orders` and `public.sample_lines` to the grant in the local walkthrough.

```bash
CONN="$WS/connections/pg_local"
api -G "$CONN/resolve" --data-urlencode 'name=public.sample_orders_pkey'
api "$CONN/relationships" -d '{"orders":"public.sample_orders","lines":"public.sample_lines"}'
```

An unqualified name with several permitted matches returns `CLARIFICATION_REQUIRED`. An index resolves to its table. For identifiers containing dots, use component quotes such as `public."Order.History"`. A view can be inspected but cannot be bound in this slice.

The local fixture has no declared FK and may produce an empty list. The [G4 fixture](src/test/java/com/translator/query/G4KnowledgeIntegrationTest.java) covers ordered composite foreign keys and a conservative name/type inference rule. Review the evidence, then PUT the chosen candidate's `spec` into `/catalog/documents/RELATIONSHIP/{proposalId}` using logical IDs matching the published sources. Follow the usual review, publish and bind flow. A uniqueness claim must cover a full primary key on the unique side.

### Enable model-backed features explicitly

V8 defaults all AI features to disabled. The local fixture still supports discovery, structured compilation and lexical search. Live requests can incur provider charges. The [deterministic test setup](src/test/java/com/translator/query/CatalogFixture.java) demonstrates the policy rows without making paid calls.

| Task and primary route ID | Required flags | Additional setup |
| --- | --- | --- |
| `INTENT` | `ai.intent` and provider flag | Authorized catalog binding and RAG search |
| `DESCRIPTION` | `ai.description` and provider flag | Approved PUBLIC field and GENERATE access |
| `EMBEDDING` | `ai.embedding` and `ai.openai` | One active L2 embedding profile matching provider, model and output dimensions |

1. Use `POST /admin/providers` under the workspace URL to register OPENAI at `https://api.openai.com/v1` or ANTHROPIC at `https://api.anthropic.com`. Enable the corresponding `ai.openai` or `ai.anthropic` feature and task feature in workspace policy. Tenant restrictions still apply.
2. Provision an enabled `tenant_provider_credentials` row for the current workspace, tenant and provider. The local adapter accepts an environment reference such as `env:TRANSLATOR_AI_DEMO_OPENAI`. Set the variable in the service process. Keep actual keys out of routes, HTTP requests and SQL scripts. Credentials, feature rows and embedding profiles currently require administrative provisioning.
3. Use `POST /admin/llm-routes` with `routeId` and `taskKind` from the table, an enabled `providerId`, an approved `modelId`, `deadlineSeconds` from 1 to 60 and `active: true`. The newest version must be active. For chat, optional `fallbackRoute` must identify another active route for the same task with its exact version, for example `backup@1`. No fallback chains or embedding fallback.

To draft a column explanation after binding, run the following request.

```bash
api -X POST "$CONN/descriptions?source=src_public_sample_orders&field=status&expectedRevision=0"
api "$WS/catalog/documents"
```

The service uses reviewed logical field metadata and human notes from the active snapshot. It stores a separate AI draft, uncertainties and provenance. The response gives the draft revision. Review it through the document API before publication.

### Add a business definition and ask a question

Workspace uploads require `STEWARD` or `WORKSPACE_ADMIN`. New documents grant search access to their creator. Other readers need explicit entries in `workspace_document_grants` or `tenant_document_grants`. Send UTF-8 text in JSON using `text/plain` or `text/markdown` up to 20 MiB. Only the owner can update an existing document. V9 stores the original text with each new version. Legacy chunks retain their original references.

```bash
api "$WS/documents" -d '{
  "documentId":"sales_terms", "title":"Gross sales", "mediaType":"text/markdown",
  "text":"Gross sales means SUM(order_total) from src_public_sample_orders before refunds. Group by status."
}'
# Optional after enabling embeddings. Repeat while the response has more=true.
# api -X POST "$WS/documents/sales_terms/index"
api "$WS/rag/search" -d '{"query":"gross sales","limit":5}'
api "$WS/queries/ask" -d '{
  "connectionId":"pg_local", "question":"Show gross sales by status.", "inspectEngine":false
}'
```

Treat the English question as an example. The model can return a different interpretation or fail to find sufficient context. Review the retrieved definition before using model output. Search returns an object with `mode`, `profile` and `hits`. Clients that previously consumed an array should read `hits`. Without a compatible authorized index the mode is `LEXICAL_ONLY`. With one, `HYBRID` combines exact names, PostgreSQL text ranking and pgvector cosine ranking. Indexing handles up to 16 chunks per call. Reindex after a route, model, dimension or profile change. Private uploads use `POST /tenant/documents/{id}/index`. A document can guide interpretation but cannot grant access or approve a join.

| Result | What to do |
| --- | --- |
| `READY` | Review SQL, citations and checks. No result rows have been fetched. |
| `CLARIFICATION_REQUIRED` | Correct unknown sources, aliases or missing grouping keys. |
| `UNSUPPORTED` | Revisit the measure grain or join path. |
| `DENIED` or HTTP 403 | Check policy, grants, credentials and the latest binding with the administrator. |
| `INSPECTION_UNAVAILABLE` | Check the inspection flag, timeout or destination availability. No SQL is returned. |
| `VALIDATION_FAILED` | Review the inspection failure and destination schema before retrying. |

### Reading the generated plan

Both `/queries/compile` and `/queries/ask` return an `interpretation` on READY. For a request to count paid orders by status, check that the projections include `COUNT(*)`, the grouping includes status, and the filter placeholder maps to `paid` in `userParameters`. The limit reflects the catalog cap. The SQL also includes mandatory policies. Reserved parameter values stay on the server. No row count has been computed.

Typed compilation makes zero model calls. Asking a question uses one intent call and at most one approved fallback on provider failure. The server can unwrap one JSON code fence locally. Invalid output requires clarification or fails policy checks. Correct the request explicitly to change its meaning.

### Opt-in release check

Run the following with Docker available and authorized provider keys supplied through the environment as `TRANSLATOR_AI_OPENAI` and `TRANSLATOR_AI_ANTHROPIC`. Set `TRANSLATOR_AI_OPENAI_MODEL` and `TRANSLATOR_AI_ANTHROPIC_MODEL` to the exact approved model IDs.

```sh
TRANSLATOR_QUALIFY_LIVE=true mvn -B -Dtest=LiveProviderQualificationIT test
```

This sends a synthetic orders question through each real Spring AI client, with fallback and embeddings disabled. Charges may apply. Require two passing cases with zero skips and retain the provider, model, route and prompt versions from the output. Repeat after changes to those settings. Ordinary `mvn test` excludes this check. Keep unqualified providers disabled.

After the two-provider smoke check and steward review of the corpus, the full synthetic evaluation can be run separately for each approved model. Each command can incur 60 paid intent calls. Only run with the corresponding key and model environment variables set.

```bash
TRANSLATOR_QUALIFY_LIVE=true mvn -B -Dtest=G6JourneyIntegrationTest -Dg6.provider=OPENAI test
TRANSLATOR_QUALIFY_LIVE=true mvn -B -Dtest=G6JourneyIntegrationTest -Dg6.provider=ANTHROPIC test
```

Require zero skips. Archive `target/g6-OPENAI.json` and `target/g6-ANTHROPIC.json` with the tested commit and model versions. Live providers receive the question and approved context only. The runner flags every mismatch for review, including alternative refusal statuses. Review the actual interpretation and both result sets before accepting a semantically equivalent alternative. Track the 90% quality targets separately from mandatory isolation and correctness checks.

## Troubleshooting

- **401 on `/api/v1/context`** — Check the token, issuer and expiry. A running Keycloak container alone does not create the realm.
- **404 on a workspace URL** — Compare the path with the workspace reported by `/api/v1/context`.
- **403 after a schema change** — Check the highest binding version. A revoked or drifted version blocks older active mappings. Review and publish a new verified binding.
- **Generation works but inspection does not** — Check the flag, separate inspection grant and credential. Sharing requires both `SHARED_LOGICAL` and `dedicated_only=false` on the workspace credential. A disabled tenant credential blocks fallback.

## Scope and references

The experimental analytical and MCP integrations require separate qualification before enablement. MCP context uses the verified JWT. The contribution calculator is available only as a Java utility. Graph-backed retrieval and additional production dialects remain planned. Live chat model qualification belongs to G5 and G6. See the [remediation checklist](docs/POSTGRESQL_REMEDIATION_PATCH_v2.1.1.md), [PRD](docs/PRD.md), [architecture](docs/ARCHITECTURE.md) and [Java component blueprint](docs/JAVA_COMPONENT_BLUEPRINT.md).

Maintainer — navneet.prabhakar
