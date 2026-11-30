package com.example.drone.agent;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgentService agentService;
    private final AgentMcpClient mcpClient;

    public AgentController(AgentService agentService, AgentMcpClient mcpClient) {
        this.agentService = agentService;
        this.mcpClient = mcpClient;
    }

    /** 对话并生成计划。此接口只读取 MCP 工具元数据，不会调用任何业务工具。 */
    @PostMapping("/chat")
    public AgentModels.ChatResponse chat(@RequestBody AgentModels.ChatRequest request) {
        return agentService.chat(request);
    }

    @GetMapping("/plans/{planId}")
    public AgentModels.PlanView plan(@PathVariable String planId) {
        return agentService.plan(planId);
    }

    /** 人工确认整份计划后才会触发任何工具调用。 */
    @PostMapping("/plans/{planId}/confirm")
    public AgentModels.PlanActionResponse confirm(@PathVariable String planId) {
        return agentService.confirm(planId);
    }

    /** 高风险单步确认。 */
    @PostMapping("/plans/{planId}/steps/{stepId}/confirm")
    public AgentModels.PlanActionResponse confirmStep(
            @PathVariable String planId,
            @PathVariable String stepId
    ) {
        return agentService.confirmStep(planId, stepId);
    }

    @PostMapping("/plans/{planId}/cancel")
    public AgentModels.PlanActionResponse cancel(@PathVariable String planId) {
        return agentService.cancel(planId);
    }

    @GetMapping("/tools")
    public AgentModels.ToolsResponse tools() {
        return agentService.tools();
    }

    @GetMapping("/health")
    public AgentHealth health() {
        return new AgentHealth(
                mcpClient.ready(),
                mcpClient.lastError(),
                mcpClient.toolsLoadedAt()
        );
    }

    public record AgentHealth(boolean mcpReady, String lastError, long toolsLoadedAt) {
    }
}
