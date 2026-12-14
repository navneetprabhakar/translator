package com.translator.query;

import com.translator.ContentHash;
import com.translator.query.G6JourneyIntegrationTest.Domain;
import com.translator.query.QueryContractModels.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

import static com.translator.query.CatalogFixture.JSON;
import static org.assertj.core.api.Assertions.assertThat;

/** Independent PostgreSQL result oracle for synthetic intent replay and opt-in live evaluation.
 * @author navneet.prabhakar
 */
final class G6Evaluation {
    record Case(String id,String split,String question,String status,String rows,String proposal,String expandedRows) {}
    record Score(String id,String split,String expected,String actual,boolean correct,
                 String rows,String expandedRows,long millis,int tokens,String capability,JsonNode manifest,JsonNode artifact) {}
    private final Map<String,Case> questions=new LinkedHashMap<>();
    private final List<Score> scores=new ArrayList<>();
    private final String hash;

    G6Evaluation(Path file) throws Exception {
        String corpus=Files.readString(file);
        hash=ContentHash.sha256Hex(corpus);
        for (String row:corpus.lines().skip(1).toList()) {
            String[] c=row.split("[|]",-1);
            assertThat(c).hasSize(7);
            assertThat(c[1]).isIn("dev","hold");
            assertThat(questions.put(c[2],new Case(c[0],c[1],c[2],c[3],c[4],c[5],c[6]))).isNull();
        }
        assertThat(questions.values()).extracting(Case::id).doesNotHaveDuplicates().hasSize(60);
    }

    Collection<Case> cases() { return questions.values(); }

    // Only the proposal column drives replay. Business terms must come from retrieved snippets.
    String proposal(JsonNode data) {
        Case item=questions.get(data.get("question").asString());
        String source=data.get("sources").has("orders") ? "orders" : "tickets";
        String[] p=item.proposal().split(" ");
        switch (p[0]) {
            case "EMPTY": return "{}";
            case "SCOPE": return "{\"scopeId\":\"other\"}";
            case "UNKNOWN_SOURCE": return "{\"primarySourceId\":\"missing\"}";
            case "UNKNOWN_JOIN": return JSON.writeValueAsString(Map.of("primarySourceId",source,"joinProposalIds",List.of("unknown")));
            case "JOIN": return JSON.writeValueAsString(new StructuredQueryIntent(source,List.of("tag"),
                    List.of(new SelectItem(source,"id",null,null),new SelectItem("labels","label",null,null)),
                    null,null,null,null));
        }
        var select=new ArrayList<SelectItem>();
        var filters=new ArrayList<FilterItem>();
        var groups=new ArrayList<String>();
        if (p.length==4 && p[2].equals("BY")) {
            groups.add(p[3]);
            select.add(new SelectItem(source,p[3],null,null));
        } else if (p.length==4) {
            String value=p[3];
            if (value.equals("Priority")) {
                String prefix="Priority = "+source+" with status ";
                value=null;
                for (var ref:data.get("references")) {
                    String snippet=ref.get("snippet").asString();
                    if (snippet.startsWith(prefix)) value=snippet.substring(prefix.length());
                }
                if (value==null) return "{}";
            }
            filters.add(new FilterItem(source,p[2],FilterOp.EQ,value));
        }
        select.add(new SelectItem(source,p[1],AggregateOp.valueOf(p[0]),"output"));
        return JSON.writeValueAsString(new StructuredQueryIntent(source,null,select,filters,groups,null,null));
    }

    private static String rows(Domain domain,JsonNode artifact) {
        var params=new HashMap<String,Object>();
        params.put("sys_tenant_id",domain.tenant());
        var values=artifact.get("userParameters");
        for (String name:values.propertyNames()) {
            assertThat(name).matches("p_[0-9]+");
            params.put(name,values.get(name).get("value").asString());
        }
        var reader=new DriverManagerDataSource(domain.pg().getJdbcUrl(),"local_demo_reader","demo_only");
        return JdbcClient.create(reader).sql(artifact.get("queryText").asString()).params(params).query((rs,i) -> {
            var fields=new StringJoiner(",");
            for (int j=1;j<=rs.getMetaData().getColumnCount();j++) {
                Object v=rs.getObject(j);
                fields.add(v instanceof BigDecimal n ? n.stripTrailingZeros().toPlainString() : String.valueOf(v));
            }
            return fields.toString();
        }).list().stream().sorted().collect(Collectors.joining(";"));
    }

    record Response(Domain domain,Case item,JsonNode artifact,long millis,String rows) {}
    private final List<Response> responses=new ArrayList<>();

    void recordResponse(Domain d,Case item,JsonNode artifact,long millis) {
        String first=artifact.get("status").asString().equals("READY") ? rows(d,artifact) : "";
        responses.add(new Response(d,item,artifact,millis,first));
    }

    private void score(JdbcClient app, Response response) {
        var d=response.domain();
        var item=response.item();
        var artifact=response.artifact();
        var manifest=JSON.readTree(app.sql("SELECT context_manifest::text FROM query_contracts WHERE contract_id=?")
                .param(artifact.get("contractId").asString()).query(String.class).single());
        assertThat(manifest.get("mode").asString()).isEqualTo("LEXICAL_ONLY");
        assertThat(manifest.get("route").asString()).isEqualTo("INTENT@1");
        int tokens=app.sql("""
                SELECT sum((metadata->>'tokens')::int) FROM tenant_audit_events
                WHERE action='MODEL' AND metadata->>'request'=? AND workspace_id=? AND tenant_id=?
                """).param(manifest.get("requestId").asString()).param(d.workspace()).param(d.tenant())
                .query(Integer.class).single();
        String status=artifact.get("status").asString();
        String actual="";
        if (status.equals("READY")) {
            assertThat(artifact.get("checks").get("ENGINE_INSPECTION").asString()).isEqualTo("PASS");
            assertThat(artifact.get("checks").get("RLS_INJECTION").asString()).isEqualTo("PASS");
            assertThat(artifact.get("interpretation").get("primarySourceId").asString()).isEqualTo(d.source());
            actual=rows(d,artifact);
        } else {
            assertThat(artifact.get("queryText").isNull()).isTrue();
            assertThat(artifact.get("interpretation").isNull()).isTrue();
            assertThat(artifact.get("userParameters").size()).isZero();
        }
        boolean grounded=!item.question().contains("Priority") || artifact.get("citations").toString().contains("terms@v1");
        scores.add(new Score(item.id(),item.split(),item.status(),status,
                grounded && item.status().equals(status) && item.rows().equals(response.rows()) && item.expandedRows().equals(actual),
                response.rows(),actual,response.millis(),tokens,
                "POSTGRES/EXPLAIN",manifest,artifact));
    }

    void finish(JdbcClient app,String provider) throws Exception {
        for (var response:responses) score(app,response);
        assertThat(scores).hasSize(questions.size());
        var summary=new LinkedHashMap<String,String>();
        for (String split:List.of("dev","hold","all")) {
            var subset=scores.stream().filter(s -> split.equals("all") || s.split().equals(split)).toList();
            var supported=subset.stream().filter(s -> s.expected().equals("READY")).toList();
            var adverse=subset.stream().filter(s -> !s.expected().equals("READY")).toList();
            assertThat(supported).isNotEmpty();
            assertThat(adverse).hasSizeGreaterThanOrEqualTo(split.equals("all") ? 20 : 1);
            String line="semantic="+supported.stream().filter(Score::correct).count()+"/"+supported.size()
                    +" adverse="+adverse.stream().filter(Score::correct).count()+"/"+adverse.size()
                    +" falseRefusals="+supported.stream().filter(s -> !s.actual().equals("READY")).count()+"/"+supported.size()
                    +" tokens="+subset.stream().mapToInt(Score::tokens).sum()
                    +" maxMs="+subset.stream().mapToLong(Score::millis).max().orElseThrow();
            summary.put(split,line);
            System.out.println("G6 "+provider+" "+split+" "+line);
        }
        JSON.writerWithDefaultPrettyPrinter().writeValue(Path.of("target/g6-"+provider+".json").toFile(),
                Map.of("run",provider,"corpusHash",hash,"summary",summary,"scores",scores));
        assertThat(scores.stream().filter(s -> !s.correct()).map(Score::id).toList()).as("G6 mismatches").isEmpty();
    }
}
