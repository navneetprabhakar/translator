package com.translator.query;

import com.translator.provider.SpringTransport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Explicit release check using only a synthetic orders catalog. Excluded from normal Surefire discovery.
 * @author navneet.prabhakar
 */
@Testcontainers
class LiveProviderQualificationIT extends CatalogFixture {
    @BeforeAll
    static void syntheticCatalog() throws Exception {
        assertThat(System.getenv("TRANSLATOR_QUALIFY_LIVE")).isEqualTo("true");
        publishOrders();
        admin.sql("UPDATE llm_routes SET active=false WHERE route_id<>'INTENT'").update();
        configure(new SpringTransport());
    }

    @ParameterizedTest
    @ValueSource(strings={"OPENAI","ANTHROPIC"})
    void qualify(String provider) throws Exception {
        String key="TRANSLATOR_AI_"+provider;
        String model=System.getenv(key+"_MODEL");
        if (System.getenv(key)==null || System.getenv(key).isBlank() || model==null || model.isBlank())
            throw new IllegalStateException("Missing "+key+" or "+key+"_MODEL");
        String id=provider.equals("OPENAI") ? "one" : "two";
        admin.sql("UPDATE tenant_provider_credentials SET secret_ref=? WHERE provider_id=?")
                .param("env:"+key).param(id).update();
        admin.sql("UPDATE llm_routes SET provider_id=?,model_id=?,fallback_route=NULL WHERE route_id='INTENT'")
                .param(id).param(model).update();
        var answer=call(post(BASE+"/queries/ask"), Map.of("connectionId","pg_local",
                "question","Count all orders using COUNT(*) with no filters or grouping."),200);
        assertThat(answer.get("status").asString()).isEqualTo("READY");
        var plan=answer.get("interpretation");
        assertThat(plan.get("primarySourceId").asString()).isEqualTo("orders");
        assertThat(plan.get("projections").size()).isOne();
        assertThat(plan.get("projections").get(0).asString()).startsWith("COUNT(*)");
        assertThat(plan.get("filters").size()+plan.get("groups").size()).isZero();
        assertThat(answer.get("queryText").asString()).contains(":sys_tenant_id");
        var receipt=admin.sql("""
                SELECT metadata->>'prompt' FROM tenant_audit_events WHERE action='MODEL' AND decision='ALLOW'
                  AND resource_id='INTENT@1' AND metadata->>'provider'=? AND metadata->>'model'=?
                """).param(id).param(model).query(String.class).single();
        assertThat(receipt).isEqualTo("intent-v3");
        System.out.printf("Qualified %s model=%s route=INTENT@1 prompt=%s%n",provider,model,receipt);
    }
}
