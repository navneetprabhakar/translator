package com.translator.onboarding;

import com.translator.ContentHash;
import com.translator.onboarding.CatalogSpecModels.AcceptedRelationship;
import com.translator.onboarding.CatalogSpecModels.CompiledCatalog;
import com.translator.onboarding.CatalogSpecModels.DataSourceSpec;
import com.translator.onboarding.CatalogSpecModels.DocStatus;
import com.translator.onboarding.CatalogSpecModels.WorkspacePolicySpec;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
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

    public static final String COMPILER_VERSION = "2.0.0";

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

        for (DataSourceSpec source : validSources.values()) {
            try {
                CatalogRules.validateSource(source, validSources);
            } catch (IllegalArgumentException ex) {
                errors.add(source.id() + " " + ex.getMessage());
            }
        }

        List<AcceptedRelationship> sortedRels = acceptedRelationships == null
                ? List.of()
                : acceptedRelationships.stream().sorted(Comparator.comparing(AcceptedRelationship::proposalId)).toList();

        var proposals = new java.util.HashSet<String>();
        for (AcceptedRelationship rel : sortedRels) {
            if (!proposals.add(rel.proposalId())) errors.add("Duplicate proposal " + rel.proposalId());
            try {
                if (!CatalogRules.verifiedGrain(rel,validSources)) errors.add("Unverified join grain: "+rel.proposalId());
                CatalogRules.validateJoin(rel, validSources.get(rel.leftSourceId()), validSources.get(rel.rightSourceId()));
            } catch (IllegalArgumentException ex) {
                errors.add(rel.proposalId() + " " + ex.getMessage());
            }
        }

        if (!errors.isEmpty()) {
            return new CompilationResult(false, null, List.copyOf(errors));
        }

        String revisionHash = computeCanonicalHash(workspaceId, effectivePolicy, validSources, sortedRels);
        CompiledCatalog catalog = new CompiledCatalog(workspaceId, revisionHash, effectivePolicy, validSources, sortedRels);
        return new CompilationResult(true, catalog, List.of());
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

        return "sha256:" + ContentHash.sha256Hex(objectMapper.writeValueAsString(manifest));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
