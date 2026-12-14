package com.translator.query;

import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.gateway.*;
import com.translator.provider.ProviderGateway;
import com.translator.provider.ProviderPolicy;
import com.translator.onboarding.*;
import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.HybridRagService;
import com.translator.rag.VectorIndex;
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
abstract class CatalogFixture {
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
        admin.sql("""
                UPDATE feature_definitions SET default_enabled=true WHERE feature_key LIKE 'ai.%';
                INSERT INTO provider_configs(workspace_id,provider_id,provider,endpoint_url) VALUES
                  ('ws_1','one','OPENAI','https://api.openai.com/v1'),('ws_1','two','ANTHROPIC','https://api.anthropic.com');
                INSERT INTO tenant_provider_credentials(workspace_id,tenant_id,provider_id,secret_ref) VALUES
                  ('ws_1','ten_1','one','env:TRANSLATOR_AI_ONE'),('ws_1','ten_1','two','env:TRANSLATOR_AI_TWO');
                INSERT INTO llm_routes(workspace_id,route_id,version,task_kind,provider_id,model_id,fallback_route) VALUES
                  ('ws_1','INTENT',1,'INTENT','one','synthetic','backup@1'),
                  ('ws_1','backup',1,'INTENT','two','other',null),
                  ('ws_1','DESCRIPTION',1,'DESCRIPTION','one','synthetic',null),
                  ('ws_1','EMBEDDING',1,'EMBEDDING','one','vectors',null);
                INSERT INTO embedding_profiles(workspace_id,profile_id,version,provider_id,model_id,dimensions)
                  VALUES ('ws_1','local',1,'one','vectors',3)
                """).update();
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
        configure((route,prompt,input,timeout) -> { throw new AssertionError("Unexpected model call"); });
    }

    static void configure(ProviderGateway.Transport client) {
        var gateway=new ProviderGateway(policy(),client);
        var vectors=new VectorIndex(jdbc,tx,gateway,new FeatureFlagService(jdbc,tx));
        var rag=new HybridRagService(jdbc,tx,vectors);
        var resolver = new SecurityContextResolver(new PrincipalDirectory(jdbc,tx),ISSUER,"translator");
        var dialect=new PostgresWarehouseDialect();
        queries = new QueryGenerationService(repo,new PostgresQueryCompiler(dialect),new FeatureFlagService(jdbc,tx),
                registry,jdbc,tx,JSON,new NaturalLanguageQueryService(rag,gateway,JSON));
        mvc = MockMvcBuilders.standaloneSetup(
                new GrantController(resolver,new AccessLedger(jdbc,tx),tx,jdbc,dialect),
                new CatalogController(resolver,sync,repo,new DocumentIngestionService(jdbc,tx),rag),
                new KnowledgeController(resolver,new CatalogSuggestions(registry,repo,gateway,JSON),vectors),
                new QueryController(resolver,queries)).build();
    }

    static ProviderPolicy policy() {
        return new ProviderPolicy(jdbc,tx,new FeatureFlagService(jdbc,tx),JSON,false);
    }

    static ProviderGateway.Reply textReply(String text) {
        var reply = new org.springframework.ai.chat.model.ChatResponse(List.of(
                new org.springframework.ai.chat.model.Generation(new org.springframework.ai.chat.messages.AssistantMessage(text))));
        return new ProviderGateway.Reply(reply,null,17);
    }

    @AfterAll
    static void close() { if (registry!=null) registry.close(); }

    static JsonNode call(MockHttpServletRequestBuilder request, Object body, int code) throws Exception {
        if (body!=null) request.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(body));
        var response = mvc.perform(request.principal(user)).andExpect(status().is(code)).andReturn().getResponse();
        return JSON.readTree(response.getContentAsByteArray());
    }

    static void publishOrders() throws Exception {
        call(put(CONNECTION+"/grants/usr_1/DISCOVER"),Map.of("objects",List.of("public.sample_orders")),204);
        call(put(CONNECTION+"/grants/usr_1/GENERATE"),Map.of("objects",List.of("orders")),204);
        call(post(CONNECTION+"/sync"),null,200);
        var direct=new RlsPolicySpec(RlsMode.DIRECT_COLUMN,"tenant_id",null,null,null);
        approve("WORKSPACE_POLICY/default",new WorkspacePolicySpec("POSTGRES",true,10,100));
        approve("DATA_SOURCE/orders",new DataSourceSpec("orders","orders","TABLE",
                List.of(text("order_id",true),text("tenant_id",false),text("status",false)),direct,null,null,null));
        var revision=call(post(BASE+"/catalog/publish?expectedVersion=0"),null,200).get("catalog").get("catalogRevision").asString();
        call(put(CONNECTION+"/binding"),new CatalogSyncService.BindingRequest(0,revision,
                Map.of("orders","public.sample_orders")),200);
    }

    static void approve(String path, Object spec) throws Exception {
        assertThat(call(put(DOCS+path),Map.of("expectedRevision",0,"spec",spec),200).asInt()).isOne();
        call(post(DOCS+path+"/1/review"),Map.of("decision","APPROVE"),204);
    }

    static FieldSpec text(String name, boolean primary) {
        return new FieldSpec(name,"text","STRING",false,primary,
                name.equals("tenant_id") ? AccessPolicy.FILTER_ONLY : AccessPolicy.PUBLIC,name);
    }

}
