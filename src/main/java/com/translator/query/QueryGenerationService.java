package com.translator.query;

import com.translator.connector.DestinationConnectionRegistry.Binding;
import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.WarehouseConnector.ExplainResult;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.query.PostgresQueryCompiler.CompilationOutcome;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryContract;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.query.QueryContractModels.TypedParam;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Orchestrates P3 query-only generation: binds server scope, loads pinned snapshot and
 * customer table bindings (CAT-07), compiles QueryContract IR, and persists immutable QueryArtifacts.
 *
 * @author navneet.prabhakar
 */
@Service
public class QueryGenerationService {

    private final CatalogAuthoringRepository catalogRepo;
    private final PostgresQueryCompiler compiler;
    private final FeatureFlagService featureFlags;
    private final DestinationConnectionRegistry destinationRegistry;
    private final JdbcClient jdbcClient;
    private final ScopedTransactionExecutor tx;
    private final ObjectMapper objectMapper;

    public QueryGenerationService(
            CatalogAuthoringRepository catalogRepo,
            PostgresQueryCompiler compiler,
            FeatureFlagService featureFlags,
            DestinationConnectionRegistry destinationRegistry,
            JdbcClient jdbcClient,
            ScopedTransactionExecutor tx,
            ObjectMapper objectMapper
    ) {
        this.catalogRepo = catalogRepo;
        this.compiler = compiler;
        this.featureFlags = featureFlags;
        this.destinationRegistry = destinationRegistry;
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.objectMapper = objectMapper;
    }

    Set<String> requireAccess(RequestSecurityContext context, String connectionId, boolean inspect) {
        return destinationRegistry.authorize(context, connectionId,
                inspect && featureFlags.isFeatureEnabled(context, "query.engine_inspection")).mappings().keySet();
    }

    public QueryArtifact generate(
            RequestSecurityContext context,
            String connectionId,
            StructuredQueryIntent intent,
            boolean inspectEngine
    ) {
        CompiledCatalog catalog = catalogRepo.loadActiveSnapshot(context.workspaceId())
                .orElseThrow(() -> new IllegalStateException("No active CatalogSnapshot for workspace " + context.workspaceId()));

        String scopeId = "scp_" + UUID.randomUUID();
        boolean inspect = inspectEngine && featureFlags.isFeatureEnabled(context, "query.engine_inspection");
        var binding = destinationRegistry.authorize(context, connectionId, inspect);
        CompilationOutcome outcome = compiler.compileBound(context, catalog, connectionId, scopeId, intent, binding.mappings(), binding.unmasked());
        if (outcome.artifact().status() == QueryStatus.DENIED) {
            new AccessLedger(jdbcClient, tx).recordDecision(context, "COMPILE", connectionId, false);
        }
        QueryArtifact finalArtifact = maybeInspectEngine(context, connectionId, outcome.artifact(), inspectEngine, inspect, binding);

        persistContractAndArtifact(context, outcome.contract(), finalArtifact, binding);
        return finalArtifact;
    }

    private QueryArtifact maybeInspectEngine(
            RequestSecurityContext context,
            String connectionId,
            QueryArtifact artifact,
            boolean inspectEngine, boolean inspect, Binding binding
    ) {
        if (!inspectEngine || artifact.status() != QueryStatus.READY || artifact.queryText() == null) {
            return artifact;
        }
        if (!inspect) {
            Map<String, CheckStatus> checks = new LinkedHashMap<>(artifact.checks());
            checks.put("ENGINE_INSPECTION", CheckStatus.UNSUPPORTED);
            return new QueryArtifact(
                    artifact.artifactId(), artifact.contractId(), artifact.status(),
                    artifact.catalogRevision(), artifact.dialect(), artifact.queryText(),
                    artifact.userParameters(), artifact.reservedSecurityParameters(),
                    artifact.citations(), Map.copyOf(checks), artifact.reason()
            );
        }

        Map<String, Object> explainParams = new LinkedHashMap<>();
        if (artifact.reservedSecurityParameters().contains("sys_tenant_id")) {
            explainParams.put("sys_tenant_id", context.tenantId());
        }
        for (Map.Entry<String, TypedParam> entry : artifact.userParameters().entrySet()) {
            explainParams.put(entry.getKey(), entry.getValue().value());
        }

        ExplainResult result = destinationRegistry.inspect(context, connectionId, binding, artifact.queryText(), explainParams);
        Map<String, CheckStatus> checks = new LinkedHashMap<>(artifact.checks());
        checks.put("ENGINE_INSPECTION", result.valid() ? CheckStatus.PASS : CheckStatus.FAIL);
        QueryStatus effectiveStatus = result.valid() ? QueryStatus.READY : QueryStatus.VALIDATION_FAILED;
        return new QueryArtifact(
                artifact.artifactId(), artifact.contractId(), effectiveStatus,
                artifact.catalogRevision(), artifact.dialect(), artifact.queryText(),
                artifact.userParameters(), artifact.reservedSecurityParameters(),
                artifact.citations(), Map.copyOf(checks),
                result.valid() ? artifact.reason() : result.failureReason()
        );
    }

    private void persistContractAndArtifact(
            RequestSecurityContext context,
            QueryContract contract,
            QueryArtifact artifact, Binding binding
    ) {
        String contractJson = objectMapper.writeValueAsString(contract);
        String checksJson = objectMapper.writeValueAsString(artifact.checks());
        String userParamsJson = objectMapper.writeValueAsString(artifact.userParameters());
        String reservedJson = objectMapper.writeValueAsString(artifact.reservedSecurityParameters());
        String citationsJson = objectMapper.writeValueAsString(artifact.citations());

        tx.inTenantScope(context, false, () -> {
            jdbcClient.sql("""
                    INSERT INTO request_scopes (
                        workspace_id, tenant_id, scope_id, principal_id, policy_revision, context_hash, expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """)
                    .param(context.workspaceId())
                    .param(context.tenantId())
                    .param(contract.scopeId())
                    .param(context.principalId())
                    .param(context.policyRevision())
                    .param(context.requestId())
                    .param(Timestamp.from(context.expiresAt()))
                    .update();

            jdbcClient.sql("""
                    INSERT INTO query_contracts (
                        workspace_id, tenant_id, contract_id, scope_id, catalog_revision,
                        connection_id, language_family, dialect, binding_version, unmasked_sources, contract_json, checks_json
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB))
                    """)
                    .param(context.workspaceId())
                    .param(context.tenantId())
                    .param(contract.contractId())
                    .param(contract.scopeId())
                    .param(contract.catalogRevision())
                    .param(contract.connectionId())
                    .param(contract.languageFamily())
                    .param(contract.dialect())
                    .param(binding.version())
                    .param(contract.sourceIds().stream().filter(binding.unmasked()::contains).toArray(String[]::new))
                    .param(contractJson)
                    .param(checksJson)
                    .update();

            jdbcClient.sql("""
                    INSERT INTO query_artifacts (
                        workspace_id, tenant_id, artifact_id, contract_id, catalog_revision, dialect,
                        query_text, user_parameters, reserved_security_parameters, citations, checks_json
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB))
                    """)
                    .param(context.workspaceId())
                    .param(context.tenantId())
                    .param(artifact.artifactId())
                    .param(artifact.contractId())
                    .param(artifact.catalogRevision())
                    .param(artifact.dialect())
                    .param(artifact.queryText() != null ? artifact.queryText() : "")
                    .param(userParamsJson)
                    .param(reservedJson)
                    .param(citationsJson)
                    .param(checksJson)
                    .update();
            return null;
        });
    }
}
