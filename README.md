# Governed Query Platform (`governed-query-platform`)

A Java 21 / Spring Boot multi-tenant Text-to-SQL and governed query-generation platform. Deterministic Java code enforces authentication, PostgreSQL Row-Level Security (RLS), catalog compilation, and parameterized query generation, while LLMs are restricted to intent resolution against scoped knowledge.

## Tech Stack

- **Language & Runtime:** Java 21
- **Framework:** Spring Boot `4.2.0` (Web MVC, JDBC / `JdbcClient`, Security OAuth2 Resource Server, Validation, Actuator)
- **AI Integration:** Spring AI `2.1.0` (OpenAI & Anthropic model starters)
- **Database & Migrations:** PostgreSQL (`pgvector/pgvector:pg17`) + Flyway (`V1`–`V3`)
- **Testing:** JUnit 5, AssertJ, Spring `@WebMvcTest`, Testcontainers PostgreSQL

## Project Structure

```text
src/main/java/com/translator/
├── TranslatorApplication.java          # Spring Boot entry point
├── connector/                          # WarehouseConnector & WarehouseDialect SPIs + PostgreSQL adapter
├── gateway/                            # REST controllers, SecurityConfig, JWT SecurityContextResolver
├── onboarding/                         # Schema sync, catalog authoring repository, deterministic SemanticCompiler
├── query/                              # Typed Query-IR (QueryContract), PostgresQueryCompiler, NL ask flow
├── rag/                                # Bounded W/WT document ingestion & scoped RRF hybrid search
├── runtime/                            # Spring AI ToolContext / returnDirect verification helper
└── state/
    ├── repository/                     # Connection profiles and layered FeatureFlagService
    └── security/                       # PiiTier, RequestSecurityContext, ScopedTransactionExecutor (RLS)

src/main/resources/
├── application.yml                     # Runtime configuration & env var defaults
└── db/migration/
    ├── V1__p1_foundation.sql           # Tenancy, credentials, flags, audit tables, forced RLS
    ├── V2__p2_discovery_and_rag.sql    # Schema sync, catalog snapshots, pgvector RAG tables, forced RLS
    └── V3__p3_query_contracts.sql      # Request scopes, QueryContracts, QueryArtifacts, forced RLS
```

Further design documentation is available in:
- [docs/PRD.md](docs/PRD.md)
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- [docs/JAVA_COMPONENT_BLUEPRINT.md](docs/JAVA_COMPONENT_BLUEPRINT.md)

## Getting Started

### 1. Start Local Infrastructure

Docker Compose starts PostgreSQL (`pgvector/pgvector:pg17` on port `5432`, initialized with the non-superuser `translator_app` role via `docker/postgres/init-roles.sql`) and Keycloak (`26.0` on port `8180`):

```bash
docker compose up -d
```

### 2. Configuration

Defaults in `src/main/resources/application.yml` can be overridden via environment variables:

| Variable | Default | Purpose |
| --- | --- | --- |
| `DB_URL` | `jdbc:postgresql://localhost:5432/translator` | Application JDBC URL |
| `DB_USERNAME` | `translator_app` | Non-superuser runtime DB user (subject to `FORCE ROW LEVEL SECURITY`) |
| `DB_PASSWORD` | `translator_app_dev` | Runtime DB password |
| `FLYWAY_USER` | `translator_admin` | Flyway migration user |
| `FLYWAY_PASSWORD` | `translator_admin_dev` | Flyway migration password |
| `OIDC_ISSUER_URI` | `http://localhost:8180/realms/translator` | OAuth2 JWT issuer URI |
| `DEV_HEADER_AUTH_ENABLED` | `false` | Enables HTTP Basic instead of JWT for local dev when `true` |
| `OPENAI_API_KEY` | `disabled-local-key` | OpenAI API key for Spring AI |
| `ANTHROPIC_API_KEY` | `disabled-local-key` | Anthropic API key for Spring AI |

### 3. Build & Run

```bash
mvn spring-boot:run
```

### 4. Run Tests

```bash
mvn test
```

Unit and `@WebMvcTest` security tests run without Docker. PostgreSQL Testcontainers integration suites (`RlsIsolationIntegrationTest`, `P2P3PostgresIntegrationTest`) use `@Testcontainers(disabledWithoutDocker = true)` and run automatically when Docker is available.

## REST API Overview

All `/api/**` endpoints require authentication (stateless OAuth2 JWT by default); `/actuator/health` and `/actuator/info` are permitted.

### Gateway & Connections (`WorkspaceController` — `/api/v1`)
- `GET /api/v1/context` — Resolve and return the verified `RequestSecurityContext`
- `GET /api/v1/workspaces/{workspaceId}/connections` — List workspace connection profiles
- `POST /api/v1/workspaces/{workspaceId}/connections` — Create/upsert a connection profile (`WORKSPACE_ADMIN` required)
- `GET /api/v1/workspaces/{workspaceId}/connections/{connectionId}/schema` — Introspect warehouse schema (feature-flagged via `discovery.schema_sync`)

### Catalog & Scoped RAG (`CatalogController` — `/api/v1/workspaces/{workspaceId}`)
- `POST /api/v1/workspaces/{workspaceId}/connections/{connectionId}/sync` — Sync schema metadata (steward/admin)
- `POST /api/v1/workspaces/{workspaceId}/catalog/publish` — Compile and publish a deterministic `CatalogSnapshot` (steward/admin)
- `POST /api/v1/workspaces/{workspaceId}/documents` — Ingest workspace-scoped (`W`) document (steward/admin)
- `POST /api/v1/workspaces/{workspaceId}/rag/search` — Scoped hybrid RAG search (RRF, `k = 60`)

### Query Generation (`QueryController` — `/api/v1/workspaces/{workspaceId}/queries`)
- `POST /api/v1/workspaces/{workspaceId}/queries/compile` — Compile a `StructuredQueryIntent` into a `QueryArtifact`
- `POST /api/v1/workspaces/{workspaceId}/queries/ask` — Resolve natural language via scoped RAG + LLM into `StructuredQueryIntent` and compile into a `QueryArtifact`

## Author

- `navneet.prabhakar`
