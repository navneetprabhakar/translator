package com.translator.query;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.translator.analysis.MetricsAnalyserService;
import com.translator.execution.*;
import com.translator.gateway.AgentController;
import com.translator.mcp.GovernedMcpTools;
import com.translator.mcp.McpSecurityContextExtractor;
import com.translator.runtime.*;
import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.onboarding.CatalogSyncService.BindingRequest;
import com.translator.provider.ProviderGateway;
import com.translator.provider.SpringTransport;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;

import static com.translator.query.CatalogFixture.*;
import static com.translator.onboarding.CatalogSpecModels.AccessPolicy.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Signed HTTP journey against an isolated application database and two independent warehouses.
 * @author navneet.prabhakar
 */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"spring.datasource.hikari.maximum-pool-size=4","spring.datasource.hikari.minimum-idle=1"})
@Testcontainers(disabledWithoutDocker=true)
class G6JourneyIntegrationTest {
    @Container static final PostgreSQLContainer app = database();
    @Container static final PostgreSQLContainer sales = database();
    @Container static final PostgreSQLContainer support = database();
    private static final String PROVIDER=System.getProperty("g6.provider","replay");
    private static final Path ROOT=Path.of("src/test/resources/g6");
    private static final String CONNECTION_PATH="/connections/pg_local";
    private static final String ASK="/queries/ask";
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final KeyPair KEY=key();
    @LocalServerPort int port;
    @Autowired org.springframework.context.ApplicationContext context;

    private static KeyPair key() {
        try { return KeyPairGenerator.getInstance("RSA").generateKeyPair(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static PostgreSQLContainer database() {
        return new PostgreSQLContainer("pgvector/pgvector:pg17").withDatabaseName("translator");
    }

    static JdbcClient db(PostgreSQLContainer pg) {
        return JdbcClient.create(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) throws Exception {
        db(app).sql(Files.readString(Path.of("docker/postgres/init-roles.sql"))).update();
        props.add("spring.datasource.url",app::getJdbcUrl);
        props.add("spring.flyway.user",app::getUsername);
        props.add("spring.flyway.password",app::getPassword);
        props.add("spring.security.oauth2.resourceserver.jwt.issuer-uri",() -> ISSUER);
    }

    @TestConfiguration
    static class Config {
        @Bean JwtDecoder decoder() {
            return NimbusJwtDecoder.withPublicKey((RSAPublicKey)KEY.getPublic()).build();
        }
        @Bean G6Evaluation evaluation() throws Exception { return new G6Evaluation(ROOT.resolve("questions.psv")); }
        @Bean @Primary ProviderGateway.Transport replay(G6Evaluation evaluation) {
            if (!PROVIDER.equals("replay")) {
                if (!Set.of("OPENAI","ANTHROPIC").contains(PROVIDER) ||
                        !"true".equals(System.getenv("TRANSLATOR_QUALIFY_LIVE")))
                    throw new IllegalStateException("Live evaluation requires explicit provider and opt-in");
                return new SpringTransport();
            }
            return (route,prompt,input,timeout) -> {
                var data=JSON.readTree(prompt.getInstructions().getLast().getText());
                return textReply(evaluation.proposal(data));
            };
        }
    }

    record Domain(int id, PostgreSQLContainer pg, String source, String measure, String first, String second) {
        String workspace() { return "ws_"+id; }
        String tenant() { return "ten_"+id; }
        String user() { return "usr_"+id; }
        String path() { return "/api/v1/workspaces/"+workspace(); }
    }

    private String token(Domain d,String user) throws Exception {
        var claims=new JWTClaimsSet.Builder().issuer(ISSUER).audience("translator").subject(user)
                .expirationTime(Date.from(Instant.now().plusSeconds(600))).claim("workspace_id",d.workspace())
                .claim("tenant_id",d.tenant()).claim("policy_revision",1)
                .claim("roles",List.of(user.equals("peer") ? "ANALYST":"WORKSPACE_ADMIN")).build();
        var jwt=new SignedJWT(new JWSHeader(JWSAlgorithm.RS256),claims);
        jwt.sign(new RSASSASigner(KEY.getPrivate()));
        return jwt.serialize();
    }

    private JsonNode request(String token,String method,String path,Object body,int expected) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).timeout(Duration.ofSeconds(65))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                .method(method,body==null ? HttpRequest.BodyPublishers.noBody() :
                        HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
        var response=HTTP.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s %s",method,path,response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }

    private void approveSpec(Domain d,String auth,String name,Object spec) throws Exception {
        String path=d.path()+"/catalog/documents/"+name;
        request(auth,"PUT",path,Map.of("expectedRevision",0,"spec",spec),200);
        request(auth,"POST",path+"/1/review",Map.of("decision","APPROVE"),204);
    }

    private void provision(Domain d) throws Exception {
        db(d.pg()).sql(Files.readString(ROOT.resolve("destination.sql")).replace("TENANT",d.tenant())
                .replace("MEASURE",d.measure()).replace("FIRST",d.first()).replace("SECOND",d.second())).update();
        String seed=Files.readString(Path.of("docker/postgres/bootstrap-local.sql"));
        seed=seed.substring(0,seed.indexOf("-- Fixture only"))+seed.substring(seed.indexOf("INSERT INTO connection_profiles"));
        db(app).sql(seed.replace(":'subject'","'"+d.user()+"'").replace("ws_1",d.workspace())
                .replace("ten_1",d.tenant()).replace("usr_1",d.user())
                .replace("jdbc:postgresql://localhost:5432/translator",d.pg().getJdbcUrl().split("[?]")[0])).update();
    }

    private void onboard(Domain d,String auth) throws Exception {
        String conn=d.path()+CONNECTION_PATH;
        String grants=conn+"/grants/"+d.user()+"/";
        request(auth,"POST",conn+"/sync",null,403);
        request(auth,"PUT",grants+"DISCOVER",Map.of("objects",List.of("public.facts","public.labels")),204);
        for (String op:List.of("GENERATE","INSPECT"))
            request(auth,"PUT",grants+op,Map.of("objects",List.of(d.source(),"labels")),204);
        request(auth,"POST",conn+"/sync",null,200);
        var direct=new RlsPolicySpec(RlsMode.DIRECT_COLUMN,"tenant_id",null,null,null);
        approveSpec(d,auth,"WORKSPACE_POLICY/default",new WorkspacePolicySpec("POSTGRES",true,10,100));
        approveSpec(d,auth,"DATA_SOURCE/"+d.source(),new DataSourceSpec(d.source(),d.source(),"TABLE",
                List.of(text("id",true),text("tenant_id",false),text("status",false),text("zone",false),text("code",false),
                        new FieldSpec("private_note","text","STRING",false,false,FORBIDDEN,"note"),
                        new FieldSpec(d.measure(),"numeric","NUMBER",false,false,PUBLIC,d.measure())),direct,null,null,null));
        approveSpec(d,auth,"RELATIONSHIP/tag",new AcceptedRelationship("tag",d.source(),"labels","LEFT",
                "zone","zone",Cardinality.MANY_TO_ONE,List.of(new JoinKey("code","code"))));
        String publish=d.path()+"/catalog/publish?expectedVersion=0";
        assertThat(request(auth,"POST",publish,null,200).get("success").asBoolean()).isFalse();
        approveSpec(d,auth,"DATA_SOURCE/labels",new DataSourceSpec("labels","labels","TABLE",
                List.of(text("tenant_id",false),text("zone",true),text("code",true),text("label",false)),direct,null,null,null));
        var result=request(auth,"POST",publish,null,200);
        assertThat(result.get("success").asBoolean()).as(result.toString()).isTrue();
        request(auth,"PUT",conn+"/binding",new BindingRequest(0,result.get("catalog").get("catalogRevision").asString(),
                Map.of(d.source(),"public.facts","labels","public.labels")),200);
        request(auth,"POST",d.path()+"/tenant/documents",Map.of("documentId","terms","title","Glossary",
                "mediaType","text/plain","text","Priority = "+d.source()+" with status "+d.first()),201);
    }

    private void verifyGeneratorOnly(Domain d,String auth) throws Exception {
        for (Class<?> type:List.of(AgentController.class, MultiAgentOrchestratorService.class, PlanningAgent.class,
                QueryExecutionAgent.class, ResultGenerationAgent.class, ChatModelRouter.class, RcaAgent.class,
                ConversationMemoryRepository.class, MetricsAnalyserService.class, ArtifactAccess.class,
                GovernedExecutionService.class, EvidenceStoreService.class, McpSecurityContextExtractor.class,
                GovernedMcpTools.class)) {
            assertThat(context.getBeanNamesForType(type)).as(type.getSimpleName()).isEmpty();
        }
        var turn=Map.of("connectionId","pg_local","question","Why did sales drop?");
        for (String path:List.of("/agent/turns","/agent/turns/stream"))
            request(auth,"POST",d.path()+path,turn,404);
        for (String path:List.of("/conversations/demo/messages","/evidence/demo/pages/1","/evidence/demo/export"))
            request(auth,"GET",d.path()+path,null,404);
        request(auth,"GET","/mcp/sse",null,404);
        for (String tool:List.of("compile_query_contract","kg_compute_metric_contribution","execute_query"))
            request(auth,"POST","/mcp/message",Map.of("jsonrpc","2.0","id",1,"method","tools/call",
                    "params",Map.of("name",tool,"arguments",Map.of())),404);

        var answer=request(auth,"POST",d.path()+"/queries/compile",Map.of("connectionId","pg_local",
                "intent",Map.of("primarySourceId",d.source(),"select",List.of(Map.of("column","*","agg","COUNT")))),200);
        assertThat(answer.get("status").asString()).isEqualTo("READY");
        assertThat(answer.get("checks").get("ENGINE_INSPECTION").asString()).isEqualTo("NOT_PERFORMED");
        assertThat(db(app).sql("""
                SELECT (SELECT count(*) FROM conversations) + (SELECT count(*) FROM agent_turn_runs)
                     + (SELECT count(*) FROM fetch_contracts) + (SELECT count(*) FROM execution_runs)
                     + (SELECT count(*) FROM evidence_headers) + (SELECT count(*) FROM tenant_audit_events WHERE action='MODEL')
                """).query(Integer.class).single()).isZero();
    }

    private void verifyIsolation(Domain a,Domain b,String auth,String second) throws Exception {
        String peer=token(a,"peer");
        String compile=a.path()+"/queries/compile";
        var body=Map.of("connectionId","pg_local","intent",Map.of("primarySourceId","orders",
                "select",List.of(Map.of("column","*","agg","COUNT"))));
        request("invalid","POST",compile,body,401);
        request(auth,"POST",b.path()+"/queries/compile",body,404);
        request(peer,"POST",compile,body,403);
        String grant=a.path()+CONNECTION_PATH+"/grants/peer/GENERATE";
        request(auth,"PUT",grant,Map.of("objects",List.of("orders")),204);
        assertThat(request(peer,"POST",compile,body,200).get("status").asString()).isEqualTo("READY");
        var search=request(peer,"POST",a.path()+"/rag/search",Map.of("query","Priority"),200);
        assertThat(search.toString()).doesNotContain("terms@v1");
        request(auth,"PUT",grant,Map.of("objects",List.of()),204);
        request(peer,"POST",compile,body,403);

        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks=new ArrayList<java.util.concurrent.Future<JsonNode>>();
            for (int i=0;i<8;i++) {
                Domain d=i%2==0 ? a : b;
                tasks.add(pool.submit(() -> request(d==a ? auth : second,"POST",d.path()+"/queries/compile",
                        Map.of("connectionId","pg_local","inspectEngine",true,"intent",Map.of("primarySourceId",d.source(),
                                "select",List.of(Map.of("column",d.measure(),"agg","SUM")))),200)));
            }
            var ids=new HashSet<String>();
            for (int i=0;i<tasks.size();i++) {
                var answer=tasks.get(i).get();
                assertThat(answer.get("status").asString()).isEqualTo("READY");
                assertThat(answer.get("queryText").asString()).contains(i%2==0 ? "amount":"minutes");
                assertThat(ids.add(answer.get("artifactId").asString())).isTrue();
            }
        }
        db(a.pg()).sql("ALTER TABLE facts DROP COLUMN amount").update();
        String conn=a.path()+CONNECTION_PATH;
        request(auth,"POST",conn+"/sync",null,200);
        assertThat(request(auth,"GET",conn+"/binding",null,200).get("status").asString()).isEqualTo("DRIFTED");
        assertThat(request(auth,"POST",compile,body,200).get("status").asString()).isEqualTo("DENIED");
        assertThat(request(second,"GET",b.path()+CONNECTION_PATH+"/binding",null,200).get("status").asString()).isEqualTo("ACTIVE");
    }

    // Change the data distribution without regenerating SQL. Equal counts can hide wrong filters.
    private void expand(Domain d) {
        db(d.pg()).sql("""
                INSERT INTO facts VALUES ('f',?,?,'west','z','hidden',15),
                    ('g',?,?,'west','z','hidden',9),('h',?,?,'west','x','hidden',24)
                """).params(d.tenant(),d.first(),d.tenant(),d.second(),d.tenant(),d.second()).update();
    }

    private void configureLive() {
        String key="TRANSLATOR_AI_"+PROVIDER;
        String model=System.getenv(key+"_MODEL");
        if (model==null || model.isBlank() || System.getenv(key)==null || System.getenv(key).isBlank())
            throw new IllegalStateException("Missing "+key+" or "+key+"_MODEL");
        db(app).sql("UPDATE provider_configs SET provider=?,endpoint_url=?").param(PROVIDER)
                .param(PROVIDER.equals("OPENAI") ? "https://api.openai.com/v1":"https://api.anthropic.com").update();
        db(app).sql("UPDATE tenant_provider_credentials SET secret_ref=?").param("env:"+key).update();
        db(app).sql("UPDATE llm_routes SET model_id=?").param(model).update();
    }

    @Test
    void qualify(@Autowired G6Evaluation evaluation) throws Exception {
        var a=new Domain(1,sales,"orders","amount","paid","pending");
        var b=new Domain(2,support,"tickets","minutes","open","closed");
        provision(a);
        provision(b);
        db(app).sql(Files.readString(ROOT.resolve("application.sql"))).update();
        assertThat(db(app).sql("SELECT count(*) FROM connection_grants").query(Integer.class).single()).isZero();
        if (!PROVIDER.equals("replay")) configureLive();
        String auth=token(a,a.user());
        onboard(a,auth);
        verifyGeneratorOnly(a,auth);
        onboard(b,token(b,b.user()));
        for (var item:evaluation.cases()) {
            Domain d=item.id().startsWith("S") ? a : b;
            var question=Map.of("connectionId","pg_local","question",item.question(),"inspectEngine",true);
            long start=System.nanoTime();
            var answer=request(token(d,d.user()),"POST",d.path()+ASK,question,200);
            evaluation.recordResponse(d,item,answer,(System.nanoTime()-start)/1_000_000);
        }
        expand(a);
        expand(b);
        evaluation.finish(db(app),PROVIDER);
        verifyIsolation(a,b,token(a,a.user()),token(b,b.user()));
    }
}
