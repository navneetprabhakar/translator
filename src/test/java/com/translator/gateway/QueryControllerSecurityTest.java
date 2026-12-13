package com.translator.gateway;

import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSyncService;
import com.translator.onboarding.SemanticCompilerService.CompilationResult;
import com.translator.query.NaturalLanguageQueryService;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryGenerationService;
import com.translator.rag.DocumentIngestionService;
import com.translator.rag.HybridRagService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author navneet.prabhakar
 */
@WebMvcTest({CatalogController.class, QueryController.class})
@Import({SecurityConfig.class, SecurityContextResolver.class})
class QueryControllerSecurityTest extends com.translator.gateway.GatewayFixture {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CatalogSyncService syncService;

    @MockitoBean
    private CatalogAuthoringRepository authoringRepo;

    @MockitoBean
    private DocumentIngestionService ingestionService;

    @MockitoBean
    private HybridRagService ragService;

    @MockitoBean
    private QueryGenerationService queryGenerationService;

    @MockitoBean
    private NaturalLanguageQueryService nlQueryService;

    @Test
    void requiresStewardOrAdminForCatalogPublishAndFailsClosedCrossWorkspace() throws Exception {
        mockMvc.perform(post("/api/v1/workspaces/ws_other/catalog/publish")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("STEWARD"))
                        )))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v1/workspaces/ws_commerce/catalog/publish?expectedVersion=0")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("ANALYST"))
                        )))
                .andExpect(status().isForbidden());

        when(authoringRepo.publishSnapshot("ws_commerce",0L))
                .thenReturn(new CompilationResult(true, null, List.of()));

        mockMvc.perform(post("/api/v1/workspaces/ws_commerce/catalog/publish?expectedVersion=0")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("STEWARD"))
                        )))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void compilesStructuredQueryForAuthorizedAnalyst() throws Exception {
        QueryArtifact expected = new QueryArtifact(
                "qa_1", "qc_1", QueryStatus.READY, "sha256:rev1", "POSTGRES",
                "SELECT COUNT(*) AS cnt FROM \"public\".\"orders\" t0 WHERE t0.\"tenant_id\" = :sys_tenant_id LIMIT 100",
                Map.of(), List.of("sys_tenant_id"), List.of(),
                Map.of("RLS_INJECTION", CheckStatus.PASS), null
        );
        when(queryGenerationService.generate(any(), eq("pg_main"), any(), eq(false))).thenReturn(expected);

        mockMvc.perform(post("/api/v1/workspaces/ws_commerce/queries/compile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "connectionId": "pg_main",
                                  "inspectEngine": false,
                                  "intent": {
                                    "primarySourceId": "src_orders",
                                    "select": [{"sourceId": "src_orders", "column": "*", "agg": "COUNT", "alias": "cnt"}]
                                  }
                                }
                                """)
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("ANALYST"))
                        )))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.reservedSecurityParameters[0]").value("sys_tenant_id"));
    }
}
