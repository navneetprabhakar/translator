package com.translator.query;

import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.onboarding.CatalogSyncService.BindingRequest;
import com.translator.provider.ProviderGateway;
import com.translator.rag.HybridRagService;
import com.translator.state.security.RequestSecurityContext;
import org.junit.jupiter.api.*;
import org.springframework.security.access.AccessDeniedException;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** PostgreSQL-backed metadata, review, retrieval and grounded generation with deterministic providers.
 * @author navneet.prabhakar
 */
class G4KnowledgeIntegrationTest extends CatalogFixture {
    static final String ODD="public.\"Order.History\"";
    static final String SEARCH=BASE+"/rag/search";
    static final List<String> prompts=new CopyOnWriteArrayList<>();
    static final List<String> inputs=new CopyOnWriteArrayList<>();

    @BeforeAll
    static void catalog() throws Exception {
        configure((r,prompt,input,timeout) -> {
            if (input!=null) {
                inputs.add(input);
                return new ProviderGateway.Reply(null,new float[]{3,4,0},4);
            }
            var text=prompt.getContents();
            prompts.add(text);
            if (r.id().equals("DESCRIPTION")) return textReply("""
                    {"text":"Lifecycle state","unknowns":["Permitted values"]}
                    """);
            if (text.contains("unapproved request")) return textReply("""
                    {"primarySourceId":"orders","joinProposalIds":["invented"],"select":[{"column":"status"}]}
                    """);
            if (!text.contains("settlement = paid orders")) return textReply("{}");
            return textReply("""
                    {"primarySourceId":"orders","select":[{"column":"status"}],
                     "filters":[{"column":"status","op":"EQ","value":"paid"}]}
                    """);
        });
        admin.sql("""
                CREATE SCHEMA other;
                GRANT USAGE ON SCHEMA other TO local_demo_reader;
                CREATE TABLE other.sample_orders(id int);
                CREATE TABLE "Order.History"("Entry.Id" text PRIMARY KEY,tenant_id text NOT NULL);
                CREATE INDEX "Entry.Lookup" ON "Order.History"("Entry.Id");
                CREATE TABLE regions(code text, zone int, PRIMARY KEY(zone,code));
                CREATE TABLE details(area text, region_no int, sample_order_id text,
                     FOREIGN KEY(region_no,area) REFERENCES regions(zone,code));
                CREATE VIEW totals AS SELECT count(*) AS count FROM sample_orders;
                GRANT SELECT ON other.sample_orders,"Order.History",regions,details,totals TO local_demo_reader;
                INSERT INTO principals(principal_id,issuer,subject,principal_kind,display_name)
                    VALUES ('other','fixture','other','HUMAN','Other reader');
                INSERT INTO tenant_memberships(workspace_id,tenant_id,principal_id,role,pii_tier,status)
                    VALUES ('ws_1','ten_1','other','ANALYST','MASKED','ACTIVE');
                """).update();
        call(put(CONNECTION+"/grants/usr_1/DISCOVER"),Map.of("objects",List.of(ODD,"public.sample_orders",
                "public.sample_lines","other.sample_orders","public.regions","public.details","public.totals")),204);
        for (String op:List.of("GENERATE","INSPECT"))
            call(put(CONNECTION+"/grants/usr_1/"+op),Map.of("objects",List.of("history","orders","lines")),204);
        call(post(CONNECTION+"/sync"),null,200);
        var direct=new RlsPolicySpec(RlsMode.DIRECT_COLUMN,"tenant_id",null,null,null);
        approve("WORKSPACE_POLICY/default",new WorkspacePolicySpec("POSTGRES",true,10,100));
        approve("DATA_SOURCE/history",new DataSourceSpec("history","history","TABLE",
                List.of(text("Entry.Id",true),text("tenant_id",false)),direct,null,null,null));
        approve("DATA_SOURCE/orders",new DataSourceSpec("orders","orders","TABLE",
                List.of(text("order_id",true),text("tenant_id",false),text("status",false)),direct,null,null,null));
        approve("DATA_SOURCE/lines",new DataSourceSpec("lines","lines","TABLE",
                List.of(text("line_id",true),text("tenant_id",false),text("order_id",false)),direct,null,null,null));
        approve("RELATIONSHIP/parent",new AcceptedRelationship("parent","lines","orders","INNER","order_id","order_id",
                Cardinality.MANY_TO_ONE));
        var revision=call(post(BASE+"/catalog/publish?expectedVersion=0"),null,200).get("catalog").get("catalogRevision").asString();
        call(put(CONNECTION+"/binding"),new BindingRequest(0,revision,
                Map.of("history",ODD,"orders","public.sample_orders","lines","public.sample_lines")),200);
    }

    @Test
    void resolvesIndexesAmbiguityAndOrderedKeys() throws Exception {
        assertThat(call(get(CONNECTION+"/resolve").param("name","sample_orders"),null,200).get("status").asString())
                .isEqualTo("CLARIFICATION_REQUIRED");
        var owner=call(get(CONNECTION+"/resolve").param("name","public.\"Entry.Lookup\""),null,200);
        assertThat(owner.get("owners").get(0).get("tableName").asString()).isEqualTo("Order.History");
        assertThat(call(get(CONNECTION+"/resolve").param("name","public.totals"),null,200).toString()).contains("VIEW");
        var result=call(post(BASE+"/queries/compile"),Map.of("connectionId","pg_local","inspectEngine",true,
                "intent",Map.of("primarySourceId","history","select",List.of(Map.of("column","Entry.Id","alias","entry")))),200);
        assertThat(result.get("status").asString()).isEqualTo("READY");
        assertThat(result.get("queryText").asString()).contains("\"Order.History\"","\"Entry.Id\"");
        var specs=call(post(CONNECTION+"/relationships"),Map.of("details","public.details","regions","public.regions",
                "orders","public.sample_orders"),200);
        assertThat(specs.toString()).contains("INFERRED","DECLARED_FK","PROPOSED");
        var fk=specs.get(0).get("spec").get("rightSourceId").asString().equals("regions") ? specs.get(0).get("spec") : specs.get(1).get("spec");
        assertThat(fk.get("leftColumn").asString()).isEqualTo("region_no");
        assertThat(fk.get("additionalKeys").get(0).get("rightColumn").asString()).isEqualTo("code");
        assertThat(repo.loadActiveSnapshot("ws_1").orElseThrow().relationships()).hasSize(1);
    }

    @Test
    void versionedDraftRemainsOutsidePublishedMetadata() throws Exception {
        var path=CONNECTION+"/descriptions?source=orders&field=status&expectedRevision=";
        call(post(path+"0"),null,200);
        call(post(path+"1"),null,200);
        var draft=repo.documents("ws_1",null,null).stream().filter(d -> d.kind()==DocKind.DESCRIPTION).findFirst().orElseThrow();
        assertThat(draft.revision()).isOne();
        assertThat(draft.status()).isEqualTo("DRAFT");
        assertThat(draft.spec().toString()).contains("Lifecycle state","AI_DRAFT","column-v1","synthetic","Permitted values");
        assertThat(admin.sql("SELECT content_text FROM catalog_search_index WHERE item_id='orders'").query(String.class).single())
                .doesNotContain("Lifecycle state");
    }

    @Test
    void documentsAndVectorsGroundOnlyCurrentAuthorizedDefinitions() throws Exception {
        var initial=call(post(BASE+"/queries/ask"),Map.of("connectionId","pg_local","question","settlement"),200);
        assertThat(initial.get("status").asString()).isEqualTo("CLARIFICATION_REQUIRED");
        var document=Map.of("documentId","meaning","title","Glossary","mediaType","text/markdown","text","settlement = paid orders");
        call(post(BASE+"/tenant/documents"),document,201);
        call(post(BASE+"/tenant/documents"),Map.of("documentId","bad","title","Bad","mediaType","application/pdf","text","no"),415);
        assertThat(call(post(SEARCH),Map.of("query","settlement"),200).get("mode").asString()).isEqualTo("LEXICAL_ONLY");
        assertThat(call(post(BASE+"/tenant/documents/meaning/index"),null,200).get("indexed").asInt()).isOne();
        assertThat(call(post(BASE+"/tenant/documents/meaning/index"),null,200).get("indexed").asInt()).isZero();
        assertThat(inputs).containsExactly("settlement = paid orders");
        var search=call(post(SEARCH),Map.of("query","remittance"),200);
        assertThat(search.get("mode").asString()).isEqualTo("HYBRID");
        assertThat(search.toString()).contains("meaning@v1#chunk:0");
        var other=new RequestSecurityContext("ws_1","ten_1","other",ctx.roles(),Map.of(),false,ctx.piiTier(),
                "other",1,ctx.expiresAt());
        assertThat(new HybridRagService(jdbc,tx).searchScoped(other,"settlement",5)).isEmpty();
        var vectors=new com.translator.rag.VectorIndex(jdbc,tx,new ProviderGateway(policy(),(r,p,i,d) -> {
            throw new AssertionError("Unauthorized embedding");
        }),policy().flags());
        assertThat(vectors.index(other,true,"meaning").indexed()).isZero();
        assertThat(new HybridRagService(jdbc,tx,vectors).searchScoped(other,"settlement",5)).isEmpty();
        var malformed=new ProviderGateway(policy(),(r,p,i,d) -> new ProviderGateway.Reply(null,new float[]{1,2},1));
        assertThatThrownBy(() -> malformed.embed(ctx,malformed.embeddingRoute(ctx),"sample",ProviderGateway.deadline()))
                .isInstanceOf(ProviderGateway.Unavailable.class);
        var ask=Map.of("connectionId","pg_local","question","settlement");
        var artifact=call(post(BASE+"/queries/ask"),ask,200);
        assertThat(artifact.get("status").asString()).isEqualTo("READY");
        assertThat(artifact.get("citations").toString()).contains("meaning@v1#chunk:0");
        assertThat(prompts.getLast()).contains("parent","PUBLIC","paid orders").doesNotContain("private.orders","sys_tenant_id");
        var manifest=admin.sql("SELECT context_manifest::text FROM query_contracts WHERE contract_id=?")
                .param(artifact.get("contractId").asString()).query(String.class).single();
        assertThat(manifest).contains("HYBRID","meaning@v1","parent","intent-v3").doesNotContain("paid orders");
        admin.sql("UPDATE embedding_profiles SET version=2").update();
        assertThat(call(post(SEARCH),Map.of("query","settlement"),200).get("mode").asString()).isEqualTo("LEXICAL_ONLY");
        call(post(BASE+"/documents"),Map.of("documentId","conflict","title","Conflicting","mediaType","text/plain",
                "text","settlement = cancelled orders"),201);
        int before=prompts.size();
        assertThat(call(post(BASE+"/queries/ask"),ask,200).get("status").asString()).isEqualTo("CLARIFICATION_REQUIRED");
        assertThat(prompts).hasSize(before);
        call(post(BASE+"/tenant/documents"),Map.of("documentId","meaning","title","Revised","mediaType","text/plain",
                "text","unapproved request"),201);
        assertThat(admin.sql("SELECT original_text FROM tenant_document_versions WHERE document_id='meaning' ORDER BY version")
                .query(String.class).list()).containsExactly("settlement = paid orders","unapproved request");
        assertThat(call(post(BASE+"/queries/ask"),Map.of("connectionId","pg_local","question","unapproved request"),200)
                .get("status").asString()).isEqualTo("CLARIFICATION_REQUIRED");
    }
}
