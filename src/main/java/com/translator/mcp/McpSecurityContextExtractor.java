package com.translator.mcp;

import com.translator.gateway.SecurityContextResolver;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves RequestSecurityContext out-of-band for MCP tool invocations from either
 * verified Spring Security JWT authentication or an HMAC-signed X-Security-Context header.
 *
 * @author navneet.prabhakar
 */
@Component
public class McpSecurityContextExtractor {

    public static final String HEADER_CONTEXT = "X-Security-Context";
    public static final String HEADER_SIGNATURE = "X-Security-Signature";

    private final SecurityContextResolver jwtResolver;
    private final ObjectMapper objectMapper;
    private final byte[] hmacKeyBytes;

    public McpSecurityContextExtractor(
            SecurityContextResolver jwtResolver,
            ObjectMapper objectMapper,
            @Value("${translator.security.mcp-hmac-secret:local-dev-mcp-hmac-secret-change-in-prod}") String secret
    ) {
        this.jwtResolver = jwtResolver;
        this.objectMapper = objectMapper;
        this.hmacKeyBytes = secret.getBytes(StandardCharsets.UTF_8);
    }

    public RequestSecurityContext requireCurrentContext() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof Jwt jwt) {
            return jwtResolver.fromJwt(jwt);
        }

        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            HttpServletRequest req = attrs.getRequest();
            String payloadB64 = req.getHeader(HEADER_CONTEXT);
            String sigHex = req.getHeader(HEADER_SIGNATURE);
            if (payloadB64 != null && sigHex != null) {
                return verifySignedHeader(payloadB64, sigHex);
            }
        }

        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Verified MCP security context is required");
    }

    public RequestSecurityContext verifySignedHeader(String payloadB64, String signatureB64) {
        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
            byte[] expectedMac = computeHmac(payloadBytes);
            byte[] providedMac = Base64.getUrlDecoder().decode(signatureB64);
            if (!MessageDigest.isEqual(expectedMac, providedMac)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid MCP context signature");
            }
            SignedContextPayload payload = objectMapper.readValue(payloadBytes, SignedContextPayload.class);
            RequestSecurityContext ctx = new RequestSecurityContext(
                    payload.workspaceId(),
                    payload.tenantId(),
                    payload.principalId(),
                    payload.roles() == null ? Set.of() : payload.roles(),
                    payload.rowScopeClaims() == null ? Map.of() : payload.rowScopeClaims(),
                    payload.crossTenantAllowed(),
                    payload.piiTier() != null ? payload.piiTier() : PiiTier.MASKED,
                    payload.requestId(),
                    payload.policyRevision(),
                    payload.expiresAt()
            );
            ctx.assertNotExpired(Instant.now());
            return ctx;
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Malformed signed MCP context", e);
        }
    }

    public String signPayloadBase64(String payloadB64) {
        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(computeHmac(payloadBytes));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign MCP payload", e);
        }
    }

    private byte[] computeHmac(byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKeyBytes, "HmacSHA256"));
        return mac.doFinal(data);
    }

    public record SignedContextPayload(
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
    }
}
