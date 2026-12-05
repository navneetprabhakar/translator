package com.translator.state.security;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author navneet.prabhakar
 */
class RequestSecurityContextTest {

    @Test
    void rejectsBlankScopeIdentifiers() {
        Instant future = Instant.now().plusSeconds(60);
        assertThatThrownBy(() -> new RequestSecurityContext(
                " ", "ten_1", "usr_1", Set.of("ANALYST"), Map.of(), false, PiiTier.MASKED, "req_1", 1L, future
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RequestSecurityContext(
                "ws_1", "", "usr_1", Set.of("ANALYST"), Map.of(), false, PiiTier.MASKED, "req_1", 1L, future
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesDefensiveImmutabilityAndExpiration() {
        Set<String> roles = new HashSet<>(Set.of("ANALYST"));
        Map<String, List<String>> claims = new HashMap<>();
        claims.put("region_id", List.of("NA"));
        Instant expiresAt = Instant.parse("2026-12-04T12:00:00Z");

        RequestSecurityContext ctx = new RequestSecurityContext(
                "ws_1", "ten_1", "usr_1", roles, claims, false, PiiTier.MASKED, "req_1", 1L, expiresAt
        );
        roles.add("WORKSPACE_ADMIN");
        claims.put("region_id", List.of("ALL"));

        assertThat(ctx.roles()).containsExactly("ANALYST");
        assertThat(ctx.rowScopeClaims()).containsEntry("region_id", List.of("NA"));

        ctx.assertNotExpired(expiresAt.minusSeconds(1));
        assertThatThrownBy(() -> ctx.assertNotExpired(expiresAt))
                .isInstanceOf(SecurityException.class);
    }
}
