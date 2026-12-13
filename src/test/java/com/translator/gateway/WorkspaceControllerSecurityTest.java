package com.translator.gateway;

import com.translator.connector.DestinationConnectionRegistry;
import com.translator.state.repository.ConnectionProfileRepository.ConnectionProfile;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.FeatureFlagService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @author navneet.prabhakar
 */
@WebMvcTest(WorkspaceController.class)
@Import({SecurityConfig.class, SecurityContextResolver.class})
class WorkspaceControllerSecurityTest extends com.translator.gateway.GatewayFixture {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ConnectionProfileRepository connectionProfiles;

    @MockitoBean
    private FeatureFlagService featureFlags;

    @MockitoBean
    private DestinationConnectionRegistry destinationRegistry;

    @Test
    void rejectsUnauthenticatedRequests() throws Exception {
        mockMvc.perform(get("/api/v1/context"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void bindsJwtClaimsIntoServerSecurityContext() throws Exception {
        mockMvc.perform(get("/api/v1/context")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_42")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_104")
                                .claim("roles", List.of("ANALYST"))
                                .claim("pii_tier", "MASKED")
                        )))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceId").value("ws_commerce"))
                .andExpect(jsonPath("$.tenantId").value("ten_104"))
                .andExpect(jsonPath("$.principalId").value("usr_42"))
                .andExpect(jsonPath("$.piiTier").value("MASKED"));
    }

    @Test
    void crossWorkspaceAccessFailsClosedWithNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/workspaces/ws_other/connections")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_42")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_104")
                        )))
                .andExpect(status().isNotFound());

        verifyNoInteractions(connectionProfiles);
    }

    @Test
    void listsConnectionsWithinAuthorizedWorkspaceAndRequiresAdminToCreate() throws Exception {
        when(connectionProfiles.listByWorkspace("ws_commerce")).thenReturn(List.of(
                new ConnectionProfile("ws_commerce", "pg_main", "POSTGRES", "POSTGRES", "jdbc:postgresql://db:5432/app", "DEDICATED_CREDENTIALS", "ACTIVE")
        ));

        mockMvc.perform(get("/api/v1/workspaces/ws_commerce/connections")
                        .with(jwt().jwt(j -> token(j)
                                .subject("usr_42")
                                .claim("workspace_id", "ws_commerce")
                                .claim("tenant_id", "ten_104")
                                .claim("roles", List.of("ANALYST"))
                        )))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].connectionId").value("pg_main"));

        mockMvc.perform(post("/api/v1/workspaces/ws_commerce/connections")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"connectionId":"pg_new","engine":"POSTGRES","dialect":"POSTGRES","endpointUri":"jdbc:postgresql://db:5432/app","sharingPolicy":"DEDICATED_CREDENTIALS"}
                                """)
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))
                                .jwt(j -> token(j)
                                        .subject("usr_42")
                                        .claim("workspace_id", "ws_commerce")
                                        .claim("tenant_id", "ten_104")
                                        .claim("roles", List.of("ANALYST"))
                                )))
                .andExpect(status().isForbidden());
    }
}
