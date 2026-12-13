package com.translator.runtime;

import com.translator.analysis.MetricsAnalyserService;
import com.translator.analysis.MetricsAnalyserService.DecompositionResult;
import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Governed RCA agent boundary.
 * Uses deterministic MetricsAnalyserService when inputs exist and fails closed
 * with INCONCLUSIVE when required P6 temporal/playbook evidence is unavailable.
 *
 * @author navneet.prabhakar
 */
@Service
public class RcaAgent {

    private final FeatureFlagService featureFlags;
    private final MetricsAnalyserService analyserService;

    public RcaAgent(FeatureFlagService featureFlags, MetricsAnalyserService analyserService) {
        this.featureFlags = featureFlags;
        this.analyserService = analyserService;
    }

    public PlanningPacket investigate(
            RequestSecurityContext ctx,
            String connectionId,
            String question,
            List<AgentHopRecord> hops
    ) {
        long start = System.currentTimeMillis();
        boolean rcaEnabled = featureFlags.isFeatureEnabled(ctx, "rca.enabled");
        String canonicalScope = ctx.workspaceId() + "/" + ctx.tenantId() + " (" + connectionId + ")";

        if (!rcaEnabled) {
            hops.add(new AgentHopRecord(
                    AgentRole.RCA,
                    "rca_gate",
                    "INCONCLUSIVE",
                    System.currentTimeMillis() - start,
                    "rca.enabled flag is false"
            ));
            return new PlanningPacket(
                    "INCONCLUSIVE",
                    canonicalScope,
                    List.of("RCA request routed to governed RCA boundary: " + question),
                    null,
                    null,
                    List.of(),
                    List.of("Deterministic T0-T3 RCA is disabled; enable rca.enabled and temporal playbooks.")
            );
        }

        hops.add(new AgentHopRecord(
                AgentRole.RCA,
                "rca_gate",
                "INCONCLUSIVE",
                System.currentTimeMillis() - start,
                "T3 temporal history requires P6 playbook bindings"
        ));
        return new PlanningPacket(
                "INCONCLUSIVE",
                canonicalScope,
                List.of("RCA gate checked"),
                null,
                null,
                List.of(),
                List.of("Missing baseline/incident EvidenceStore bindings and T3 temporal history.")
        );
    }

    public DecompositionResult computeAdditiveContribution(
            Map<String, BigDecimal> coefficients,
            BigDecimal constantTerm,
            Map<String, BigDecimal> baseline,
            Map<String, BigDecimal> incident
    ) {
        return analyserService.decomposeAdditiveExact(coefficients, constantTerm, baseline, incident);
    }
}
