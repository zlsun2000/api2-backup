package com.example.drone.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 使用当前会话的 AI 能力（Anthropic 兼容接口）生成结构化执行计划，
 * 并由 {@link AgentToolPolicy} 完成白名单与 Schema 校验。
 */
@Component
public class AgentPlanner {

    private static final Logger log = LoggerFactory.getLogger(AgentPlanner.class);
    private static final int MAX_STEPS = 8;

    public record DeviceRef(String sn, String name, String type, boolean online) {
    }

    public record PlannerContext(String currentTime, List<DeviceRef> devices) {

        public String describe() {
            StringBuilder text = new StringBuilder();
            text.append("当前时间：").append(currentTime).append('\n');
            text.append("已知设备（优先使用这些 SN，不要编造）：\n");
            if (devices == null || devices.isEmpty()) {
                text.append("- 无\n");
            } else {
                for (DeviceRef device : devices) {
                    text.append("- sn=").append(device.sn())
                            .append("，名称=").append(device.name())
                            .append("，类型=").append(device.type())
                            .append("，在线=").append(device.online())
                            .append('\n');
                }
            }
            return text.toString();
        }
    }

    private final ObjectMapper objectMapper;
    private final AgentToolPolicy policy;
    private final AgentMcpClient mcpClient;
    private final HttpClient httpClient;

    @Value("${agent.llm.base-url:https://api.deepseek.com/anthropic}")
    private String llmBaseUrl;

    @Value("${agent.llm.api-key:}")
    private String llmApiKey;

    @Value("${agent.llm.auth-token:}")
    private String llmAuthToken;

    @Value("${agent.llm.model:deepseek-flash}")
    private String llmModel;

    public AgentPlanner(ObjectMapper objectMapper, AgentToolPolicy policy, AgentMcpClient mcpClient) {
        this.objectMapper = objectMapper;
        this.policy = policy;
        this.mcpClient = mcpClient;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public AgentModels.AgentPlan createPlan(
            String conversationId,
            String message,
            PlannerContext context
    ) {
        String planId = UUID.randomUUID().toString();
        String createdAt = Instant.now().toString();
        JsonNode catalog;
        try {
            catalog = mcpClient.tools();
        } catch (RuntimeException error) {
            log.warn("读取 MCP 工具目录失败，计划无法校验：{}", error.getMessage());
            catalog = objectMapper.createArrayNode();
        }
        List<AgentModels.ToolSummary> tools = policy.summarize(catalog);

        Draft draft = null;
        List<String> errors = List.of();
        String usedModel = llmModel;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                draft = requestPlan(message, context, tools, errors);
                errors = validate(draft, catalog);
                if (errors.isEmpty()) {
                    break;
                }
                log.info("第 {} 次计划 Schema 校验失败：{}", attempt + 1, errors);
            } catch (Exception error) {
                log.warn("LLM 规划失败（第 {} 次）：{}", attempt + 1, error.getMessage());
                errors = List.of("模型调用失败：" + error.getMessage());
                draft = null;
            }
        }

        if (draft == null || !errors.isEmpty()) {
            Draft fallback = fallbackPlan(message, context, errors);
            List<String> fallbackErrors = validate(fallback, catalog);
            if (fallbackErrors.isEmpty()) {
                draft = fallback;
                errors = List.of();
                usedModel = "fallback";
            } else {
                if (draft == null) {
                    draft = fallback;
                }
                errors = new ArrayList<>(errors);
                errors.addAll(fallbackErrors);
                return new AgentModels.AgentPlan(
                        planId,
                        conversationId,
                        message,
                        draft.assistant,
                        draft.summary,
                        AgentModels.STATUS_INVALID,
                        List.of(),
                        errors,
                        usedModel,
                        createdAt
                );
            }
        }

        List<AgentModels.AgentStep> steps = buildSteps(draft, catalog);
        List<String> orderErrors = new ArrayList<>();
        steps = topologicalOrder(steps, orderErrors);
        if (!orderErrors.isEmpty()) {
            return new AgentModels.AgentPlan(
                    planId,
                    conversationId,
                    message,
                    draft.assistant,
                    draft.summary,
                    AgentModels.STATUS_INVALID,
                    steps,
                    orderErrors,
                    usedModel,
                    createdAt
            );
        }
        String status = steps.stream().anyMatch(AgentModels.AgentStep::requiresConfirm)
                || !steps.isEmpty()
                ? AgentModels.STATUS_PENDING_CONFIRM
                : AgentModels.STATUS_SUCCESS;
        return new AgentModels.AgentPlan(
                planId,
                conversationId,
                message,
                draft.assistant,
                draft.summary,
                status,
                steps,
                List.of(),
                usedModel,
                createdAt
        );
    }

    private record Draft(String assistant, String summary, List<DraftStep> steps) {
    }

    private record DraftStep(
            String id,
            String tool,
            Map<String, Object> arguments,
            List<String> dependsOn,
            String reason
    ) {
    }

    private Draft requestPlan(
            String message,
            PlannerContext context,
            List<AgentModels.ToolSummary> tools,
            List<String> previousErrors
    ) throws Exception {
        String system = systemPrompt(tools);
        StringBuilder user = new StringBuilder();
        user.append(context.describe()).append('\n');
        user.append("用户需求：").append(message).append('\n');
        if (previousErrors != null && !previousErrors.isEmpty()) {
            user.append("\n上一次计划未通过校验，请修正后重新输出：\n");
            for (String error : previousErrors) {
                user.append("- ").append(error).append('\n');
            }
        }
        user.append("\n只输出一个 JSON 对象，不要输出 Markdown 或解释文字。");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", llmModel);
        body.put("max_tokens", 2400);
        body.put("system", system);
        body.put("messages", List.of(Map.of("role", "user", "content", user.toString())));
        HttpRequest request = HttpRequest.newBuilder(URI.create(llmBaseUrl + "/v1/messages"))
                .timeout(Duration.ofSeconds(75))
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .header("x-api-key", llmApiKey == null ? "" : llmApiKey)
                .header("authorization", "Bearer " + (llmAuthToken == null ? "" : llmAuthToken))
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = httpClient.send(request,
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("LLM HTTP " + response.statusCode() + "：" + truncate(response.body(), 300));
        }
        JsonNode root = objectMapper.readTree(response.body());
        StringBuilder text = new StringBuilder();
        JsonNode content = root.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asText())) {
                    text.append(block.path("text").asText(""));
                }
            }
        }
        return parseDraft(text.toString());
    }

    /**
     * 执行结束后让 LLM 用中文向用户汇报本次任务结果。
     *
     * <p>只做“结果转述”，不再规划新动作；任何异常都返回 null，
     * 由 {@link AgentService} 回退为确定性的结构化摘要，保证一定能汇报。</p>
     */
    public String summarizeExecution(AgentModels.PlanView plan) {
        if (plan == null) {
            return null;
        }
        try {
            StringBuilder data = new StringBuilder();
            data.append("用户原始需求：").append(plan.userMessage() == null ? "" : plan.userMessage()).append('\n');
            data.append("计划目标：").append(plan.summary() == null ? "" : plan.summary()).append('\n');
            data.append("最终状态：").append(plan.status()).append('\n');
            if (plan.error() != null && !plan.error().isBlank()) {
                data.append("失败原因：").append(plan.error()).append('\n');
            }
            data.append("步骤明细：\n");
            int index = 1;
            List<AgentModels.StepView> steps = plan.steps() == null ? List.of() : plan.steps();
            for (AgentModels.StepView step : steps) {
                data.append(index++).append(". 工具=").append(step.tool())
                        .append("；状态=").append(step.status()).append('\n');
                if (step.arguments() != null && !step.arguments().isEmpty()) {
                    data.append("   参数：").append(truncate(compact(step.arguments()), 500)).append('\n');
                }
                if (step.result() != null && !step.result().isBlank()) {
                    data.append("   结果：").append(truncate(step.result(), 1600)).append('\n');
                }
                if (step.error() != null && !step.error().isBlank()) {
                    data.append("   错误：").append(truncate(step.error(), 600)).append('\n');
                }
            }
            String system = """
                    你是「苍穹星链无人机管理平台」的 AI 飞行助手，刚刚按已确认的计划执行完任务。
                    请根据给出的执行明细，用中文向用户做最终汇报：
                    1. 第一句明确整体结果（成功、部分失败或失败）；
                    2. 再分点说明每一步做了什么、关键结果（设备/任务名称、数量、状态、时间等具体信息），失败时说明原因和下一步建议；
                    3. 只依据执行明细，不要编造未出现的数据；明细为空时说明没有可汇报的数据；
                    4. 不要输出 JSON、Markdown 代码块或标题，直接输出纯文本，控制在 300 字以内。
                    """;
            String text = requestText(system, data.toString(), 700);
            return text == null || text.isBlank() ? null : text.trim();
        } catch (Exception error) {
            log.warn("生成执行汇报失败：{}", error.getMessage());
            return null;
        }
    }

    /** 简单文本补全（Anthropic 兼容 messages 接口），返回全部 text 块拼接。 */
    private String requestText(String system, String user, int maxTokens) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", llmModel);
        body.put("max_tokens", maxTokens);
        body.put("system", system);
        body.put("messages", List.of(Map.of("role", "user", "content", user)));
        HttpRequest request = HttpRequest.newBuilder(URI.create(llmBaseUrl + "/v1/messages"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .header("x-api-key", llmApiKey == null ? "" : llmApiKey)
                .header("authorization", "Bearer " + (llmAuthToken == null ? "" : llmAuthToken))
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> response = httpClient.send(request,
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("LLM HTTP " + response.statusCode() + "："
                    + truncate(response.body(), 300));
        }
        JsonNode root = objectMapper.readTree(response.body());
        StringBuilder text = new StringBuilder();
        JsonNode content = root.path("content");
        if (content.isArray()) {
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asText())) {
                    text.append(block.path("text").asText(""));
                }
            }
        }
        return text.toString();
    }

    private String compact(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ignored) {
            return String.valueOf(value);
        }
    }

    private String systemPrompt(List<AgentModels.ToolSummary> tools) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("""
                你是「苍穹星链无人机管理平台」的 AI 飞行助手。
                你的任务：把用户的自然语言需求拆解为可执行的结构化计划，只能使用下方 MCP 白名单工具。

                输出格式（严格 JSON，不要 Markdown 代码块）：
                {
                  "assistant": "给用户看的简短中文说明",
                  "summary": "计划目标一句话",
                  "steps": [
                    {
                      "id": "s1",
                      "tool": "工具名",
                      "arguments": { 工具参数对象 },
                      "dependsOn": ["前置步骤 id"],
                      "reason": "为什么需要这一步"
                    }
                  ]
                }

                规则：
                1. 只允许使用白名单中的工具；工具名必须完全一致。
                2. 参数必须符合工具的 inputSchema；必填项必须提供；不要添加 Schema 未定义的参数。
                3. 写操作若 Schema 要求 confirm，请填 false；人工确认后系统会在执行时置为 true。
                4. 步骤按依赖顺序排列，dependsOn 只能引用前面的 id；最多 8 步。
                5. 不要编造设备 SN、任务 UUID、航线 UUID；优先使用已知设备列表中的 SN。
                6. 如果用户只是询问或无需工具，steps 返回空数组，并在 assistant 中回答。
                7. 不承诺定时/周期任务。高风险动作仍可规划，系统会要求人工逐项确认。
                8. 只输出 JSON，不要输出思考过程。

                白名单工具目录：
                """);
        for (AgentModels.ToolSummary tool : tools) {
            prompt.append("\n### ").append(tool.name()).append('\n');
            if (tool.description() != null) {
                prompt.append(truncate(tool.description(), 240)).append('\n');
            }
            if (tool.actions() != null && !tool.actions().isEmpty()) {
                prompt.append("允许 action：").append(String.join(", ", tool.actions())).append('\n');
            }
            try {
                prompt.append("inputSchema：")
                        .append(truncate(objectMapper.writeValueAsString(tool.schema()), 2200))
                        .append('\n');
            } catch (Exception ignored) {
                prompt.append("inputSchema：{}\n");
            }
        }
        return prompt.toString();
    }

    private Draft parseDraft(String raw) throws Exception {
        String text = raw == null ? "" : raw.trim();
        int fence = text.indexOf("```");
        if (fence >= 0) {
            int start = text.indexOf('\n', fence);
            int end = text.lastIndexOf("```");
            if (start >= 0 && end > start) {
                text = text.substring(start + 1, end).trim();
            }
        }
        int first = text.indexOf('{');
        int last = text.lastIndexOf('}');
        if (first < 0 || last <= first) {
            throw new IllegalStateException("模型未返回 JSON 计划");
        }
        JsonNode root = objectMapper.readTree(text.substring(first, last + 1));
        String assistant = root.path("assistant").asText("");
        String summary = root.path("summary").asText("");
        List<DraftStep> steps = new ArrayList<>();
        JsonNode stepsNode = root.path("steps");
        if (stepsNode.isArray()) {
            int index = 0;
            for (JsonNode step : stepsNode) {
                if (index++ >= MAX_STEPS) {
                    break;
                }
                String id = step.path("id").asText("s" + index);
                String tool = step.path("tool").asText("");
                @SuppressWarnings("unchecked")
                Map<String, Object> arguments = step.path("arguments").isObject()
                        ? objectMapper.convertValue(step.path("arguments"), Map.class)
                        : new LinkedHashMap<>();
                List<String> dependsOn = new ArrayList<>();
                JsonNode deps = step.path("dependsOn");
                if (deps.isArray()) {
                    for (JsonNode dep : deps) {
                        dependsOn.add(dep.asText());
                    }
                }
                String reason = step.path("reason").asText("");
                steps.add(new DraftStep(id, tool, arguments, dependsOn, reason));
            }
        }
        if (assistant.isBlank() && !summary.isBlank()) {
            assistant = summary;
        }
        if (assistant.isBlank()) {
            assistant = "已生成执行计划，请确认后执行。";
        }
        return new Draft(assistant, summary, steps);
    }

    private List<String> validate(Draft draft, JsonNode catalog) {
        List<String> errors = new ArrayList<>();
        if (draft == null) {
            return List.of("未能生成计划");
        }
        Map<String, JsonNode> schemas = schemaIndex(catalog);
        Set<String> ids = new LinkedHashSet<>();
        for (DraftStep step : draft.steps) {
            if (step.id() == null || step.id().isBlank()) {
                errors.add("步骤 id 不能为空");
                continue;
            }
            if (!ids.add(step.id())) {
                errors.add("步骤 id 重复：" + step.id());
            }
            if (step.tool() == null || step.tool().isBlank()) {
                errors.add(step.id() + "：缺少工具名");
                continue;
            }
            if (!schemas.containsKey(step.tool())) {
                errors.add(step.id() + "：MCP 中不存在工具 " + step.tool());
                continue;
            }
            errors.addAll(policy.validateStep(
                    step.id(), step.tool(), step.arguments(), schemas.get(step.tool())));
        }
        for (DraftStep step : draft.steps) {
            for (String dep : step.dependsOn()) {
                if (!ids.contains(dep)) {
                    errors.add(step.id() + "：依赖的步骤不存在 " + dep);
                }
                if (dep.equals(step.id())) {
                    errors.add(step.id() + "：不能依赖自身");
                }
            }
        }
        return errors;
    }

    private List<AgentModels.AgentStep> buildSteps(Draft draft, JsonNode catalog) {
        Map<String, JsonNode> schemas = schemaIndex(catalog);
        List<AgentModels.AgentStep> steps = new ArrayList<>();
        for (DraftStep step : draft.steps()) {
            String risk = policy.riskOf(step.tool(), step.arguments());
            steps.add(new AgentModels.AgentStep(
                    step.id(),
                    step.tool(),
                    step.arguments(),
                    risk,
                    step.dependsOn(),
                    step.reason(),
                    policy.requiresConfirm(risk)
            ));
        }
        return steps;
    }

    private List<AgentModels.AgentStep> topologicalOrder(
            List<AgentModels.AgentStep> steps,
            List<String> errors
    ) {
        Map<String, AgentModels.AgentStep> byId = new LinkedHashMap<>();
        for (AgentModels.AgentStep step : steps) {
            byId.put(step.id(), step);
        }
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> next = new HashMap<>();
        for (AgentModels.AgentStep step : steps) {
            inDegree.putIfAbsent(step.id(), 0);
            for (String dep : step.dependsOn()) {
                if (!byId.containsKey(dep)) {
                    errors.add(step.id() + "：依赖的步骤不存在 " + dep);
                    continue;
                }
                next.computeIfAbsent(dep, key -> new ArrayList<>()).add(step.id());
                inDegree.merge(step.id(), 1, Integer::sum);
            }
        }
        List<AgentModels.AgentStep> ordered = new ArrayList<>();
        List<String> ready = new ArrayList<>();
        for (AgentModels.AgentStep step : steps) {
            if (inDegree.getOrDefault(step.id(), 0) == 0) {
                ready.add(step.id());
            }
        }
        Set<String> visited = new HashSet<>();
        while (!ready.isEmpty()) {
            String id = ready.remove(0);
            if (!visited.add(id)) {
                continue;
            }
            ordered.add(byId.get(id));
            for (String child : next.getOrDefault(id, List.of())) {
                int degree = inDegree.merge(child, -1, Integer::sum);
                if (degree == 0) {
                    ready.add(child);
                }
            }
        }
        if (ordered.size() != steps.size()) {
            errors.add("步骤依赖存在环，无法确定执行顺序");
            return steps;
        }
        return ordered;
    }

    private Map<String, JsonNode> schemaIndex(JsonNode catalog) {
        Map<String, JsonNode> result = new HashMap<>();
        if (catalog != null && catalog.isArray()) {
            for (JsonNode tool : catalog) {
                result.put(tool.path("name").asText(""), tool.path("inputSchema"));
            }
        }
        return result;
    }

    private Draft fallbackPlan(String message, PlannerContext context, List<String> errors) {
        String text = message == null ? "" : message.toLowerCase();
        List<DraftStep> steps = new ArrayList<>();
        String assistant;
        String summary;
        String dockSn = firstOnline(context, "airport");
        String droneSn = firstOnline(context, "drone");

        if (text.contains("媒体") || text.contains("照片") || text.contains("图片") || text.contains("视频")) {
            String fileType = text.contains("视频") ? "video"
                    : (text.contains("照片") || text.contains("图片")) ? "photo" : "all";
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("file_type", fileType);
            args.put("page_size", 20);
            steps.add(new DraftStep("s1", "fh_media_list", args, List.of(), "查询媒体库文件"));
            assistant = "我先列出媒体库中的" + ("all".equals(fileType) ? "照片和视频" : fileType) + "。";
            summary = "查询媒体库";
        } else if (text.contains("任务") || text.contains("航线")) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("action", "list");
            if (dockSn != null) {
                args.put("sn", dockSn);
            }
            steps.add(new DraftStep("s1", "fh_flight_task", args, List.of(), "查询任务列表"));
            assistant = "我先查询当前飞行任务列表。";
            summary = "查询任务列表";
        } else if (text.contains("机场") || text.contains("dock")) {
            if (dockSn == null) {
                steps.add(new DraftStep("s1", "fh_device_list", Map.of("type", "airport"), List.of(), "查询机场设备"));
                assistant = "我先列出机场设备。";
            } else {
                steps.add(new DraftStep("s1", "fh_dock_snapshot",
                        Map.of("dock_sn", dockSn), List.of(), "查询机场实时状态"));
                assistant = "我先查询机场 " + dockSn + " 的实时状态。";
            }
            summary = "查询机场状态";
        } else if (text.contains("飞机") || text.contains("无人机") || text.contains("状态")) {
            if (droneSn == null) {
                steps.add(new DraftStep("s1", "fh_device_list", Map.of("type", "drone"), List.of(), "查询飞机设备"));
                assistant = "我先列出飞机设备。";
            } else {
                steps.add(new DraftStep("s1", "fh_drone_snapshot",
                        Map.of("drone_sn", droneSn), List.of(), "查询飞机实时状态"));
                assistant = "我先查询飞机 " + droneSn + " 的实时状态。";
            }
            summary = "查询飞机状态";
        } else {
            steps.add(new DraftStep("s1", "fh_device_list", Map.of("type", "all"), List.of(), "查询设备列表"));
            assistant = "我先查询当前工作空间的设备。";
            summary = "查询设备列表";
        }
        if (errors != null && !errors.isEmpty()) {
            assistant += "（模型计划未通过校验，已切换为安全的基础查询计划。）";
        }
        return new Draft(assistant, summary, steps);
    }

    private String firstOnline(PlannerContext context, String type) {
        if (context == null || context.devices() == null) {
            return null;
        }
        for (DeviceRef device : context.devices()) {
            if (type.equals(device.type()) && device.online()) {
                return device.sn();
            }
        }
        return null;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }
}
