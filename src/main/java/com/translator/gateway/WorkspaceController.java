package com.translator.gateway;

import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.WarehouseConnector;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.ConnectionProfileRepository.ConnectionProfile;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.RequestSecurityContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * P1 Host Gateway endpoints for context verification, connection policies, and schema inspection.
 *
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1")
public class WorkspaceController {

    private final SecurityContextResolver contextResolver;
    private final ConnectionProfileRepository connectionProfiles;
    private final FeatureFlagService featureFlags;
    private final DestinationConnectionRegistry destinationRegistry;

    public WorkspaceController(
            SecurityContextResolver contextResolver,
            ConnectionProfileRepository connectionProfiles,
            FeatureFlagService featureFlags,
            DestinationConnectionRegistry destinationRegistry
    ) {
        this.contextResolver = contextResolver;
        this.connectionProfiles = connectionProfiles;
        this.featureFlags = featureFlags;
        this.destinationRegistry = destinationRegistry;
    }

    @GetMapping("/context")
    public RequestSecurityContext currentContext(Authentication authentication) {
        return contextResolver.resolve(authentication);
    }

    @GetMapping("/workspaces/{workspaceId}/connections")
    public List<ConnectionProfile> listConnections(
            @PathVariable String workspaceId,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        return connectionProfiles.listByWorkspace(ctx.workspaceId());
    }

    @PostMapping("/workspaces/{workspaceId}/connections")
    @ResponseStatus(HttpStatus.CREATED)
    public ConnectionProfile createConnection(
            @PathVariable String workspaceId,
            @Valid @RequestBody CreateConnectionRequest request,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        if (!ctx.roles().contains("WORKSPACE_ADMIN")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "WORKSPACE_ADMIN role required");
        }
        ConnectionProfile profile = new ConnectionProfile(
                ctx.workspaceId(),
                request.connectionId(),
                request.engine(),
                request.dialect(),
                request.endpointUri(),
                request.sharingPolicy(),
                "ACTIVE"
        );
        connectionProfiles.upsert(profile);
        return profile;
    }

    @GetMapping("/workspaces/{workspaceId}/connections/{connectionId}/schema")
    public List<WarehouseConnector.DiscoveredTable> inspectSchema(
            @PathVariable String workspaceId,
            @PathVariable String connectionId,
            @RequestParam(defaultValue = "public") String schemaPattern,
            Authentication authentication
    ) {
        RequestSecurityContext ctx = requireWorkspaceAccess(authentication, workspaceId);
        if (!featureFlags.isFeatureEnabled(ctx, "discovery.schema_sync")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "discovery.schema_sync feature is disabled");
        }
        ConnectionProfile profile = connectionProfiles.findById(ctx.workspaceId(), connectionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Connection not found"));
        if (!"POSTGRES".equals(profile.engine())) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED, "Only POSTGRES discovery is enabled in P1");
        }
        return destinationRegistry.resolveForDiscovery(ctx.workspaceId(), connectionId)
                .introspectSchema(schemaPattern);
    }

    private RequestSecurityContext requireWorkspaceAccess(Authentication authentication, String requestedWorkspaceId) {
        RequestSecurityContext ctx = contextResolver.resolve(authentication);
        if (!ctx.workspaceId().equals(requestedWorkspaceId)) {
            // SEC-02: fail closed with NOT_FOUND on cross-workspace reference.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Workspace not found");
        }
        return ctx;
    }

    public record CreateConnectionRequest(
            @NotBlank String connectionId,
            @NotBlank String engine,
            @NotBlank String dialect,
            @NotBlank String endpointUri,
            @NotBlank String sharingPolicy
    ) {
    }
}
