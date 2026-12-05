package com.translator.onboarding;

import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.RlsMode;
import com.translator.onboarding.CatalogSpecModels.RlsPolicySpec;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic Stage 3 SemanticCompiler:
 * validates approved DataSourceSpec and accepted relationship rules, verifies RLS completeness,
 * and computes reproducible SHA-256 CatalogSnapshot revisions.
 *
 * @author navneet.prabhakar
 */
@Service
public class SemanticCompilerService {

    public static final String COMPILER_VERSION = "1.0.0";

    private final ObjectMapper objectMapper;

    public SemanticCompilerService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record ApprovedSourceInput(
            String docId,
            int revision,
            DocStatus status,
            boolean driftedOrRevoked,
            DataSourceSpec spec
    ) {
    }

    public record CompilationResult(
            boolean success,
            CompiledCatalog catalog,
            List<String> errors
    ) {
    }

    public CompilationResult compile(
            String workspaceId,
            WorkspacePolicySpec policy,
            List<ApprovedSourceInput> sourceInputs,
            List<AcceptedRelationship> acceptedRelationships
    ) {
        List<String> errors = new ArrayList<>();
        WorkspacePolicySpec effectivePolicy = policy != null
                ? policy
                : new WorkspacePolicySpec("POSTGRES", true, 100, 1000);

        Map<String, DataSourceSpec> validSources = new LinkedHashMap<>();
        List<ApprovedSourceInput> sortedInputs = sourceInputs == null
                ? List.of()
                : sourceInputs.stream().sorted(Comparator.comparing(ApprovedSourceInput::docId)).toList();

        for (ApprovedSourceInput input : sortedInputs) {
            if (input.status() != DocStatus.APPROVED) {
                errors.add("Source " + input.docId() + " has non-APPROVED status " + input.status());
                continue;
            }
            if (input.driftedOrRevoked()) {
                errors.add("Source " + input.docId() + " is DRIFTED or REVOKED");
                continue;
            }
            DataSourceSpec spec = input.spec();
            if (spec == null || spec.id() == null || spec.id().isBlank() || spec.fqn() == null || spec.fqn().isBlank()) {
                errors.add("Source " + input.docId() + " is missing id or fqn");
                continue;
            }
            if (spec.fields().isEmpty()) {
                errors.add("Source " + spec.id() + " has no fields");
                continue;
            }
            validSources.put(spec.id(), spec);
        }

        if (validSources.isEmpty()) {
            errors.add("No approved valid DataSourceSpec documents available to compile");
        }

        if (effectivePolicy.customerRlsRequired()) {
            for (DataSourceSpec source : validSources.values()) {
                validateRls(source, validSources, errors);
            }
        }

        List<AcceptedRelationship> sortedRels = acceptedRelationships == null
                ? List.of()
                : acceptedRelationships.stream().sorted(Comparator.comparing(AcceptedRelationship::proposalId)).toList();

        for (AcceptedRelationship rel : sortedRels) {
            DataSourceSpec left = validSources.get(rel.leftSourceId());
            DataSourceSpec right = validSources.get(rel.rightSourceId());
            if (left == null) {
                errors.add("Relationship " + rel.proposalId() + " references missing left source " + rel.leftSourceId());
                continue;
            }
            if (right == null) {
                errors.add("Relationship " + rel.proposalId() + " references missing right source " + rel.rightSourceId());
                continue;
            }
            if (left.findField(rel.leftColumn()) == null) {
                errors.add("Relationship " + rel.proposalId() + " left column missing: " + rel.leftSourceId() + "." + rel.leftColumn());
            }
            if (right.findField(rel.rightColumn()) == null) {
                errors.add("Relationship " + rel.proposalId() + " right column missing: " + rel.rightSourceId() + "." + rel.rightColumn());
            }
        }

        if (!errors.isEmpty()) {
            return new CompilationResult(false, null, List.copyOf(errors));
        }

        String revisionHash = computeCanonicalHash(workspaceId, effectivePolicy, validSources, sortedRels);
        CompiledCatalog catalog = new CompiledCatalog(workspaceId, revisionHash, effectivePolicy, validSources, sortedRels);
        return new CompilationResult(true, catalog, List.of());
    }

    private static void validateRls(
            DataSourceSpec source,
            Map<String, DataSourceSpec> allSources,
            List<String> errors
    ) {
        RlsPolicySpec rls = source.rlsPolicy();
        if (rls == null || rls.mode() == null) {
            errors.add("Source " + source.id() + " requires rlsPolicy when customerRlsRequired=true");
            return;
        }
        switch (rls.mode()) {
            case DIRECT_COLUMN -> {
                if (isBlank(rls.tenantColumn()) || source.findField(rls.tenantColumn()) == null) {
                    errors.add("Source " + source.id() + " DIRECT_COLUMN tenantColumn missing: " + rls.tenantColumn());
                }
            }
            case JOIN_LOOKUP -> {
                if (isBlank(rls.lookupSourceId()) || isBlank(rls.localKey()) || isBlank(rls.lookupKey())) {
                    errors.add("Source " + source.id() + " JOIN_LOOKUP requires lookupSourceId, localKey, and lookupKey");
                    return;
                }
                if (source.findField(rls.localKey()) == null) {
                    errors.add("Source " + source.id() + " JOIN_LOOKUP localKey missing: " + rls.localKey());
                }
                DataSourceSpec lookup = allSources.get(rls.lookupSourceId());
                if (lookup == null) {
                    errors.add("Source " + source.id() + " JOIN_LOOKUP target source missing: " + rls.lookupSourceId());
                } else if (lookup.findField(rls.lookupKey()) == null) {
                    errors.add("Source " + source.id() + " JOIN_LOOKUP lookupKey missing on " + lookup.id() + ": " + rls.lookupKey());
                }
            }
            case EXEMPT_PUBLIC_DIM -> {
                // Allowed only via explicit reviewed exemption in DataSourceSpec.
            }
        }
    }

    private String computeCanonicalHash(
            String workspaceId,
            WorkspacePolicySpec policy,
            Map<String, DataSourceSpec> sources,
            List<AcceptedRelationship> relationships
    ) {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("compilerVersion", COMPILER_VERSION);
        manifest.put("workspaceId", workspaceId);
        manifest.put("policy", policy);
        manifest.put("sources", sources);
        manifest.put("relationships", relationships);

        String json = objectMapper.writeValueAsString(manifest);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
