package com.translator.state.repository;

import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * @author navneet.prabhakar
 */
@Repository
public class ConnectionProfileRepository {

    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;

    public ConnectionProfileRepository(JdbcClient jdbcClient, ScopedTransactionExecutor tx) {
        this.jdbcClient = jdbcClient;
        this.tx = tx;
    }

    public record ConnectionProfile(
            String workspaceId,
            String connectionId,
            String engine,
            String dialect,
            String endpointUri,
            String sharingPolicy,
            String status
    ) {
    }

    public List<ConnectionProfile> listByWorkspace(String workspaceId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status
                FROM connection_profiles
                WHERE workspace_id = ?
                ORDER BY connection_id
                """)
                .param(workspaceId)
                .query((rs, rowNum) -> new ConnectionProfile(
                        rs.getString("workspace_id"),
                        rs.getString("connection_id"),
                        rs.getString("engine"),
                        rs.getString("dialect"),
                        rs.getString("endpoint_uri"),
                        rs.getString("sharing_policy"),
                        rs.getString("status")
                ))
                .list());
    }

    public Optional<ConnectionProfile> findById(String workspaceId, String connectionId) {
        return tx.inWorkspaceScope(workspaceId, true, () -> jdbcClient.sql("""
                SELECT workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status
                FROM connection_profiles
                WHERE workspace_id = ? AND connection_id = ?
                """)
                .param(workspaceId)
                .param(connectionId)
                .query((rs, rowNum) -> new ConnectionProfile(
                        rs.getString("workspace_id"),
                        rs.getString("connection_id"),
                        rs.getString("engine"),
                        rs.getString("dialect"),
                        rs.getString("endpoint_uri"),
                        rs.getString("sharing_policy"),
                        rs.getString("status")
                ))
                .optional());
    }

    public void upsert(ConnectionProfile profile) {
        tx.inWorkspaceScope(profile.workspaceId(), false, () -> {
            jdbcClient.sql("""
                    INSERT INTO connection_profiles (
                        workspace_id, connection_id, engine, dialect, endpoint_uri, sharing_policy, status
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (workspace_id, connection_id) DO UPDATE SET
                        engine = EXCLUDED.engine,
                        dialect = EXCLUDED.dialect,
                        endpoint_uri = EXCLUDED.endpoint_uri,
                        sharing_policy = EXCLUDED.sharing_policy,
                        status = EXCLUDED.status
                    """)
                    .param(profile.workspaceId())
                    .param(profile.connectionId())
                    .param(profile.engine())
                    .param(profile.dialect())
                    .param(profile.endpointUri())
                    .param(profile.sharingPolicy())
                    .param(profile.status())
                    .update();
            return null;
        });
    }
}
