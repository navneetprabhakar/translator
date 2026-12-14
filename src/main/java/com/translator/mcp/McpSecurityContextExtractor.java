package com.translator.mcp;

import com.translator.gateway.SecurityContextResolver;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** MCP uses the same verified JWT and current directory as the HTTP gateway.
 * @author navneet.prabhakar
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "spring.ai.mcp.server.enabled", havingValue = "true")
public record McpSecurityContextExtractor(SecurityContextResolver resolver) {
    public RequestSecurityContext requireCurrentContext() {
        return resolver.resolve(SecurityContextHolder.getContext().getAuthentication());
    }
}
