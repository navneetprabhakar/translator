package com.translator.query;

import com.translator.ContentHash;
import com.translator.connector.DestinationConnectionRegistry.Binding;
import com.translator.connector.DestinationConnectionRegistry;
import com.translator.connector.WarehouseConnector.ExplainResult;
import com.translator.onboarding.CatalogAuthoringRepository;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.query.PostgresQueryCompiler.CompilationOutcome;
import com.translator.query.QueryContractModels.CheckStatus;
import com.translator.query.QueryContractModels.Citation;
import com.translator.query.QueryContractModels.QueryArtifact;
import com.translator.query.QueryContractModels.QueryContract;
import com.translator.query.QueryContractModels.QueryStatus;
import com.translator.query.QueryContractModels.StructuredQueryIntent;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.AccessLedger;
import com.translator.state.security.RequestSecurityContext;
import com.translator.state.security.ScopedTransactionExecutor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.AccessDeniedException;
import java.util.TreeMap;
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

    record Pin(CompiledCatalog catalog, Binding binding, boolean inspect) {}

    Pin pin(RequestSecurityContext context, String connectionId, boolean inspectEngine) {
        boolean inspect = inspectEngine && featureFlags.isFeatureEnabled(context, "query.engine_inspection");
        var binding = destinationRegistry.authorize(context, connectionId, inspect);
        var catalog = catalogRepo.loadActiveSnapshot(context.workspaceId())
                .filter(snapshot -> snapshot.catalogRevision().equals(binding.catalogRevision()))
                .filter(snapshot -> snapshot.relationships().stream().allMatch(r ->
                        com.translator.onboarding.CatalogRules.verifiedGrain(r,snapshot.sources())))
                .orElseThrow(() -> new AccessDeniedException("Catalog unavailable"));
        return new Pin(catalog,binding,inspect);
    }

    public QueryArtifact generate(RequestSecurityContext context, String connectionId,
                                  StructuredQueryIntent intent, boolean inspectEngine) {
        return generate(context,connectionId,intent,inspectEngine,pin(context,connectionId,inspectEngine));
    }

    void recheck(RequestSecurityContext context, String connection, Pin pin) {
        if (!pin.binding().equals(destinationRegistry.authorize(context,connection,pin.inspect())))
            throw new AccessDeniedException("Catalog access changed");
    }

    QueryArtifact generate(RequestSecurityContext context, String connectionId,
                           StructuredQueryIntent intent, boolean inspectEngine, Pin pin) {
        return generate(context,connectionId,intent,inspectEngine,pin,Map.of(),List.of());
    }

    QueryArtifact generate(RequestSecurityContext context,String connectionId,StructuredQueryIntent intent,
                           boolean inspectEngine,Pin pin,Map<String,Object> manifest,List<Citation> citations) {
        String scopeId = "scp_" + UUID.randomUUID();
        var binding = pin.binding();
        var catalog = pin.catalog();
        boolean inspect = pin.inspect();
        CompilationOutcome outcome = compiler.compileBound(context, catalog, connectionId, scopeId, intent, binding.mappings(), binding.unmasked());
        if (outcome.artifact().status() == QueryStatus.DENIED) {
            new AccessLedger(jdbcClient, tx).recordDecision(context, "COMPILE", connectionId, false);
        }
        QueryArtifact finalArtifact = maybeInspectEngine(context, connectionId, outcome, inspectEngine, inspect, binding);

        recheck(context,connectionId,pin);
        if (!manifest.isEmpty()) {
            var a=finalArtifact;
            var refs=new java.util.LinkedHashSet<>(a.citations());
            if (a.status()==QueryStatus.READY) {
                refs.addAll(citations);
                for (String join:intent.joinProposalIds()) refs.add(new Citation("RELATIONSHIP",join));
            }
            finalArtifact=new QueryArtifact(a.artifactId(),a.contractId(),a.status(),a.catalogRevision(),a.dialect(),
                    a.queryText(),a.userParameters(),a.reservedSecurityParameters(),List.copyOf(refs),a.checks(),
                    intent==null ? "Clarify the question or review the available definitions" : a.reason());
        }
        persistContractAndArtifact(context, outcome.contract(), finalArtifact, binding,manifest);
        return finalArtifact;
    }

    private QueryArtifact maybeInspectEngine(
            RequestSecurityContext context,
            String connectionId,
            CompilationOutcome outcome,
            boolean inspectEngine, boolean inspect, Binding binding
    ) {
        var artifact = outcome.artifact();
        if (!inspectEngine || artifact.status() != QueryStatus.READY || artifact.queryText() == null) {
            return artifact;
        }
        var checks = new LinkedHashMap<>(artifact.checks());
        ExplainResult result;
        if (inspect) {
            var params = new LinkedHashMap<>(outcome.reservedValues());
            artifact.userParameters().forEach((name, typed) -> params.put(name, typed.value()));
            try {
                result = destinationRegistry.inspect(context, connectionId, binding, artifact.queryText(), params);
            } catch (IllegalArgumentException ex) {
                result = new ExplainResult(false, null, "INVALID_PLAN");
            } catch (org.springframework.dao.DataAccessException | com.zaxxer.hikari.pool.HikariPool.PoolInitializationException ex) {
                result = new ExplainResult(false, null, "INSPECTION_UNAVAILABLE");
            }
        } else {
            result = new ExplainResult(false, null, "INSPECTION_DISABLED");
        }
        checks.put("ENGINE_INSPECTION", !inspect ? CheckStatus.UNSUPPORTED :
                result.valid() ? CheckStatus.PASS : CheckStatus.FAIL);
        if (!result.valid()) {
            var status = "INVALID_PLAN".equals(result.failureReason())
                    ? QueryStatus.VALIDATION_FAILED : QueryStatus.INSPECTION_UNAVAILABLE;
            return new QueryArtifact(artifact.artifactId(), artifact.contractId(), status,
                    artifact.catalogRevision(), artifact.dialect(), null, Map.of(), List.of(), List.of(),
                    Map.copyOf(checks), result.failureReason());
        }
        return new QueryArtifact(artifact.artifactId(), artifact.contractId(), artifact.status(),
                artifact.catalogRevision(), artifact.dialect(), artifact.queryText(), artifact.userParameters(),
                artifact.reservedSecurityParameters(), artifact.citations(), Map.copyOf(checks), null);
    }

    private String contextHash(RequestSecurityContext context) {
        var claims = new TreeMap<String, List<String>>();
        context.rowScopeClaims().forEach((key, values) -> claims.put(key, values.stream().sorted().toList()));
        return ContentHash.sha256Hex(objectMapper.writeValueAsString(List.of(context.workspaceId(),
                context.tenantId(), context.principalId(), context.roles().stream().sorted().toList(),
                claims, context.crossTenantAllowed(), context.piiTier(), context.policyRevision())));
    }

    private void persistContractAndArtifact(
            RequestSecurityContext context,
            QueryContract contract,
            QueryArtifact artifact, Binding binding, Map<String,Object> manifest
    ) {
        String contractJson = objectMapper.writeValueAsString(artifact.status() == QueryStatus.READY
                ? contract : Map.of("contractId", contract.contractId(), "scopeId", contract.scopeId()));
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
                    .param(contextHash(context))
                    .param(Timestamp.from(context.expiresAt()))
                    .update();

            jdbcClient.sql("""
                    INSERT INTO query_contracts (
                        workspace_id, tenant_id, contract_id, scope_id, catalog_revision,
                        connection_id, language_family, dialect, binding_version, unmasked_sources, contract_json, checks_json, operator_version, context_manifest
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), 'postgres-v2',?::jsonb)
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
                    .param(checksJson).param(objectMapper.writeValueAsString(manifest))
                    .update();

            jdbcClient.sql("""
                    INSERT INTO query_artifacts (
                        workspace_id, tenant_id, artifact_id, contract_id, catalog_revision, dialect,
                        query_text, user_parameters, reserved_security_parameters, citations, checks_json, status, reason, schema_version
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), CAST(? AS JSONB), ?, ?, ?)
                    """)
                    .param(context.workspaceId())
                    .param(context.tenantId())
                    .param(artifact.artifactId())
                    .param(artifact.contractId())
                    .param(artifact.catalogRevision())
                    .param(artifact.dialect())
                    .param(artifact.queryText())
                    .param(userParamsJson)
                    .param(reservedJson)
                    .param(citationsJson)
                    .param(checksJson)
                    .param(artifact.status().name())
                    .param(artifact.reason())
                    .param(artifact.schemaVersion())
                    .update();
            return null;
        });
    }
}
