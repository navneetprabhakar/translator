package com.translator.connector;

import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.ConnectionProfileRepository.ConnectionProfile;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves isolated read-only destination WarehouseConnectors from connection_profiles
 * and scoped credentials, preventing warehouse discovery or EXPLAIN from hitting the application database.
 *
 * @author navneet.prabhakar
 */
@Component
public class DestinationConnectionRegistry implements AutoCloseable {

    private final ConnectionProfileRepository profileRepo;
    private final JdbcClient appJdbcClient;
    private final ScopedTransactionExecutor tx;
    private final PostgresWarehouseDialect postgresDialect;
    private final ConcurrentHashMap<String, PooledConnector> pools = new ConcurrentHashMap<>();

    public DestinationConnectionRegistry(
            ConnectionProfileRepository profileRepo,
            JdbcClient appJdbcClient,
            ScopedTransactionExecutor tx,
            PostgresWarehouseDialect postgresDialect
    ) {
        this.profileRepo = profileRepo;
        this.appJdbcClient = appJdbcClient;
        this.tx = tx;
        this.postgresDialect = postgresDialect;
    }

    public WarehouseConnector resolveForDiscovery(String workspaceId, String connectionId) {
        ConnectionProfile profile = requireActivePostgresProfile(workspaceId, connectionId);
        CredentialPair creds = resolveWorkspaceCredential(workspaceId, connectionId)
                .orElseThrow(() -> new SecurityException("Missing workspace credential for discovery on connection " + connectionId));
        return getOrCreatePool(workspaceId + ":W:" + connectionId, profile.endpointUri(), creds);
    }

    public WarehouseConnector resolveForTenant(RequestSecurityContext ctx, String connectionId) {
        ConnectionProfile profile = requireActivePostgresProfile(ctx.workspaceId(), connectionId);
        Optional<CredentialPair> tenantCred = resolveTenantCredential(ctx, connectionId);
        CredentialPair creds;
        if (tenantCred.isPresent()) {
            creds = tenantCred.get();
        } else if ("SHARED_LOGICAL".equals(profile.sharingPolicy())) {
            creds = resolveWorkspaceCredential(ctx.workspaceId(), connectionId)
                    .orElseThrow(() -> new SecurityException("Missing shared workspace credential for connection " + connectionId));
        } else {
            throw new SecurityException("Missing dedicated customer credential for connection " + connectionId);
        }
        return getOrCreatePool(ctx.workspaceId() + ":" + ctx.tenantId() + ":" + connectionId, profile.endpointUri(), creds);
    }

    private ConnectionProfile requireActivePostgresProfile(String workspaceId, String connectionId) {
        ConnectionProfile profile = profileRepo.findById(workspaceId, connectionId)
                .orElseThrow(() -> new SecurityException("Connection profile not found: " + connectionId));
        if (!"ACTIVE".equals(profile.status())) {
            throw new SecurityException("Connection profile is disabled: " + connectionId);
        }
        if (!"POSTGRES".equals(profile.engine())) {
            throw new UnsupportedOperationException("Unsupported destination engine: " + profile.engine());
        }
        if (profile.endpointUri() == null || !profile.endpointUri().startsWith("jdbc:postgresql://")) {
            throw new SecurityException("Invalid PostgreSQL endpointUri for connection " + connectionId);
        }
        return profile;
    }

    private Optional<CredentialPair> resolveTenantCredential(RequestSecurityContext ctx, String connectionId) {
        return tx.inTenantScope(ctx, true, () -> appJdbcClient.sql("""
                SELECT secret_ref, rotation_version
                FROM tenant_credentials
                WHERE workspace_id = ? AND tenant_id = ? AND connection_id = ? AND enabled = true
                ORDER BY rotation_version DESC
                LIMIT 1
                """)
                .param(ctx.workspaceId())
                .param(ctx.tenantId())
                .param(connectionId)
                .query((rs, rowNum) -> parseSecretRef(rs.getString("secret_ref"), rs.getInt("rotation_version")))
                .optional());
    }

    private Optional<CredentialPair> resolveWorkspaceCredential(String workspaceId, String connectionId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> appJdbcClient.sql("""
                SELECT secret_ref, rotation_version
                FROM workspace_credentials
                WHERE workspace_id = ? AND connection_id = ?
                ORDER BY rotation_version DESC
                LIMIT 1
                """)
                .param(workspaceId)
                .param(connectionId)
                .query((rs, rowNum) -> parseSecretRef(rs.getString("secret_ref"), rs.getInt("rotation_version")))
                .optional());
    }

    private WarehouseConnector getOrCreatePool(String scopeKey, String jdbcUrl, CredentialPair creds) {
        String poolKey = scopeKey + ":" + jdbcUrl + ":v" + creds.rotationVersion();
        PooledConnector entry = pools.computeIfAbsent(poolKey, k -> {
            HikariDataSource ds = new HikariDataSource();
            ds.setJdbcUrl(jdbcUrl);
            ds.setUsername(creds.username());
            ds.setPassword(creds.password());
            ds.setReadOnly(true);
            ds.setMaximumPoolSize(4);
            ds.setMinimumIdle(1);
            ds.setConnectionTimeout(5000);
            ds.setPoolName("dest-" + Math.abs(poolKey.hashCode()));
            return new PooledConnector(ds, new PostgresReadOnlyConnector(JdbcClient.create(ds), postgresDialect));
        });
        return entry.connector();
    }

    /**
     * Resolves secret references:
     * - "env:ENV_USER:ENV_PASS" reads environment variables
     * - "local:username:password" for explicit local dev/test destinations
     */
    static CredentialPair parseSecretRef(String secretRef, int rotationVersion) {
        if (secretRef == null || secretRef.isBlank()) {
            throw new SecurityException("Empty credential secret_ref");
        }
        String[] parts = secretRef.split(":", 3);
        if (parts.length < 2) {
            throw new SecurityException("Invalid secret_ref format");
        }
        if ("env".equals(parts[0])) {
            String user = System.getenv(parts[1]);
            String pass = parts.length == 3 ? System.getenv(parts[2]) : "";
            if (user == null || user.isBlank()) {
                throw new SecurityException("Environment variable missing for secret_ref: " + parts[1]);
            }
            return new CredentialPair(user, pass != null ? pass : "", rotationVersion);
        }
        if ("local".equals(parts[0])) {
            String user = parts[1];
            String pass = parts.length == 3 ? parts[2] : "";
            return new CredentialPair(user, pass, rotationVersion);
        }
        throw new SecurityException("Unsupported secret_ref scheme: " + parts[0]);
    }

    @PreDestroy
    @Override
    public void close() {
        pools.values().forEach(p -> p.dataSource().close());
        pools.clear();
    }

    record CredentialPair(String username, String password, int rotationVersion) {
    }

    private record PooledConnector(HikariDataSource dataSource, PostgresReadOnlyConnector connector) {
    }
}
