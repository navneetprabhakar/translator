package com.translator.gateway;

import com.translator.state.security.PrincipalDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/** MVC slice fixture. Directory SQL is tested with PostgreSQL.
 * @author navneet.prabhakar
 */
public abstract class GatewayFixture {
    @MockitoBean
    protected PrincipalDirectory directory;

    @BeforeEach
    void provisionMembers() {
        when(directory.lookup(anyString(), anyString(), anyString(), anyString(), eq(1L)))
                .thenAnswer(call -> new PrincipalDirectory.Member(call.getArgument(1),
                        Set.of("WORKSPACE_ADMIN", "STEWARD", "ANALYST"), false));
    }

    protected Jwt.Builder token(Jwt.Builder jwt) {
        return jwt.issuer("http://localhost:8180/realms/translator").audience(List.of("translator"))
                .expiresAt(Instant.now().plusSeconds(300)).claim("policy_revision", 1L);
    }
}
