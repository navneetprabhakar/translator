# AGENTS.md

Guidance for coding agents working in `governed-query-platform`.

## Build & Verification

- **Compile main and test sources:** `mvn test-compile`
- **Run test suite:** `mvn test`
  - Unit and `@WebMvcTest` suites run locally without external services.
  - `RlsIsolationIntegrationTest` and `P2P3PostgresIntegrationTest` use `@Testcontainers(disabledWithoutDocker = true)` and are skipped when Docker is unavailable. Note this accurately when reporting test results.
- **Target Java version:** Java 21 (`pom.xml`), Spring Boot `4.2.0`, Spring AI `2.1.0`.

## Architecture & Coding Conventions

- **Persistence:** Use Spring JDBC (`JdbcClient`) with explicit SQL and Flyway migrations under `src/main/resources/db/migration/`. Do not introduce JPA/Hibernate.
- **Database Migrations:** Add new schema changes as sequentially versioned Flyway SQL files (`V4__...`). Any workspace- or tenant-scoped table must enable `FORCE ROW LEVEL SECURITY` matching `V1__p1_foundation.sql`–`V3__p3_query_contracts.sql`.
- **Models & DI:** Prefer immutable Java `record` types for DTOs, query IR, catalog specs, and security contexts; use constructor injection for Spring components.
- **Javadoc Author Tag:** Include `@author navneet.prabhakar` in the class/interface/enum/record Javadoc of every `.java` file.
- **Reference Docs:** Keep changes aligned with `docs/PRD.md`, `docs/ARCHITECTURE.md`, and `docs/JAVA_COMPONENT_BLUEPRINT.md`.

## Non-Negotiable Security & Governance Invariants

1. **Server-Owned Tenancy & Scope (`workspace_id`, `tenant_id`):**
   - `RequestSecurityContext` is resolved exclusively by `SecurityContextResolver` from verified JWT claims (`workspace_id`, `tenant_id`, `sub`, `roles`, `pii_tier`, etc.).
   - Never accept `workspace_id`, `tenant_id`, or `scopeId` from LLM tool arguments or untrusted request bodies/headers.
   - Controllers must verify path `workspaceId` against `ctx.workspaceId()` and fail closed with `HttpStatus.NOT_FOUND` on mismatch.
2. **Forced Row-Level Security (RLS):**
   - Runtime database access must run inside `ScopedTransactionExecutor` so PostgreSQL transaction-local settings are bound for every pooled connection under the non-superuser `translator_app` role (see `docker/postgres/init-roles.sql`).
3. **No Raw LLM SQL Execution or Bypass:**
   - Natural-language requests (`NaturalLanguageQueryService`) must resolve to a typed `StructuredQueryIntent` and compile deterministically through `PostgresQueryCompiler` (`QueryGenerationService`) into parameterized SQL and a `QueryArtifact`.
   - Never allow raw LLM-generated SQL to bypass `QueryContract` validation, column access policies (`FORBIDDEN`, `FILTER_ONLY`, `MASKED`), join grain rules, or mandatory RLS predicates.
4. **Read-Only Warehouse Connector Guardrails:**
   - `PostgresReadOnlyConnector` must continue rejecting multi-statement SQL, DML/DDL, and `EXPLAIN ANALYZE`; keep identifier quoting and parameter placeholder validation isolated in `WarehouseDialect` (`PostgresWarehouseDialect`).
5. **Knowledge & Scope Isolation:**
   - Keep `DRAFT` catalog documents isolated from compiled `CatalogSnapshot` search.
   - Keep workspace (`W`) and tenant (`WT`) RAG documents strictly separated in `DocumentIngestionService` and `HybridRagService`.
