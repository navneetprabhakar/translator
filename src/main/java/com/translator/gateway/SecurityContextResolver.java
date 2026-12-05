package com.translator.gateway;

import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Binds verified authentication claims into an immutable RequestSecurityContext.
 * Rejects missing scope claims; never trusts model-supplied tenant or workspace IDs.
 *
 * @author navneet.prabhakar
 */
@Component
public class SecurityContextResolver {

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
        String principalId = jwt.getSubject();
        if (isBlank(workspaceId) || isBlank(tenantId) || isBlank(principalId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Missing verified workspace_id or tenant_id claim");
        }

        List<String> roleList = jwt.getClaimAsStringList("roles");
        Set<String> roles = roleList == null ? Set.of() : Set.copyOf(roleList);

        String piiClaim = jwt.getClaimAsString("pii_tier");
        PiiTier piiTier = "UNMASKED".equalsIgnoreCase(piiClaim) ? PiiTier.UNMASKED : PiiTier.MASKED;
        boolean crossTenantAllowed = Boolean.TRUE.equals(jwt.getClaimAsBoolean("cross_tenant_allowed"));
        Long policyRevClaim = jwt.getClaim("policy_revision");
        long policyRevision = policyRevClaim != null ? policyRevClaim : 1L;
        Instant expiresAt = jwt.getExpiresAt() != null ? jwt.getExpiresAt() : Instant.now().plusSeconds(300);

        return new RequestSecurityContext(
                workspaceId,
                tenantId,
                principalId,
                roles,
                Map.of(),
                crossTenantAllowed,
                piiTier,
                "req_" + UUID.randomUUID(),
                policyRevision,
                expiresAt
        );
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
