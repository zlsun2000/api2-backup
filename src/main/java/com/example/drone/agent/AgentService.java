package com.example.drone.agent;

import com.example.drone.devices.DeviceManagementService;
import com.example.drone.devices.DeviceModels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * AI Agent 主流程：对话 → 计划 → 人工确认 → 依赖顺序执行 → 实时进度。
 *
 * <p>安全边界：{@link #chat} 只读取 MCP 工具元数据，不调用任何业务工具；
 * 唯一会触发 {@code tools/call} 的入口是 {@link #confirm}（计划确认）与
 * {@link #confirmStep}（高风险步骤确认）。</p>
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final long HIGH_RISK_WAIT_MINUTES = 15;

    private final AgentPlanner planner;
    private final AgentMcpClient mcpClient;
    private final AgentToolPolicy policy;
    private final DeviceManagementService deviceService;
    private final AgentSocketHub socketHub;
    private final ObjectMapper objectMapper;
    private final Map<String, AgentModels.AgentPlan> plans = new ConcurrentHashMap<>();
    private final AtomicInteger threadSeq = new AtomicInteger();

    /**
     * AI Copilot 总开关（{@code agent.enabled}）：关闭时不读取 MCP 工具、不调用任何
     * LLM 接口；需要临时关闭时设置 {@code AGENT_ENABLED=false}。
     */
    @Value("${agent.enabled:false}")
    private boolean enabled;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "agent-executor-" + threadSeq.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    public AgentService(
            AgentPlanner planner,
            AgentMcpClient mcpClient,
            AgentToolPolicy policy,
            DeviceManagementService deviceService,
            AgentSocketHub socketHub,
            ObjectMapper objectMapper
    ) {
        this.planner = planner;
        this.mcpClient = mcpClient;
        this.policy = policy;
        this.deviceService = deviceService;
        this.socketHub = socketHub;
        this.objectMapper = objectMapper;
    }

    public AgentModels.ChatResponse chat(AgentModels.ChatRequest request) {
        ensureEnabled();
        String message = request == null || request.message() == null ? "" : request.message().trim();
        if (message.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息不能为空");
        }
        if (message.length() > 2000) {
            message = message.substring(0, 2000);
        }
        String conversationId = request.conversationId();
        if (conversationId == null || conversationId.isBlank()) {
            conversationId = UUID.randomUUID().toString();
        }
        AgentPlanner.PlannerContext context = buildContext();
        AgentModels.AgentPlan plan = planner.createPlan(conversationId, message, context);
        plans.put(plan.planId(), plan);
        String notice = AgentModels.STATUS_PENDING_CONFIRM.equals(plan.status())
                ? "计划已生成，等待人工确认"
                : AgentModels.STATUS_INVALID.equals(plan.status())
                        ? "计划未通过校验，已拒绝执行"
                        : "已完成规划，无需调用工具";
        publish(plan, "plan", null, notice);
        return new AgentModels.ChatResponse(
                Instant.now().toString(),
                conversationId,
                plan.assistantText(),
                plan.view(),
                plan.validationErrors(),
                plan.llmModel()
        );
    }

    public AgentModels.PlanView plan(String planId) {
        return require(planId).view();
    }

    public AgentModels.PlanActionResponse confirm(String planId) {
        ensureEnabled();
        AgentModels.AgentPlan plan = require(planId);
        synchronized (plan) {
            if (!AgentModels.STATUS_PENDING_CONFIRM.equals(plan.status())) {
                throw conflict("计划当前状态为 " + plan.status() + "，不能确认执行");
            }
            plan.status(AgentModels.STATUS_RUNNING);
            plan.confirmedAt(Instant.now().toString());
        }
        publish(plan, "plan", null, "计划已确认，开始按依赖顺序执行");
        executor.submit(() -> execute(plan));
        return new AgentModels.PlanActionResponse(
                Instant.now().toString(), true, "计划已确认并开始执行", plan.view());
    }

    public AgentModels.PlanActionResponse confirmStep(String planId, String stepId) {
        ensureEnabled();
        AgentModels.AgentPlan plan = require(planId);
        AgentModels.AgentStep step = plan.step(stepId);
        if (step == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "步骤不存在：" + stepId);
        }
        synchronized (plan) {
            if (!AgentModels.STATUS_RUNNING.equals(plan.status())) {
                throw conflict("计划未处于执行中");
            }
            if (!AgentModels.STEP_WAITING_CONFIRM.equals(step.status())) {
                throw conflict("步骤当前状态为 " + step.status() + "，不需要确认");
            }
            if (!step.requiresConfirm()) {
                throw conflict("该步骤不是高风险步骤");
            }
            step.approve();
        }
        publish(plan, "step", stepId, "高风险步骤已确认，继续执行");
        return new AgentModels.PlanActionResponse(
                Instant.now().toString(), true, "高风险步骤已确认", plan.view());
    }

    public AgentModels.PlanActionResponse cancel(String planId) {
        AgentModels.AgentPlan plan = require(planId);
        synchronized (plan) {
            if (AgentModels.STATUS_SUCCESS.equals(plan.status())
                    || AgentModels.STATUS_FAILED.equals(plan.status())
                    || AgentModels.STATUS_CANCELED.equals(plan.status())) {
                throw conflict("计划已结束，无法取消");
            }
            plan.status(AgentModels.STATUS_CANCELED);
            plan.error("用户取消执行");
            for (AgentModels.AgentStep step : plan.steps()) {
                if (AgentModels.STEP_PENDING.equals(step.status())
                        || AgentModels.STEP_WAITING_CONFIRM.equals(step.status())) {
                    step.status(AgentModels.STEP_CANCELED);
                    step.reject();
                }
            }
        }
        publish(plan, "plan", null, "计划已取消");
        // 取消也属于执行结束：补生成汇报并广播 done，保证前端无论从哪个事件收尾都有完整说明。
        finish(plan);
        return new AgentModels.PlanActionResponse(
                Instant.now().toString(), true, "计划已取消", plan.view());
    }

    public AgentModels.ToolsResponse tools() {
        ensureEnabled();
        try {
            List<AgentModels.ToolSummary> tools = policy.summarize(mcpClient.tools());
            return new AgentModels.ToolsResponse(Instant.now().toString(), tools.size(), tools);
        } catch (RuntimeException error) {
            return new AgentModels.ToolsResponse(Instant.now().toString(), 0, List.of());
        }
    }

    private void ensureEnabled() {
        if (!enabled) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "AI Copilot 已关闭（agent.enabled=false）");
        }
    }

    private void execute(AgentModels.AgentPlan plan) {
        String currentStepId = null;
        try {
            for (AgentModels.AgentStep step : plan.steps()) {
                currentStepId = step.id();
                if (AgentModels.STATUS_CANCELED.equals(plan.status())) {
                    if (AgentModels.STEP_PENDING.equals(step.status())) {
                        step.status(AgentModels.STEP_CANCELED);
                    }
                    continue;
                }
                if (step.requiresConfirm() && !step.approved()) {
                    step.status(AgentModels.STEP_WAITING_CONFIRM);
                    publish(plan, "awaiting_confirm", step.id(),
                            "高风险步骤等待单独确认：" + step.tool());
                    boolean approved = step.confirmLatch().await(
                            HIGH_RISK_WAIT_MINUTES, TimeUnit.MINUTES);
                    if (!approved) {
                        fail(plan, step, "高风险步骤确认超时");
                        return;
                    }
                    if (!step.approved() || AgentModels.STATUS_CANCELED.equals(plan.status())) {
                        step.status(AgentModels.STEP_CANCELED);
                        finish(plan);
                        return;
                    }
                }

                step.status(AgentModels.STEP_RUNNING);
                step.startedAt(Instant.now().toString());
                publish(plan, "step", step.id(), "开始调用 " + step.tool());

                Map<String, Object> arguments = new LinkedHashMap<>(step.arguments());
                applyConfirmFlag(step.tool(), arguments);
                AgentMcpClient.ToolOutcome outcome = mcpClient.callTool(step.tool(), arguments);
                if (!outcome.success()) {
                    fail(plan, step, outcome.error());
                    return;
                }
                step.result(summarize(outcome));
                step.status(AgentModels.STEP_SUCCESS);
                step.finishedAt(Instant.now().toString());
                publish(plan, "step", step.id(), step.tool() + " 执行成功");
                if (AgentModels.STATUS_CANCELED.equals(plan.status())) {
                    for (AgentModels.AgentStep rest : plan.steps()) {
                        if (AgentModels.STEP_PENDING.equals(rest.status())) {
                            rest.status(AgentModels.STEP_CANCELED);
                        }
                    }
                    finish(plan);
                    return;
                }
            }
            finish(plan);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            plan.status(AgentModels.STATUS_FAILED);
            plan.error("执行被中断");
            finish(plan);
        } catch (Exception error) {
            log.error("Agent 计划执行异常 plan={}", plan.planId(), error);
            AgentModels.AgentStep step = currentStepId == null ? null : plan.step(currentStepId);
            if (step != null && AgentModels.STEP_RUNNING.equals(step.status())) {
                fail(plan, step, error.getMessage());
            } else {
                plan.status(AgentModels.STATUS_FAILED);
                plan.error(error.getMessage());
                publish(plan, "plan", null, "执行失败：" + error.getMessage());
                // 无具体失败步骤（如规划阶段异常）：同样走 finish，确保有 AI 汇报与 done 事件。
                finish(plan);
            }
        }
    }

    private void fail(AgentModels.AgentPlan plan, AgentModels.AgentStep step, String error) {
        step.status(AgentModels.STEP_FAILED);
        step.error(error == null ? "工具执行失败" : error);
        step.finishedAt(Instant.now().toString());
        plan.status(AgentModels.STATUS_FAILED);
        plan.error(step.tool() + " 执行失败：" + step.error());
        publish(plan, "step", step.id(), plan.error());
        for (AgentModels.AgentStep rest : plan.steps()) {
            if (AgentModels.STEP_PENDING.equals(rest.status())) {
                rest.status(AgentModels.STEP_CANCELED);
                rest.error("前置步骤失败，未执行");
            }
        }
        finish(plan);
    }

    private void finish(AgentModels.AgentPlan plan) {
        if (AgentModels.STATUS_RUNNING.equals(plan.status())) {
            boolean allSuccess = plan.steps().stream()
                    .allMatch(step -> AgentModels.STEP_SUCCESS.equals(step.status()));
            plan.status(allSuccess ? AgentModels.STATUS_SUCCESS : AgentModels.STATUS_FAILED);
            if (!allSuccess && plan.error() == null) {
                plan.error("存在未成功的步骤");
            }
        }
        // 执行结束一定要向用户汇报：优先让 LLM 根据真实执行结果生成自然语言总结，
        // 调用失败或取消时回退为确定性的结构化摘要，避免“跑完没有任何反馈”。
        String report = buildFallbackReport(plan);
        if (!AgentModels.STATUS_CANCELED.equals(plan.status())) {
            try {
                String aiReport = planner.summarizeExecution(plan.view());
                if (aiReport != null && !aiReport.isBlank()) {
                    report = aiReport;
                }
            } catch (RuntimeException error) {
                log.debug("生成执行汇报失败，使用结构化摘要：{}", error.getMessage());
            }
        }
        plan.report(report);
        publish(plan, "done", null, report);
    }

    /** 不依赖 LLM 的兜底汇报：状态 + 每步工具、结果摘要或错误。 */
    private String buildFallbackReport(AgentModels.AgentPlan plan) {
        StringBuilder text = new StringBuilder();
        List<AgentModels.AgentStep> steps = plan.steps();
        long success = steps.stream()
                .filter(step -> AgentModels.STEP_SUCCESS.equals(step.status()))
                .count();
        switch (plan.status()) {
            case AgentModels.STATUS_SUCCESS ->
                    text.append("任务执行完成：共 ").append(steps.size()).append(" 步，全部成功。\n");
            case AgentModels.STATUS_FAILED -> {
                text.append("任务执行失败：共 ").append(steps.size())
                        .append(" 步，成功 ").append(success).append(" 步。\n");
                if (plan.error() != null) {
                    text.append("原因：").append(plan.error()).append('\n');
                }
            }
            case AgentModels.STATUS_CANCELED -> text.append("任务已取消，未执行完的步骤已跳过。\n");
            default -> text.append("执行结束：").append(plan.status()).append('\n');
        }
        int index = 1;
        for (AgentModels.AgentStep step : steps) {
            text.append(index++).append(". ").append(step.tool()).append("：");
            if (AgentModels.STEP_SUCCESS.equals(step.status())) {
                text.append("成功");
                String snippet = oneLine(step.result(), 200);
                if (!snippet.isEmpty()) {
                    text.append("，结果摘要：").append(snippet);
                }
            } else if (AgentModels.STEP_FAILED.equals(step.status())) {
                text.append("失败");
                String snippet = oneLine(step.error(), 200);
                if (!snippet.isEmpty()) {
                    text.append("，原因：").append(snippet);
                }
            } else {
                text.append("未执行");
            }
            text.append('\n');
        }
        return text.toString().trim();
    }

    private static String oneLine(String value, int max) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String line = value.replaceAll("\\s+", " ").trim();
        return line.length() <= max ? line : line.substring(0, max) + "…";
    }

    private void applyConfirmFlag(String tool, Map<String, Object> arguments) {
        try {
            JsonNode catalog = mcpClient.tools();
            if (catalog == null || !catalog.isArray()) {
                return;
            }
            for (JsonNode item : catalog) {
                if (!tool.equals(item.path("name").asText())) {
                    continue;
                }
                JsonNode confirm = item.path("inputSchema").path("properties").path("confirm");
                if (confirm.isObject()) {
                    arguments.put("confirm", true);
                }
                return;
            }
        } catch (RuntimeException error) {
            log.debug("读取工具 {} 的 confirm 字段失败：{}", tool, error.getMessage());
        }
    }

    private String summarize(AgentMcpClient.ToolOutcome outcome) {
        String text = outcome.text() == null ? "" : outcome.text();
        if (outcome.data() != null) {
            try {
                text = objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(outcome.data());
            } catch (Exception ignored) {
                // 保留原始文本
            }
        }
        if (text.length() > 6000) {
            text = text.substring(0, 6000) + "\n…（已截断）";
        }
        return text;
    }

    private AgentPlanner.PlannerContext buildContext() {
        List<AgentPlanner.DeviceRef> devices = new ArrayList<>();
        try {
            DeviceModels.TopologyResponse topology = deviceService.topology(false);
            if (topology != null && topology.devices() != null) {
                for (DeviceModels.DeviceSummary device : topology.devices()) {
                    String type = device.category() == null ? "unknown" : device.category();
                    if ("gateway".equals(type)) {
                        type = "base_station";
                    }
                    devices.add(new AgentPlanner.DeviceRef(
                            device.sn(),
                            device.nickname() != null ? device.nickname() : device.name(),
                            type,
                            device.online()
                    ));
                }
            }
        } catch (RuntimeException error) {
            log.warn("读取设备上下文失败：{}", error.getMessage());
        }
        return new AgentPlanner.PlannerContext(Instant.now().toString(), devices);
    }

    private void publish(
            AgentModels.AgentPlan plan,
            String type,
            String stepId,
            String message
    ) {
        try {
            AgentModels.AgentEvent event = new AgentModels.AgentEvent(
                    type,
                    plan.planId(),
                    stepId,
                    plan.status(),
                    message,
                    plan.view(),
                    Instant.now().toString()
            );
            socketHub.broadcast(objectMapper.writeValueAsString(event));
        } catch (Exception error) {
            log.debug("推送 Agent 事件失败：{}", error.getMessage());
        }
    }

    private AgentModels.AgentPlan require(String planId) {
        AgentModels.AgentPlan plan = plans.get(planId);
        if (plan == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "计划不存在：" + planId);
        }
        return plan;
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
