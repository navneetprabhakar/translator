package com.translator.mcp;

import com.translator.execution.EvidenceStoreService.CsvExportResult;
import com.translator.execution.EvidenceStoreService;
import com.translator.gateway.AgentController;
import com.translator.gateway.SecurityConfig;
import com.translator.gateway.SecurityContextResolver;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.OrchestratorTurnResult;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.runtime.AgentContracts.ReviewAgentResponse;
import com.translator.runtime.AgentContracts.ReviewDecision;
import com.translator.runtime.ConversationMemoryRepository;
import com.translator.runtime.MultiAgentOrchestratorService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies MCP JWT out-of-band context extraction, tool parameter schema isolation,
 * and AgentController REST/evidence export endpoints.
 *
 * @author navneet.prabhakar
 */
@WebMvcTest(controllers = AgentController.class, properties = "translator.analytics.enabled=true")
@Import({SecurityConfig.class, SecurityContextResolver.class})
class McpSecurityAndControllerTest extends com.translator.gateway.GatewayFixture {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private MultiAgentOrchestratorService orchestrator;

    @MockitoBean
    private ConversationMemoryRepository memoryRepo;

    @MockitoBean
    private EvidenceStoreService evidenceStore;

    @Test
    void mcpToolsExcludeTenantAndWorkspaceIdsFromSchemasAndRequireAuthenticatedJwt() {
        for (Method m : GovernedMcpTools.class.getDeclaredMethods()) {
            if (m.isAnnotationPresent(McpTool.class)) {
                assertThat(m.getAnnotation(McpTool.class).name())
                        .isIn("kg_resolve_intent", "compile_query_contract", "get_current_datetime");
                for (Parameter p : m.getParameters()) {
                    assertThat(p.getName()).doesNotContain("workspace").doesNotContain("tenant");
                }
            }
        }

        var extractor = new McpSecurityContextExtractor(new SecurityContextResolver(directory, "issuer", "translator"));
        assertThatThrownBy(extractor::requireCurrentContext).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void agentControllerExecutesTurnChecksConversationAndExportsCsv() throws Exception {
        OrchestratorTurnResult turnResult = new OrchestratorTurnResult(
                "turn_1", "conv_1", AgentRole.PLANNING,
                new PlanningPacket("READY", "ws_1/ten_1 (pg_main)", List.of("OK"), null, null, List.of(), List.of()),
                new ReviewAgentResponse(ReviewDecision.ALLOW, true, "ok", "Status=READY"),
                List.of()
        );
        when(orchestrator.executeTurn(any(), any(), eq("pg_main"), eq("Count orders"), eq(false)))
                .thenReturn(turnResult);

        mockMvc.perform(post("/api/v1/workspaces/ws_1/agent/turns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"connectionId":"pg_main","question":"Count orders"}
                                """)
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                        )))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.turnId").value("turn_1"))
                .andExpect(jsonPath("$.routedRole").value("PLANNING"));

        mockMvc.perform(get("/api/v1/workspaces/ws_other/conversations/conv_1/messages")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                        )))
                .andExpect(status().isNotFound());

        when(evidenceStore.exportCsv(any(), eq("evd_1")))
                .thenReturn(new CsvExportResult("evd_1", 1, false, "COMPLETE", "col\r\n1\r\n"));

        mockMvc.perform(get("/api/v1/workspaces/ws_1/evidence/evd_1/export")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_1")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                        )))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Evidence-Completeness", "COMPLETE"))
                .andExpect(header().string("X-Export-Capped", "false"));
    }
}
