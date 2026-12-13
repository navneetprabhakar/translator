package com.translator.gateway;

import com.translator.runtime.AgentConfigCacheService;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.ProviderConfigRecord;
import com.translator.runtime.AgentContracts.ProviderType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Security and CRUD tests for AgentAdminController.
 *
 * @author navneet.prabhakar
 */
@WebMvcTest(AgentAdminController.class)
@Import({SecurityConfig.class, SecurityContextResolver.class})
class AgentAdminControllerTest extends com.translator.gateway.GatewayFixture {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AgentConfigCacheService cacheService;

    @Test
    void enforcesWorkspaceAdminAndNotFoundOnMismatch() throws Exception {
        mockMvc.perform(get("/api/v1/workspaces/ws_other/admin/providers")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_admin")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("WORKSPACE_ADMIN"))
                        )))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/workspaces/ws_1/admin/providers")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_analyst")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("ANALYST"))
                        )))
                .andExpect(status().isForbidden());
    }

    @Test
    void createsProviderRouteAndAgentConfigVersions() throws Exception {
        when(cacheService.listProviders("ws_1")).thenReturn(List.of(
                new ProviderConfigRecord("ws_1", "p_openai", ProviderType.OPENAI, "https://api.openai.com", true)
        ));
        when(cacheService.createRouteVersion(any())).thenReturn(1);
        when(cacheService.createAgentConfigVersion(any())).thenReturn(2);

        mockMvc.perform(post("/api/v1/workspaces/ws_1/admin/providers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"providerId":"p_openai","provider":"OPENAI","endpointUrl":"https://api.openai.com","enabled":true}
                                """)
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_admin")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("WORKSPACE_ADMIN"))
                        )))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.providerId").value("p_openai"));

        verify(cacheService).upsertProvider(any());

        mockMvc.perform(post("/api/v1/workspaces/ws_1/admin/llm-routes")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"routeId":"r_main","taskKind":"PLANNING","providerId":"p_openai","modelId":"gpt-4o","active":true}
                                """)
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_admin")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("WORKSPACE_ADMIN"))
                        )))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1));

        mockMvc.perform(post("/api/v1/workspaces/ws_1/admin/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"role":"PLANNING","routeId":"r_main","routeVersion":1,"systemPrompt":"Custom prompt","allowedTools":["search_catalog_rag"],"returnDirectTools":[],"active":true}
                                """)
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_admin")
                                .claim("workspace_id", "ws_1")
                                .claim("tenant_id", "ten_1")
                                .claim("roles", List.of("WORKSPACE_ADMIN"))
                        )))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value(AgentRole.PLANNING.name()))
                .andExpect(jsonPath("$.version").value(2));
    }
}
