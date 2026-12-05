package com.translator.state.security;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable server-verified security context bound to every request.
 * Never populated from model tool arguments or untrusted client headers.
 *
 * @author navneet.prabhakar
 */
public record RequestSecurityContext(
        String workspaceId,
        String tenantId,
        String principalId,
        Set<String> roles,
        Map<String, List<String>> rowScopeClaims,
        boolean crossTenantAllowed,
        PiiTier piiTier,
        String requestId,
        long policyRevision,
        Instant expiresAt
) {

    public RequestSecurityContext {
        if (isBlank(workspaceId) || isBlank(tenantId) || isBlank(principalId) || isBlank(requestId)) {
            throw new IllegalArgumentException("workspaceId, tenantId, principalId, and requestId are required");
        }
        if (piiTier == null) {
            throw new IllegalArgumentException("piiTier is required");
        }
        if (expiresAt == null) {
            throw new IllegalArgumentException("expiresAt is required");
        }
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        rowScopeClaims = copyClaims(rowScopeClaims);
    }

    public boolean isExpired(Instant now) {
        return !expiresAt.isAfter(now);
    }

    public void assertNotExpired(Instant now) {
        if (isExpired(now)) {
            throw new SecurityException("RequestSecurityContext is expired for requestId=" + requestId);
        }
    }

    private static Map<String, List<String>> copyClaims(Map<String, List<String>> claims) {
        if (claims == null || claims.isEmpty()) {
            return Map.of();
        }
        return claims.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(
                        Map.Entry::getKey,
                        e -> e.getValue() == null ? List.of() : List.copyOf(e.getValue())
                ));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
