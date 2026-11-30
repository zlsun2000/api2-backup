package com.example.drone.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** AI Agent 对话、计划、步骤与进度事件的数据结构。 */
public final class AgentModels {

    public static final String STATUS_PENDING_CONFIRM = "PENDING_CONFIRM";
    public static final String STATUS_INVALID = "INVALID";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELED = "CANCELED";

    public static final String STEP_PENDING = "PENDING";
    public static final String STEP_WAITING_CONFIRM = "WAITING_CONFIRM";
    public static final String STEP_RUNNING = "RUNNING";
    public static final String STEP_SUCCESS = "SUCCESS";
    public static final String STEP_FAILED = "FAILED";
    public static final String STEP_CANCELED = "CANCELED";

    public static final String RISK_LOW = "LOW";
    public static final String RISK_MEDIUM = "MEDIUM";
    public static final String RISK_HIGH = "HIGH";

    private AgentModels() {
    }

    public record ChatRequest(String message, String conversationId) {
    }

    public record ChatResponse(
            String generatedAt,
            String conversationId,
            String assistantText,
            PlanView plan,
            List<String> validationErrors,
            String llmModel
    ) {
    }

    public record PlanActionResponse(
            String generatedAt,
            boolean success,
            String message,
            PlanView plan
    ) {
    }

    public record ToolSummary(
            String name,
            String description,
            String risk,
            List<String> actions,
            Map<String, Object> schema
    ) {
    }

    public record ToolsResponse(String generatedAt, int total, List<ToolSummary> tools) {
    }

    public record PlanView(
            String planId,
            String conversationId,
            String userMessage,
            String assistantText,
            String summary,
            String status,
            String error,
            /** 执行结束后的自然语言汇报（成功/失败/取消），由 LLM 生成，失败时回退为结构化摘要。 */
            String report,
            String createdAt,
            String confirmedAt,
            List<StepView> steps
    ) {
    }

    public record StepView(
            String id,
            String tool,
            Map<String, Object> arguments,
            String risk,
            List<String> dependsOn,
            String reason,
            String status,
            boolean requiresConfirm,
            boolean approved,
            String result,
            String error,
            String startedAt,
            String finishedAt
    ) {
    }

    public record AgentEvent(
            String type,
            String planId,
            String stepId,
            String status,
            String message,
            PlanView plan,
            String at
    ) {
    }

    /** 计划内的可执步骤。字段可变，执行线程与 WebSocket 推送共享。 */
    public static final class AgentStep {

        private final String id;
        private final String tool;
        private final Map<String, Object> arguments;
        private final String risk;
        private final List<String> dependsOn;
        private final String reason;
        private final boolean requiresConfirm;
        private final CountDownLatch confirmLatch = new CountDownLatch(1);

        private volatile String status = STEP_PENDING;
        private volatile boolean approved;
        private volatile String result;
        private volatile String error;
        private volatile String startedAt;
        private volatile String finishedAt;

        public AgentStep(
                String id,
                String tool,
                Map<String, Object> arguments,
                String risk,
                List<String> dependsOn,
                String reason,
                boolean requiresConfirm
        ) {
            this.id = id;
            this.tool = tool;
            this.arguments = arguments == null ? new LinkedHashMap<>() : new LinkedHashMap<>(arguments);
            this.risk = risk;
            this.dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
            this.reason = reason;
            this.requiresConfirm = requiresConfirm;
        }

        public String id() {
            return id;
        }

        public String tool() {
            return tool;
        }

        public Map<String, Object> arguments() {
            return arguments;
        }

        public String risk() {
            return risk;
        }

        public List<String> dependsOn() {
            return dependsOn;
        }

        public boolean requiresConfirm() {
            return requiresConfirm;
        }

        public String reason() {
            return reason;
        }

        public String status() {
            return status;
        }

        public void status(String value) {
            this.status = value;
        }

        public String result() {
            return result;
        }

        public void result(String value) {
            this.result = value;
        }

        public String error() {
            return error;
        }

        public void error(String value) {
            this.error = value;
        }

        public void startedAt(String value) {
            this.startedAt = value;
        }

        public void finishedAt(String value) {
            this.finishedAt = value;
        }

        public boolean approved() {
            return approved;
        }

        public void approve() {
            this.approved = true;
            this.confirmLatch.countDown();
        }

        public void reject() {
            this.approved = false;
            this.confirmLatch.countDown();
        }

        public CountDownLatch confirmLatch() {
            return confirmLatch;
        }

        public StepView view() {
            return new StepView(
                    id,
                    tool,
                    new LinkedHashMap<>(arguments),
                    risk,
                    List.copyOf(dependsOn),
                    reason,
                    status,
                    requiresConfirm,
                    approved,
                    result,
                    error,
                    startedAt,
                    finishedAt
            );
        }
    }

    /** 一次对话产生的一份计划。状态变更通过 synchronized 保证可见性。 */
    public static final class AgentPlan {

        private final String planId;
        private final String conversationId;
        private final String userMessage;
        private final String assistantText;
        private final String summary;
        private final String createdAt;
        private final List<AgentStep> steps;
        private final List<String> validationErrors;
        private final String llmModel;

        private volatile String status;
        private volatile String error;
        private volatile String confirmedAt;
        private volatile String report;

        public AgentPlan(
                String planId,
                String conversationId,
                String userMessage,
                String assistantText,
                String summary,
                String status,
                List<AgentStep> steps,
                List<String> validationErrors,
                String llmModel,
                String createdAt
        ) {
            this.planId = planId;
            this.conversationId = conversationId;
            this.userMessage = userMessage;
            this.assistantText = assistantText;
            this.summary = summary;
            this.status = status;
            this.steps = steps == null ? new ArrayList<>() : new ArrayList<>(steps);
            this.validationErrors = validationErrors == null ? List.of() : List.copyOf(validationErrors);
            this.llmModel = llmModel;
            this.createdAt = createdAt;
        }

        public String planId() {
            return planId;
        }

        public String conversationId() {
            return conversationId;
        }

        public String userMessage() {
            return userMessage;
        }

        public String assistantText() {
            return assistantText;
        }

        public String summary() {
            return summary;
        }

        public String status() {
            return status;
        }

        public void status(String value) {
            this.status = value;
        }

        public String error() {
            return error;
        }

        public void error(String value) {
            this.error = value;
        }

        public String confirmedAt() {
            return confirmedAt;
        }

        public void confirmedAt(String value) {
            this.confirmedAt = value;
        }

        public String report() {
            return report;
        }

        public void report(String value) {
            this.report = value;
        }

        public List<AgentStep> steps() {
            return steps;
        }

        public List<String> validationErrors() {
            return validationErrors;
        }

        public String llmModel() {
            return llmModel;
        }

        public AgentStep step(String stepId) {
            for (AgentStep step : steps) {
                if (step.id().equals(stepId)) {
                    return step;
                }
            }
            return null;
        }

        public PlanView view() {
            List<StepView> stepViews = new ArrayList<>();
            for (AgentStep step : steps) {
                stepViews.add(step.view());
            }
            return new PlanView(
                    planId,
                    conversationId,
                    userMessage,
                    assistantText,
                    summary,
                    status,
                    error,
                    report,
                    createdAt,
                    confirmedAt,
                    stepViews
            );
        }
    }
}
