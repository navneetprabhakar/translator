package com.translator.runtime;

import com.translator.runtime.AgentContracts.AgentRole;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.List;

/**
 * Spring AI CallAdvisor enforcing server-owned RequestSecurityContext presence,
 * scopeId propagation, and tool blocking during packaging repair.
 *
 * @author navneet.prabhakar
 */
public class PlanningToolAdvisor implements CallAdvisor {

    public static final String CTX_SECURITY = "securityContext";
    public static final String CTX_SCOPE_ID = "scopeId";
    public static final String CTX_AGENT_ROLE = "agentRole";
    public static final String CTX_REPAIR_MODE = "packagingRepairMode";

    private final AgentRole role;
    private final RequestSecurityContext securityContext;
    private final String scopeId;
    private final boolean packagingRepairMode;

    public PlanningToolAdvisor(
            AgentRole role,
            RequestSecurityContext securityContext,
            String scopeId,
            boolean packagingRepairMode
    ) {
        this.role = role;
        this.securityContext = securityContext;
        this.scopeId = scopeId;
        this.packagingRepairMode = packagingRepairMode;
    }

    @Override
    public String getName() {
        return "PlanningToolAdvisor[" + role.configKey() + "]";
    }

    @Override
    public int getOrder() {
        return 0;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        if (securityContext == null) {
            throw new SecurityException("Missing server-owned RequestSecurityContext in advisor");
        }
        Prompt prompt = request.prompt();
        if (packagingRepairMode && prompt.getOptions() instanceof ToolCallingChatOptions toolOpts) {
            ChatOptions stripped = ToolCallingChatOptions.builder()
                    .model(toolOpts.getModel())
                    .temperature(toolOpts.getTemperature())
                    .toolCallbacks(List.of())
                    .build();
            Prompt updatedPrompt = prompt.mutate().chatOptions(stripped).build();
            ChatClientRequest updated = request.mutate()
                    .prompt(updatedPrompt)
                    .context(CTX_SECURITY, securityContext)
                    .context(CTX_SCOPE_ID, scopeId)
                    .context(CTX_AGENT_ROLE, role.name())
                    .context(CTX_REPAIR_MODE, true)
                    .build();
            return chain.nextCall(updated);
        }

        ChatClientRequest enriched = request.mutate()
                .context(CTX_SECURITY, securityContext)
                .context(CTX_SCOPE_ID, scopeId)
                .context(CTX_AGENT_ROLE, role.name())
                .context(CTX_REPAIR_MODE, packagingRepairMode)
                .build();
        return chain.nextCall(enriched);
    }
}
