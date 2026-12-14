package com.translator.query;

import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.onboarding.CatalogSyncService;
import com.translator.provider.ProviderGateway;
import com.translator.provider.ProviderPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.*;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Catalog lifecycle and provider policy qualification.
 * @author navneet.prabhakar
 */
class G3CatalogIntegrationTest extends CatalogFixture {
    @Test
    void analyticsRouteIsUnavailableEvenWhenTenantAiFlagsAreOn() {
        admin.sql("""
                INSERT INTO llm_routes(workspace_id,route_id,version,task_kind,provider_id,model_id)
                VALUES ('ws_1','analysis',1,'ANALYTICS','one','synthetic')
                """).update();
        var experimental=new ProviderPolicy(jdbc,tx,policy().flags(),JSON,true);
        var task=ProviderPolicy.Task.ANALYTICS;
        var route=experimental.resolve(ctx,task,"analysis");
        var gateway=new ProviderGateway(policy(),(r,p,i,d) -> {
            throw new AssertionError("Disabled analytics reached the transport");
        });
        assertThatThrownBy(() -> gateway.analytics(ctx,route,new org.springframework.ai.chat.prompt.Prompt("test")))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void providerPolicyIsLiveAndOperationsAreBounded() {
        var calls=new java.util.ArrayList<String>();
        var gateway=new ProviderGateway(policy(), (route,prompt,input,timeout) -> {
            calls.add(route.provider()+":"+route.model()+":"+route.credential());
            if (route.id().equals("INTENT")) throw new IllegalStateException("sensitive diagnostic");
            return textReply("ok");
        });
        var task=ProviderPolicy.Task.INTENT;
        var answer=gateway.chat(ctx,task,"fixture","instructions","private question",ProviderGateway.deadline());
        assertThat(answer.route().id()).isEqualTo("backup");
        assertThat(calls).containsExactly("OPENAI:synthetic:env:TRANSLATOR_AI_ONE","ANTHROPIC:other:env:TRANSLATOR_AI_TWO");
        var events=admin.sql("SELECT metadata::text FROM tenant_audit_events WHERE action='MODEL' AND metadata->>'prompt'='fixture'")
                .query(String.class).list();
        assertThat(events).hasSize(2);
        assertThat(events.toString()).contains("other","synthetic").doesNotContain("private question","sensitive diagnostic","TRANSLATOR_AI");
        admin.sql("UPDATE tenant_provider_credentials SET enabled=false WHERE provider_id='two'").update();
        assertThatThrownBy(() -> gateway.chat(ctx,task,"fixture","x","q",ProviderGateway.deadline()))
                .isInstanceOf(AccessDeniedException.class);
        admin.sql("UPDATE tenant_provider_credentials SET enabled=true; UPDATE llm_routes SET active=false WHERE route_id='backup'").update();
        assertThatThrownBy(() -> gateway.chat(ctx,task,"fixture","x","q",ProviderGateway.deadline()))
                .isInstanceOf(AccessDeniedException.class);
        admin.sql("""
                UPDATE llm_routes SET active=true;
                INSERT INTO tenant_features(workspace_id,tenant_id,feature_key,enabled) VALUES ('ws_1','ten_1','ai.openai',false)
                """).update();
        for (var operation : List.of(task,ProviderPolicy.Task.DESCRIPTION,ProviderPolicy.Task.EMBEDDING))
            assertThatThrownBy(() -> policy().resolve(ctx,operation,operation.name())).isInstanceOf(AccessDeniedException.class);
        admin.sql("DELETE FROM tenant_features WHERE feature_key='ai.openai'").update();
        assertThat(calls).hasSize(2);
        var attempted=new java.util.concurrent.atomic.AtomicInteger();
        var slow=new ProviderGateway(policy(),(route,prompt,input,timeout) -> {
            attempted.incrementAndGet();
            try { Thread.sleep(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return textReply("late");
        });
        assertThatThrownBy(() -> slow.chat(ctx,task,"slow","x","q",System.nanoTime()+500_000_000))
                .isInstanceOf(ProviderGateway.Unavailable.class);
        assertThat(attempted.get()).isOne();
        assertThat(admin.sql("SELECT count(*) FROM quota_reservations WHERE status='RESERVED'").query(Integer.class).single()).isZero();
        admin.sql("""
                INSERT INTO tenant_quota_policies(workspace_id,tenant_id,max_llm_tokens_per_hour)
                VALUES ('ws_1','ten_1',1)
                """).update();
        try {
            assertThatThrownBy(() -> gateway.chat(ctx,task,"fixture","x","q",ProviderGateway.deadline()))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(calls).hasSize(2);
        } finally {
            admin.sql("DELETE FROM tenant_quota_policies").update();
        }
    }

    @Test
    void revokingProviderDuringCallSuppressesOutputAndSettlesCapacity() throws Exception {
        var started=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var gateway=new ProviderGateway(policy(),(route,prompt,input,timeout) -> {
            started.countDown();
            try { release.await(5,java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return textReply("never deliver");
        });
        admin.sql("INSERT INTO tenant_quota_policies(workspace_id,tenant_id,max_concurrent_queries) VALUES ('ws_1','ten_1',1)").update();
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var active=pool.submit(() -> gateway.chat(ctx,ProviderPolicy.Task.DESCRIPTION,"test","test","q",ProviderGateway.deadline()));
            assertThat(started.await(3,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> gateway.chat(ctx,ProviderPolicy.Task.DESCRIPTION,"test","test","q",ProviderGateway.deadline()))
                    .isInstanceOf(AccessDeniedException.class);
            admin.sql("UPDATE provider_configs SET enabled=false WHERE provider_id='one'").update();
            release.countDown();
            assertThatThrownBy(active::get).hasCauseInstanceOf(AccessDeniedException.class);
            assertThat(admin.sql("SELECT count(*) FROM quota_reservations WHERE status='RESERVED'").query(Integer.class).single()).isZero();
        } finally {
            release.countDown();
            admin.sql("DELETE FROM tenant_quota_policies; UPDATE provider_configs SET enabled=true").update();
        }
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
