package com.translator.query;

import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.gateway.*;
import com.translator.onboarding.*;
import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.HybridRagService;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs the HTTP authoring lifecycle with real scoped JDBC, directory membership and metadata.
 * @author navneet.prabhakar
 */
@Testcontainers(disabledWithoutDocker = true)
class G3CatalogIntegrationTest {
    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("pgvector/pgvector:pg17").withDatabaseName("translator");
    static final String BASE = "/api/v1/workspaces/ws_1";
    static final String CONNECTION = BASE + "/connections/pg_local";
    static final String DOCS = BASE + "/catalog/documents/";
    static final String ISSUER = "http://localhost:8180/realms/translator";
    static final JsonMapper JSON = JsonMapper.builder().build();
    static JdbcClient admin, jdbc;
    static ScopedTransactionExecutor tx;
    static DestinationConnectionRegistry registry;
    static CatalogAuthoringRepository repo;
    static CatalogSyncService sync;
    static RequestSecurityContext ctx;
    static JwtAuthenticationToken user;
    static MockMvc mvc;
    static QueryGenerationService queries;

    @BeforeAll
    static void setup() throws Exception {
        var db = new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        admin = JdbcClient.create(db);
        admin.sql("CREATE ROLE translator_app LOGIN PASSWORD 'fixture'").update();
        Flyway.configure().dataSource(db).target("4").load().migrate();
        String seed = Files.readString(Path.of("docker/postgres/bootstrap-local.sql"))
                .replace(":'subject'","'local'").replace("localhost:5432",PG.getHost()+":"+PG.getMappedPort(5432));
        admin.sql(seed).update();
        admin.sql("""
                INSERT INTO workspaces(workspace_id,name,status) VALUES ('legacy','Legacy','ACTIVE');
                INSERT INTO catalog_documents(workspace_id,doc_kind,doc_id,latest_revision)
                    VALUES ('legacy','DATA_SOURCE','old',2);
                INSERT INTO catalog_document_versions(workspace_id,doc_kind,doc_id,revision,status,spec,spec_hash,created_by)
                    VALUES ('legacy','DATA_SOURCE','old',1,'APPROVED','{}','hash','usr_1'),
                           ('legacy','DATA_SOURCE','old',2,'DRAFT','{}','hash','usr_1');
                INSERT INTO schema_sync_runs(workspace_id,sync_id,connection_id,source_fingerprint,coverage,status)
                    VALUES ('ws_1','old','pg_local','old','FULL','SUCCEEDED');
                INSERT INTO schema_observations(workspace_id,sync_id,source_id,fqn,object_kind,payload)
                    VALUES ('ws_1','old','orders','private.orders','TABLE','{}');
                """).update();
        Flyway.configure().dataSource(db).load().migrate();
        admin.sql(seed).update();
        var app = new DriverManagerDataSource(PG.getJdbcUrl(),"translator_app","fixture");
        jdbc = JdbcClient.create(app);
        tx = new ScopedTransactionExecutor(jdbc,new DataSourceTransactionManager(app));
        var dialect = new PostgresWarehouseDialect();
        registry = new DestinationConnectionRegistry(new ConnectionProfileRepository(jdbc,tx),jdbc,tx,dialect,
                Set.of("localhost","127.0.0.1"));
        repo = new CatalogAuthoringRepository(jdbc,tx,new SemanticCompilerService(JSON),JSON);
        sync = new CatalogSyncService(registry,repo,jdbc,tx,JSON);
        var resolver = new SecurityContextResolver(new PrincipalDirectory(jdbc,tx),ISSUER,"translator");
        var jwt = Jwt.withTokenValue("local").header("alg","RS256").issuer(ISSUER).subject("local")
                .audience(List.of("translator")).claim("workspace_id","ws_1").claim("tenant_id","ten_1")
                .claim("roles",List.of("WORKSPACE_ADMIN")).claim("policy_revision",1)
                .expiresAt(Instant.now().plusSeconds(600)).build();
        user = new JwtAuthenticationToken(jwt,List.of());
        ctx = resolver.fromJwt(jwt);
        queries = new QueryGenerationService(repo,new PostgresQueryCompiler(dialect),new FeatureFlagService(jdbc,tx),
                registry,jdbc,tx,JSON);
        mvc = MockMvcBuilders.standaloneSetup(
                new GrantController(resolver,new AccessLedger(jdbc,tx),tx,jdbc,dialect),
                new CatalogController(resolver,sync,repo,new DocumentIngestionService(jdbc,tx),new HybridRagService(jdbc,tx)),
                new QueryController(resolver,queries,null)).build();
    }

    @AfterAll
    static void close() { if (registry!=null) registry.close(); }

    static JsonNode call(MockHttpServletRequestBuilder request, Object body, int code) throws Exception {
        if (body!=null) request.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(body));
        var response = mvc.perform(request.principal(user)).andExpect(status().is(code)).andReturn().getResponse();
        return JSON.readTree(response.getContentAsByteArray());
    }

    static void approve(String path, Object spec) throws Exception {
        assertThat(call(put(DOCS+path),Map.of("expectedRevision",0,"spec",spec),200).asInt()).isOne();
        call(post(DOCS+path+"/1/review"),Map.of("decision","APPROVE"),204);
    }

    static FieldSpec text(String name, boolean primary) {
        return new FieldSpec(name,"text","STRING",false,primary,
                name.equals("tenant_id") ? AccessPolicy.FILTER_ONLY : AccessPolicy.PUBLIC,name);
    }

    @Test
    void preservesLegacyRowsWithoutGuessingTenant() {
        var legacy = repo.documents("legacy",null,null).getFirst();
        assertThat(legacy.approvedRevision()).isOne();
        assertThat(legacy.validity()).isEqualTo("REVIEW_REQUIRED");
        assertThat(legacy.revision()).isEqualTo(2);
        assertThat(admin.sql("SELECT fqn FROM schema_observations WHERE sync_id='old' AND tenant_id IS NULL")
                .query(String.class).single()).isEqualTo("private.orders");
        assertThat(tx.inTenantScope(ctx,true,() -> jdbc.sql("SELECT count(*) FROM schema_observations WHERE sync_id='old'")
                .query(Integer.class).single())).isZero();
    }

    @Test
    void failedDiscoveryIsDurable() {
        assertThatThrownBy(() -> sync.syncSchema(ctx,"pg_local","absent")).isInstanceOf(AccessDeniedException.class);
        assertThat(tx.inTenantScope(ctx,true,() -> jdbc.sql("SELECT status FROM schema_sync_runs WHERE requested_schema='absent'")
                .query(String.class).single())).isEqualTo("FAILED");
    }

    @Test
    void onboardReviewPublishAndInvalidate() throws Exception {
        call(put(CONNECTION+"/grants/usr_1/DISCOVER"),Map.of("objects",List.of("public.sample_orders","public.sample_lines")),204);
        call(put(CONNECTION+"/grants/usr_1/GENERATE"),Map.of("objects",List.of("orders","lines")),204);
        admin.sql("COMMENT ON COLUMN public.sample_orders.status IS 'Native order state'").update();
        var first = call(post(CONNECTION+"/sync"),null,200);
        assertThat(first.toString()).contains("Native order state","numeric(12,2)");
        assertThat(first.get("tablesSynced").asInt()).isEqualTo(2);
        assertThat(call(post(CONNECTION+"/sync"),null,200).get("observationIds")).isEqualTo(first.get("observationIds"));
        // Fail after one observation. The transaction must leave no partial rows behind.
        admin.sql("ALTER TABLE schema_observations ADD CONSTRAINT fixture_failure CHECK (fqn <> 'public.sample_orders') NOT VALID").update();
        try {
            assertThatThrownBy(() -> sync.syncSchema(ctx,"pg_local","public"))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(admin.sql("""
                    SELECT count(*) FROM schema_sync_runs r WHERE status='FAILED' AND requested_schema='public'
                     AND NOT EXISTS (SELECT FROM schema_observations o WHERE o.sync_id=r.sync_id)
                    """).query(Integer.class).single()).isOne();
        } finally {
            admin.sql("ALTER TABLE schema_observations DROP CONSTRAINT fixture_failure").update();
        }
        assertThat(call(get(BASE+"/catalog/documents"),null,200).size()).isZero();
        assertThat(call(post(BASE+"/catalog/publish?expectedVersion=0"),null,200).get("success").asBoolean()).isFalse();
        assertThat(call(get(BASE+"/catalog/builds"),null,200).toString()).contains("FAILED");
        approve("WORKSPACE_POLICY/default",new WorkspacePolicySpec("POSTGRES",true,20,100));
        var policy = new RlsPolicySpec(RlsMode.DIRECT_COLUMN,"tenant_id",null,null,null);
        var orders = new DataSourceSpec("orders","private.orders","TABLE",
                List.of(text("order_id",true),text("tenant_id",false),text("status",false)),policy,null,null,null);
        approve("DATA_SOURCE/orders",orders);
        approve("DATA_SOURCE/lines",new DataSourceSpec("lines","private.lines","TABLE",
                List.of(text("line_id",true),text("tenant_id",false),text("order_id",false)),policy,null,null,null));
        approve("RELATIONSHIP/parent",new AcceptedRelationship("parent","lines","orders","INNER","order_id","order_id",
                Cardinality.MANY_TO_ONE));
        approve("DESCRIPTION/state",new CatalogAuthoringRepository.Description("orders","status","HUMAN","purchase state"));
        var proposal = new CatalogAuthoringRepository.Description("orders","status","AI_DRAFT","unreviewed");
        call(put(DOCS+"DESCRIPTION/state"),Map.of("expectedRevision",1,"spec",proposal),200);
        call(post(DOCS+"DESCRIPTION/state/1/review"),Map.of("decision","APPROVE"),409);
        call(post(DOCS+"DESCRIPTION/state/2/review"),Map.of("decision","REJECT"),204);
        call(put(DOCS+"DATA_SOURCE/orders"),Map.of("expectedRevision",1,"spec",orders),200);
        call(put(DOCS+"DATA_SOURCE/orders"),Map.of("expectedRevision",1,"spec",orders),409);
        var versions = call(get(DOCS+"DATA_SOURCE/orders"),null,200);
        assertThat(versions.get(0).get("approvedRevision").asInt()).isOne();
        assertThat(versions.toString()).doesNotContain("private.orders");
        try (var workers = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> publish = () -> mvc.perform(post(BASE+"/catalog/publish?expectedVersion=0")
                    .principal(user)).andReturn().getResponse().getStatus();
            var outcomes = workers.invokeAll(List.of(publish,publish));
            assertThat(List.of(outcomes.getFirst().get(),outcomes.getLast().get())).containsExactlyInAnyOrder(200,409);
        }
        String revision = call(get(BASE+"/catalog/head"),null,200).get("revision").asString();
        assertThat(repo.loadActiveSnapshot("ws_1").orElseThrow().relationships()).hasSize(1);
        assertThat(admin.sql("SELECT content_text FROM catalog_search_index WHERE item_id='orders'").query(String.class).single())
                .contains("purchase state").doesNotContain("unreviewed","private.orders");
        var binding = new CatalogSyncService.BindingRequest(0,revision,
                Map.of("orders","public.sample_orders","lines","public.sample_lines"));
        call(put(CONNECTION+"/binding"),binding,200);
        call(put(CONNECTION+"/binding"),binding,409);
        assertThat(call(get(CONNECTION+"/binding"),null,200).get("version").asInt()).isOne();
        var query = Map.of("connectionId","pg_local","intent",Map.of("primarySourceId","orders",
                "select",List.of(Map.of("column","status"))));
        assertThat(call(post(BASE+"/queries/compile"),query,200).get("status").asString()).isEqualTo("READY");
        call(post(BASE+"/tenant/documents"),Map.of("documentId","glossary","title","Terms","mediaType","text/plain",
                "text","Paid orders"),201);
        admin.sql("REVOKE SELECT ON public.sample_orders FROM local_demo_reader").update();
        assertThat(call(post(CONNECTION+"/sync"),null,200).get("coverage").asString()).isEqualTo("PARTIAL");
        assertThat(registry.authorize(ctx,"pg_local",false).mappings()).containsKey("orders");
        admin.sql("GRANT SELECT ON public.sample_orders TO local_demo_reader; ALTER TABLE sample_orders ADD COLUMN sensitive text").update();
        call(post(CONNECTION+"/sync"),null,200);
        assertThat(registry.authorize(ctx,"pg_local",false).mappings()).containsOnlyKeys("lines");
        call(put(CONNECTION+"/binding"),new CatalogSyncService.BindingRequest(1,revision,binding.mappings()),200);
        assertThat(repo.loadActiveSnapshot("ws_1").orElseThrow().sources().get("orders").findField("sensitive")).isNull();
        admin.sql("ALTER TABLE sample_lines DROP CONSTRAINT sample_lines_pkey").update();
        call(post(CONNECTION+"/sync"),null,200);
        assertThat(registry.authorize(ctx,"pg_local",false).mappings()).containsOnlyKeys("orders");
        call(put(CONNECTION+"/binding"),new CatalogSyncService.BindingRequest(2,revision,binding.mappings()),409);
        admin.sql("ALTER TABLE sample_lines ADD PRIMARY KEY(line_id)").update();
        call(post(CONNECTION+"/sync"),null,200);
        assertThat(registry.authorize(ctx,"pg_local",false).mappings()).containsOnlyKeys("orders");
        var pin = queries.pin(ctx,"pg_local",false);
        var intent = new QueryContractModels.StructuredQueryIntent("orders",null,
                List.of(new QueryContractModels.SelectItem(null,"status",null,null)),null,null,null,null);
        call(post(DOCS+"DESCRIPTION/state/1/review"),Map.of("decision","REVOKE"),204);
        assertThatThrownBy(() -> queries.generate(ctx,"pg_local",intent,false,pin)).isInstanceOf(AccessDeniedException.class);
        assertThat(repo.loadActiveSnapshot("ws_1")).isEmpty();
        call(put(DOCS+"DESCRIPTION/state"),Map.of("expectedRevision",2,"spec",
                new CatalogAuthoringRepository.Description("orders","status","HUMAN","reviewed status")),200);
        call(post(DOCS+"DESCRIPTION/state/3/review"),Map.of("decision","APPROVE"),204);
        var replacement = call(post(BASE+"/catalog/publish?expectedVersion=1"),null,200);
        revision = replacement.get("catalog").get("catalogRevision").asString();
        assertThat(revision).isNotEqualTo(binding.catalogRevision());
        assertThatThrownBy(() -> registry.authorize(ctx,"pg_local",false)).isInstanceOf(AccessDeniedException.class);
        call(put(CONNECTION+"/binding"),new CatalogSyncService.BindingRequest(2,revision,binding.mappings()),200);
        admin.sql("ALTER TABLE sample_orders ALTER COLUMN status TYPE varchar(40); DROP TABLE sample_lines").update();
        assertThat(call(post(CONNECTION+"/sync"),null,200).get("missing").toString()).contains("public.sample_lines");
        assertThatThrownBy(() -> registry.authorize(ctx,"pg_local",false)).isInstanceOf(AccessDeniedException.class);
        call(put(CONNECTION+"/binding"),new CatalogSyncService.BindingRequest(3,revision,Map.of("orders","public.sample_orders")),409);
        call(post(DOCS+"DATA_SOURCE/orders/1/review"),Map.of("decision","REVOKE"),204);
        assertThat(repo.loadActiveSnapshot("ws_1")).isEmpty();
        call(put(CONNECTION+"/binding"),new CatalogSyncService.BindingRequest(3,revision,Map.of()),200);
        assertThat(call(get(CONNECTION+"/binding"),null,200).get("status").asString()).isEqualTo("REVOKED");
        assertThat(call(post(BASE+"/catalog/publish?expectedVersion=2"),null,200).get("success").asBoolean()).isFalse();
        assertThat(repo.head("ws_1").revision()).isEqualTo(revision);
    }
}
