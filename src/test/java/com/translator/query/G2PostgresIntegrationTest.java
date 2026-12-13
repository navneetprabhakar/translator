package com.translator.query;

import com.translator.connector.PostgresReadOnlyConnector;
import com.translator.connector.PostgresWarehouseDialect;
import com.translator.onboarding.CatalogSpecModels.*;
import com.translator.query.PostgresQueryCompiler.CompilationOutcome;
import com.translator.query.QueryContractModels.*;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Instant;
import java.util.*;

import static com.translator.onboarding.CatalogSpecModels.AccessPolicy.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Native warehouse result checks independent of the application database.
 * @author navneet.prabhakar
 */
@Testcontainers(disabledWithoutDocker = true)
class G2PostgresIntegrationTest {
    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("pgvector/pgvector:pg17");
    private static final PostgresWarehouseDialect DIALECT = new PostgresWarehouseDialect();
    private static final String LITERAL = "O'Brien; SELECT 1";
    private static DriverManagerDataSource admin;
    private static JdbcClient reader;
    private static PostgresReadOnlyConnector connector;

    @BeforeAll
    static void warehouse() {
        admin = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        JdbcClient.create(admin).sql("""
                CREATE TABLE orders(id integer, tenant text, cid integer, site text, deleted boolean,
                    price numeric, placed timestamptz, paid boolean, note text, email text);
                INSERT INTO orders VALUES
                    (1,'a',7,'s',false,12.34,'2025-01-01 UTC',true,'O''Brien; SELECT 1','mail');
                INSERT INTO orders(id, tenant, cid, site, deleted) VALUES
                    (2,'a',8,'s',false),(3,'a',null,'s',false),(4,'a',7,'s',true),(5,'b',7,'s',false);
                CREATE TABLE customers(cid integer, tenant text, site text, deleted boolean, region text, level integer);
                INSERT INTO customers VALUES
                    (7,'a','s',false,'west',2),(7,'a','x',false,'north',2),(7,'b','s',false,'south',2),
                    (8,'a','s',true,'west',2),(8,'b','s',false,'west',2),(9,'a','s',false,'south',1),
                    (10,'a','s',false,'north',2),(11,'a','s',false,'south',2);
                CREATE TABLE items(id integer, tenant text, cid integer, deleted boolean);
                INSERT INTO items VALUES (1,'a',7,false),(2,'b',7,false),(3,'a',8,false),(4,'a',9,false),
                    (5,'a',10,false),(6,'a',11,false),(7,'a',11,true);
                CREATE ROLE fixture_reader LOGIN PASSWORD 'fixture';
                GRANT SELECT ON orders, customers, items TO fixture_reader;
                """).update();
        var ds = new DriverManagerDataSource(PG.getJdbcUrl(), "fixture_reader", "fixture");
        reader = JdbcClient.create(ds);
        connector = new PostgresReadOnlyConnector(ds, DIALECT, 1);
    }

    private static FieldSpec field(String name, String type, AccessPolicy policy) {
        String logical = switch (type) {
            case "integer", "numeric" -> "NUMBER";
            case "boolean" -> "BOOLEAN";
            case "timestamptz" -> "TIMESTAMP";
            default -> "STRING";
        };
        return new FieldSpec(name, type, logical, true, false, policy, name);
    }

    private static DataSourceSpec table(String name, RlsPolicySpec policy, FieldSpec... extra) {
        var fields = new ArrayList<>(List.of(field("tenant", "text", FILTER_ONLY),
                field("deleted", "boolean", FILTER_ONLY), field("cid", "integer", PUBLIC)));
        fields.addAll(List.of(extra));
        return new DataSourceSpec(name, "public." + name, "TABLE", fields, policy, "deleted = false", List.of(), null);
    }

    private static CompilationOutcome compile(StructuredQueryIntent intent, Map<String,List<String>> claims) {
        var direct = new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant", null, null, null);
        var restricted = new RlsPolicySpec(RlsMode.DIRECT_COLUMN, "tenant", null, null, null, null, false,
                List.of(new ClaimBinding("regions", "region", "STRING"), new ClaimBinding("levels", "level", "NUMBER")));
        var lookup = new RlsPolicySpec(RlsMode.JOIN_LOOKUP, "tenant", "customers", "cid", "cid", "tenant", false, List.of());
        var orders = table("orders", direct, field("site", "text", PUBLIC), field("id", "integer", PUBLIC),
                field("price", "numeric", PUBLIC), field("paid", "boolean", PUBLIC), field("placed", "timestamptz", PUBLIC),
                field("note", "text", PUBLIC), field("email", "text", MASKED));
        var customers = table("customers", intent.primarySourceId().equals("items") ? restricted : direct,
                field("site", "text", PUBLIC), field("region", "text", PUBLIC), field("level", "integer", FILTER_ONLY));
        var items = table("items", lookup, field("id", "integer", PUBLIC));
        var rel = new AcceptedRelationship("by_site", "orders", "customers", "LEFT", "cid", "cid",
                Cardinality.MANY_TO_ONE, List.of(new JoinKey("site","site")));
        var catalog = new CompiledCatalog("w","v1",new WorkspacePolicySpec("POSTGRES",false,20,100),
                Map.of("orders", orders, "customers", customers, "items", items), List.of(rel));
        var ctx = new RequestSecurityContext("w","a","user",Set.of(),claims,false,PiiTier.MASKED,
                "r",1,Instant.now().plusSeconds(60));
        return new PostgresQueryCompiler(DIALECT).compile(ctx,catalog,"pg","s",intent,
                Map.of("orders","public.orders","items","public.items","customers","public.customers"));
    }

    private static List<Map<String,Object>> rows(CompilationOutcome result) {
        var artifact = result.artifact();
        assertThat(artifact.status()).isEqualTo(QueryStatus.READY);
        var params = new LinkedHashMap<>(result.reservedValues());
        artifact.userParameters().forEach((name, typed) -> params.put(name, typed.value()));
        assertThat(connector.dryRunExplain(artifact.queryText(), params).valid()).isTrue();
        return reader.sql(artifact.queryText()).params(params).query().listOfRows();
    }

    private static final SelectItem ID = new SelectItem(null,"id",null,null);
    private static final List<OrderItem> ORDER = List.of(new OrderItem("id",null));

    @Test
    void compositeLeftJoinPreservesUnmatchedAndNullKeys() {
        var intent = new StructuredQueryIntent("orders",List.of("by_site"),
                List.of(ID,new SelectItem("customers","region",null,null)),null,null,ORDER,null);
        assertThat(rows(compile(intent, Map.of()))).extracting(row -> row.get("id"), row -> row.get("region"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple(1,"west"),
                        org.assertj.core.groups.Tuple.tuple(2,null), org.assertj.core.groups.Tuple.tuple(3,null));
    }

    @Test
    void lookupCorrelatesLocalIdsAndCombinesTypedClaimsOutsideDisjunction() {
        var either = new FilterGroup(Logic.OR,List.of(new FilterItem(null,"id",FilterOp.LT,5)),
                List.of(new FilterGroup(Logic.AND,List.of(new FilterItem(null,"id",FilterOp.GTE,5)),null)));
        var intent = new StructuredQueryIntent("items",null,List.of(ID),null,null,ORDER,null,either);
        var result = compile(intent,Map.of("regions",List.of("south","west"),"levels",List.of("2")));
        assertThat(rows(result)).extracting(row -> row.get("id")).containsExactly(1,6);
        assertThat(result.artifact().userParameters()).hasSize(2);
        assertThat(compile(intent,Map.of()).artifact().status()).isEqualTo(QueryStatus.DENIED);
        for (List<String> invalid : List.of(List.<String>of(),List.of("fraction"),List.of("1.1"))) {
            assertThat(compile(intent, Map.of("regions",List.of("west"),"levels",invalid)).artifact().status())
                    .isEqualTo(QueryStatus.DENIED);
        }
    }

    @Test
    void bindsTypedValuesAndNulls() {
        var intent = new StructuredQueryIntent("orders",null,List.of(ID), List.of(
                new FilterItem(null,"price",FilterOp.IN,List.of("12.34","99.99")),
                new FilterItem(null,"paid",FilterOp.EQ,true),
                new FilterItem(null,"placed",FilterOp.GTE,"2025-01-01T00:00:00Z"),
                new FilterItem(null,"note",FilterOp.EQ,LITERAL)),null,null,null);
        var result = compile(intent,Map.of());
        assertThat(result.artifact().queryText()).doesNotContain(LITERAL);
        assertThat(rows(result)).containsExactly(Map.of("id",1));
        var missing = new StructuredQueryIntent("orders",null,List.of(ID),
                List.of(new FilterItem(null,"cid",FilterOp.EQ,null)),null,null,null);
        assertThat(rows(compile(missing,Map.of()))).containsExactly(Map.of("id",3));
    }

    @Test
    void inspectsPostgresCastsWithNamedParameters() {
        var intent = new StructuredQueryIntent("orders", null, List.of(new SelectItem(null, "email", null, null)),
                List.of(new FilterItem(null, "id", FilterOp.EQ, 1)), null, null, null);
        var result = compile(intent, Map.of());
        assertThat(result.artifact().queryText()).contains("::text");
        assertThat(rows(result)).containsExactly(Map.of("email", com.translator.ContentHash.sha256Hex("mail")));
    }

    @Test
    void cancelsBlockedPlanningAndDistinguishesInvalidPlans() throws Exception {
        String sql = "SELECT id FROM public.orders";
        try (var connection = admin.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("LOCK TABLE public.orders IN ACCESS EXCLUSIVE MODE");
            assertThat(connector.dryRunExplain(sql).failureReason()).isEqualTo("INSPECTION_TIMEOUT");
            connection.rollback();
        }
        assertThat(connector.dryRunExplain(sql).valid()).isTrue();
        assertThat(connector.dryRunExplain("SELECT absent FROM public.orders").failureReason()).isEqualTo("INVALID_PLAN");
    }
}
