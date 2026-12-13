package com.translator.connector;

import com.translator.ContentHash;
import com.translator.state.repository.ConnectionProfileRepository.ConnectionProfile;
import com.translator.state.repository.ConnectionProfileRepository;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.PiiTier;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
    private static final int MAX_POOLS = 32;
    private final LinkedHashMap<Scope, PooledConnector> pools = new LinkedHashMap<>(16, 0.75f, true);

    private final FeatureFlagService flags;
    private final AccessLedger ledger;
    private final Set<String> allowedHosts;

    public DestinationConnectionRegistry(ConnectionProfileRepository profileRepo, JdbcClient appJdbcClient,
            ScopedTransactionExecutor tx, PostgresWarehouseDialect postgresDialect,
            @Value("${translator.connector.postgres.allowed-hosts}") Set<String> allowedHosts) {
        this.profileRepo = profileRepo;
        this.appJdbcClient = appJdbcClient;
        this.tx = tx;
        this.postgresDialect = postgresDialect;
        this.flags = new FeatureFlagService(appJdbcClient, tx);
        this.ledger = new AccessLedger(appJdbcClient, tx);
        this.allowedHosts = Set.copyOf(allowedHosts);
    }

    public record Binding(Map<String, String> mappings, Set<String> unmasked, int version, String endpointHash, String catalogRevision) {}

    public Binding authorize(RequestSecurityContext ctx, String connectionId, boolean inspect) {
        return ledger.decide(ctx, inspect ? "INSPECT" : "GENERATE", connectionId, () -> {
            requireEnabled(ctx, "query.generation");
            if (inspect) requireEnabled(ctx, "query.engine_inspection");
            ConnectionProfile profile = requireActivePostgresProfile(ctx.workspaceId(), connectionId);
            return tx.inTenantScope(ctx, true, () -> appJdbcClient.sql("""
                    SELECT b.source_id,b.physical_table,b.binding_version,h.active_revision,
                           coalesce(u.object_scope @> jsonb_build_array(b.source_id),false)
                           AND EXISTS (SELECT 1 FROM tenant_memberships tm
                               WHERE tm.workspace_id=b.workspace_id AND tm.tenant_id=b.tenant_id
                               AND tm.principal_id=:principal AND tm.status='ACTIVE' AND tm.pii_tier='UNMASKED') AS raw
                    FROM current_source_bindings b JOIN valid_catalog_head h USING(workspace_id)
                    JOIN connection_grants g USING(workspace_id,tenant_id,connection_id)
                    LEFT JOIN connection_grants u ON u.workspace_id=b.workspace_id AND u.tenant_id=b.tenant_id
                        AND u.connection_id=b.connection_id AND u.principal_id=:principal AND u.operation='UNMASK'
                    WHERE b.workspace_id=:ws AND b.tenant_id=:tenant AND b.connection_id=:connection
                      AND b.policy_revision=:revision AND g.principal_id=:principal AND g.operation='GENERATE'
                      AND g.object_scope @> jsonb_build_array(b.source_id)
                      AND EXISTS (SELECT 1 FROM tenant_memberships tm
                          WHERE tm.workspace_id=b.workspace_id AND tm.tenant_id=b.tenant_id
                            AND tm.principal_id=:principal AND tm.status='ACTIVE')
                      AND (NOT :inspect OR EXISTS (SELECT 1 FROM connection_grants i
                          WHERE i.workspace_id=b.workspace_id AND i.tenant_id=b.tenant_id
                            AND i.connection_id=b.connection_id AND i.principal_id=:principal
                            AND i.operation='INSPECT' AND i.object_scope @> jsonb_build_array(b.source_id)))
                    """).param("ws", ctx.workspaceId()).param("tenant", ctx.tenantId())
                    .param("connection", connectionId).param("principal", ctx.principalId())
                    .param("revision", ctx.policyRevision()).param("inspect", inspect)
                    .query(rs -> {
                        Map<String, String> mappings = new LinkedHashMap<>();
                        Set<String> raw = new HashSet<>();
                        int version = 0;
                        String catalogRevision = null;
                        while (rs.next()) {
                            String source = rs.getString("source_id");
                            String table = rs.getString("physical_table");
                            if (!postgresDialect.validTableMapping(table)) continue;
                            version = rs.getInt("binding_version");
                            catalogRevision = rs.getString("active_revision");
                            mappings.put(source, table);
                            if (ctx.piiTier() == PiiTier.UNMASKED && rs.getBoolean("raw")) raw.add(source);
                        }
                        if (mappings.isEmpty()) throw new AccessDeniedException("No authorized destination binding");
                        return new Binding(Map.copyOf(mappings), Set.copyOf(raw), version, ContentHash.sha256Hex(profile.endpointUri()), catalogRevision);
                    }));
        });
    }

    private void requireEnabled(RequestSecurityContext ctx, String operation) {
        if (!flags.isFeatureEnabled(ctx, "connector.postgres") || !flags.isFeatureEnabled(ctx, operation)) {
            throw new AccessDeniedException("Destination operation disabled");
        }
    }

    public record Discovery(List<WarehouseConnector.DiscoveredTable> tables, String endpointHash, List<String> requested, List<String> missing) {}

    public Discovery discover(RequestSecurityContext ctx, String connectionId, String schema) {
        return ledger.decide(ctx, "DISCOVER", connectionId, () -> {
            requireEnabled(ctx, "discovery.schema_sync");
            var names = tx.inTenantScope(ctx, true, () -> appJdbcClient.sql("""
                    SELECT obj.fqn FROM connection_grants g
                    JOIN connection_profiles p USING(workspace_id,connection_id)
                    JOIN workspace_tenants t USING(workspace_id,tenant_id)
                    JOIN workspaces w USING(workspace_id)
                    CROSS JOIN LATERAL jsonb_array_elements_text(g.object_scope) AS obj(fqn)
                    WHERE g.workspace_id=? AND g.tenant_id=? AND g.connection_id=? AND g.principal_id=?
                      AND g.operation='DISCOVER' AND w.status='ACTIVE' AND t.status='ACTIVE' AND t.policy_revision=?
                      AND (p.allowed_objects='[]'::jsonb OR p.allowed_objects @> jsonb_build_array(obj.fqn))
                      AND EXISTS (SELECT 1 FROM tenant_memberships tm WHERE tm.workspace_id=g.workspace_id
                          AND tm.tenant_id=g.tenant_id AND tm.principal_id=g.principal_id AND tm.status='ACTIVE')
                    """).param(ctx.workspaceId()).param(ctx.tenantId()).param(connectionId).param(ctx.principalId())
                    .param(ctx.policyRevision()).query(String.class).list().stream()
                    .filter(postgresDialect::validTableMapping).map(ObjectName::parse)
                    .filter(n -> schema==null || n.schema().equals(schema)).map(ObjectName::toString).distinct().sorted().toList());
            if (names.isEmpty() || names.size()>500) throw new AccessDeniedException("No discovery grant");
            var scope = new Scope(ctx.workspaceId(), null, connectionId);
            synchronized (lock(scope)) {
                var profile = requireActivePostgresProfile(ctx.workspaceId(), connectionId);
                var connector = resolve(scope, null, profile);
                var tables = connector.introspectAllowed(schema, names);
                var unseen = new java.util.ArrayList<>(names);
                tables.forEach(table -> unseen.remove(table.objectName().toString()));
                return new Discovery(tables, ContentHash.sha256Hex(profile.endpointUri()), names,
                        unseen.isEmpty() ? List.of() : connector.confirmedMissing(unseen));
            }
        });
    }

    // Serialize credential resolution and retirement for a scope without locking unrelated pools.
    private final Object[] locks = java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    private Object lock(Scope scope) {
        return locks[Math.floorMod(scope.hashCode(), locks.length)];
    }

    public WarehouseConnector.ExplainResult inspect(RequestSecurityContext ctx, String connectionId, Binding expected,
                                                     String sql, Map<String, Object> params) {
        var scope = new Scope(ctx.workspaceId(), ctx.tenantId(), connectionId);
        synchronized (lock(scope)) {
            if (!expected.equals(authorize(ctx, connectionId, true))) {
                throw new AccessDeniedException("Binding changed before inspection");
            }
            ConnectionProfile profile = requireActivePostgresProfile(ctx.workspaceId(), connectionId);
            if (!expected.endpointHash().equals(ContentHash.sha256Hex(profile.endpointUri()))) {
                throw new AccessDeniedException("Destination changed before inspection");
            }
            return resolve(scope, ctx, profile).dryRunExplain(sql, params);
        }
    }

    WarehouseConnector resolveForTenant(RequestSecurityContext ctx, String connectionId) {
        var scope = new Scope(ctx.workspaceId(), ctx.tenantId(), connectionId);
        synchronized (lock(scope)) {
            try {
                return resolve(scope, ctx, requireActivePostgresProfile(ctx.workspaceId(), connectionId));
            } catch (AccessDeniedException ex) {
                retire(scope);
                throw ex;
            }
        }
    }

    public void validateEndpoint(String url) {
        if (url == null || !url.matches("jdbc:postgresql://[A-Za-z0-9.-]+(:[0-9]{1,5})?/[A-Za-z0-9_-]+(\\?sslmode=verify-full)?")) {
            throw new AccessDeniedException("Unsupported PostgreSQL URL");
        }
        var uri = java.net.URI.create(url.substring(5));
        String host = uri.getHost();
        if (host == null || !allowedHosts.contains(host) || uri.getPort() == 0 || uri.getPort() > 65535
                || (!Set.of("localhost", "127.0.0.1").contains(host) && uri.getQuery() == null)) {
            throw new AccessDeniedException("Destination host or TLS policy denied");
        }
    }

    private PostgresReadOnlyConnector resolve(Scope scope, RequestSecurityContext ctx, ConnectionProfile profile) {
        try {
            Optional<CredentialPair> tenant = ctx == null ? Optional.empty() : resolveTenantCredential(ctx, scope.connection());
            CredentialPair creds = tenant.orElseGet(() -> {
                if (ctx != null && !"SHARED_LOGICAL".equals(profile.sharingPolicy())) {
                    throw new AccessDeniedException("Missing dedicated destination credential");
                }
                return resolveWorkspaceCredential(scope.workspace(), scope.connection(), ctx != null)
                        .orElseThrow(() -> new AccessDeniedException("Missing eligible workspace credential"));
            });
            return getOrCreatePool(scope, profile.endpointUri(), creds);
        } catch (SecurityException | AccessDeniedException | UnsupportedOperationException ex) {
            retire(scope);
            throw new AccessDeniedException("Destination unavailable", ex);
        }
    }

    private ConnectionProfile requireActivePostgresProfile(String workspaceId, String connectionId) {
        ConnectionProfile profile = profileRepo.findById(workspaceId, connectionId)
                .orElseThrow(() -> new AccessDeniedException("Connection profile not found: " + connectionId));
        if (!"ACTIVE".equals(profile.status())) {
            throw new AccessDeniedException("Connection profile is disabled: " + connectionId);
        }
        if (!"POSTGRES".equals(profile.engine()) || !"POSTGRES".equals(profile.dialect())) {
            throw new AccessDeniedException("Unsupported destination");
        }
        validateEndpoint(profile.endpointUri());
        return profile;
    }

    private Optional<CredentialPair> resolveTenantCredential(RequestSecurityContext ctx, String connectionId) {
        return tx.inTenantScope(ctx, true, () -> appJdbcClient.sql("""
                SELECT credential_id, secret_ref, rotation_version, enabled
                FROM tenant_credentials
                WHERE workspace_id = ? AND tenant_id = ? AND connection_id = ?
                ORDER BY rotation_version DESC, created_at DESC, credential_id
                LIMIT 1
                """)
                .param(ctx.workspaceId())
                .param(ctx.tenantId())
                .param(connectionId)
                .query((rs, rowNum) -> {
                    if (!rs.getBoolean("enabled")) throw new AccessDeniedException("Tenant credential disabled");
                    return parseSecretRef(rs.getString("secret_ref"), rs.getInt("rotation_version"),
                            "tenant:" + rs.getString("credential_id"));
                })
                .optional());
    }

    private Optional<CredentialPair> resolveWorkspaceCredential(String workspaceId, String connectionId, boolean shared) {
        return tx.inWorkspaceScope(workspaceId, true, () -> appJdbcClient.sql("""
                SELECT credential_id, secret_ref, rotation_version, dedicated_only
                FROM workspace_credentials
                WHERE workspace_id = ? AND connection_id = ?
                ORDER BY rotation_version DESC, created_at DESC, credential_id
                LIMIT 1
                """)
                .param(workspaceId)
                .param(connectionId)
                .query((rs, rowNum) -> {
                    if (shared && rs.getBoolean("dedicated_only")) throw new AccessDeniedException("Dedicated credential");
                    return parseSecretRef(rs.getString("secret_ref"), rs.getInt("rotation_version"),
                            "workspace:" + rs.getString("credential_id"));
                })
                .optional());
    }

    private synchronized PostgresReadOnlyConnector getOrCreatePool(Scope scope, String jdbcUrl, CredentialPair creds) {
        var version = new PoolVersion(jdbcUrl, creds.id(), creds.rotationVersion());
        var current = pools.get(scope);
        if (current != null && current.version().equals(version)) return current.connector();
        retire(scope);
        if (pools.size() >= MAX_POOLS) {
            Scope idle = pools.entrySet().stream().filter(entry -> entry.getValue().idle())
                    .map(Map.Entry::getKey).findFirst()
                    .orElseThrow(() -> new IllegalStateException("All destination pools busy"));
            retire(idle);
        }
        var ds = new HikariDataSource();
        ds.setJdbcUrl(jdbcUrl);
        ds.setUsername(creds.username());
        ds.setPassword(creds.password());
        ds.setReadOnly(true);
        ds.addDataSourceProperty("socketTimeout", "15");
        ds.addDataSourceProperty("connectTimeout", "5");
        ds.setMaximumPoolSize(4);
        ds.setMinimumIdle(0);
        ds.setConnectionTimeout(5000);
        ds.setConnectionInitSql("SET statement_timeout = 10000");
        var connector = new PostgresReadOnlyConnector(ds, postgresDialect, 10);
        pools.put(scope, new PooledConnector(version, ds, connector));
        return connector;
    }

    private synchronized void retire(Scope scope) {
        var previous = pools.remove(scope);
        if (previous != null) previous.dataSource().close();
    }

    /**
     * Resolves secret references:
     * - "env:ENV_USER:ENV_PASS" reads environment variables
     * - "local:username:password" for explicit local dev/test destinations
     */
    private static CredentialPair parseSecretRef(String secretRef, int rotationVersion, String id) {
        if (secretRef == null || secretRef.isBlank()) {
            throw new SecurityException("Empty credential secret_ref");
        }
        String[] parts = secretRef.split(":", 3);
        if (parts.length < 2) {
            throw new SecurityException("Invalid secret_ref format");
        }
        if ("env".equals(parts[0])) {
            String user = System.getenv(parts[1]);
            String pass = parts.length == 3 ? System.getenv(parts[2]) : null;
            if (user == null || user.isBlank() || pass == null || pass.isBlank()) {
                throw new SecurityException("Environment variable missing for secret_ref: " + parts[1]);
            }
            return new CredentialPair(user, pass, rotationVersion, id);
        }
        if ("local".equals(parts[0])) {
            String user = parts[1];
            String pass = parts.length == 3 ? parts[2] : "";
            if (user.isBlank() || pass.isBlank()) throw new SecurityException("Missing local credential");
            return new CredentialPair(user, pass, rotationVersion, id);
        }
        throw new SecurityException("Unsupported secret_ref scheme: " + parts[0]);
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        pools.values().forEach(p -> p.dataSource().close());
        pools.clear();
    }

    private record Scope(String workspace, String tenant, String connection) {}
    private record PoolVersion(String url, String credentialId, int rotation) {}
    private record CredentialPair(String username, String password, int rotationVersion, String id) {
        @Override public String toString() { return "CredentialPair[redacted]"; }
    }

    private record PooledConnector(PoolVersion version, HikariDataSource dataSource, PostgresReadOnlyConnector connector) {
        boolean idle() {
            var pool = dataSource.getHikariPoolMXBean();
            return pool == null || pool.getActiveConnections() == 0 && pool.getThreadsAwaitingConnection() == 0;
        }
    }
}
