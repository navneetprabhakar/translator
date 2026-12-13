package com.translator.gateway;

import com.translator.state.security.PiiTier;
import com.translator.state.security.PrincipalDirectory;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Binds verified authentication claims into an immutable RequestSecurityContext.
 * Rejects missing scope claims; never trusts model-supplied tenant or workspace IDs.
 *
 * @author navneet.prabhakar
 */
@Component
public class SecurityContextResolver {

    private final PrincipalDirectory directory;
    private final String issuer;
    private final String audience;

    public SecurityContextResolver(PrincipalDirectory directory,
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuer,
            @Value("${translator.security.audience:translator}") String audience) {
        this.directory = directory;
        this.issuer = issuer;
        this.audience = audience;
    }

    public RequestSecurityContext resolve(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            return fromJwt(jwt);
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Verified JWT security context required");
    }

    public RequestSecurityContext fromJwt(Jwt jwt) {
        String workspaceId = jwt.getClaimAsString("workspace_id");
        String tenantId = jwt.getClaimAsString("tenant_id");
        if (!issuer.equals(jwt.getClaimAsString("iss")) || jwt.getAudience() == null
                || !jwt.getAudience().contains(audience) || jwt.getExpiresAt() == null
                || !jwt.getExpiresAt().isAfter(Instant.now()) || isBlank(jwt.getSubject())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid token identity or lifetime");
        }
        Object revision = jwt.getClaim("policy_revision");
        if (isBlank(workspaceId) || isBlank(tenantId) || !(revision instanceof Long || revision instanceof Integer)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing scope or policy revision");
        }
        long version = ((Number) revision).longValue();
        var member = directory.lookup(issuer, jwt.getSubject(), workspaceId, tenantId, version);
        var roles = new HashSet<>(member.roles());
        roles.retainAll(jwt.hasClaim("roles") ? jwt.getClaimAsStringList("roles") : List.of());
        boolean raw = member.unmasked() && "UNMASKED".equals(jwt.getClaimAsString("pii_tier"));
        return new RequestSecurityContext(workspaceId, tenantId, member.id(), roles, rowClaims(jwt),
                false, raw ? PiiTier.UNMASKED : PiiTier.MASKED, "req_" + UUID.randomUUID(), version, jwt.getExpiresAt());
    }

    private static Map<String, List<String>> rowClaims(Jwt jwt) {
        if (!jwt.hasClaim("row_scope_claims")) return Map.of();
        var claims = new HashMap<String, List<String>>();
        if (!(jwt.getClaim("row_scope_claims") instanceof Map<?, ?> input)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid row claims");
        }
        for (var entry : input.entrySet()) {
            if (!(entry.getKey() instanceof String name) || name.isBlank()
                    || !(entry.getValue() instanceof List<?> values)
                    || values.stream().anyMatch(v -> !(v instanceof String text) || text.isBlank())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid row claim");
            }
            claims.put(name, values.stream().map(String.class::cast).toList());
        }
        return claims;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
