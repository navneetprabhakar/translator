package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentHopRecord;
import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.runtime.AgentContracts.PlanningPacket;
import com.translator.state.repository.FeatureFlagService;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Governed RCA agent boundary.
 *
 * @author navneet.prabhakar
 */
@Service
@AnalyticsEnabled
public class RcaAgent {

    private final FeatureFlagService featureFlags;

    public RcaAgent(FeatureFlagService featureFlags) {
        this.featureFlags = featureFlags;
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
                    List.of(),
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
}
