package com.example.drone.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Agent 的工具白名单、风险分级与参数 Schema 校验。
 *
 * <p>白名单按“工具 + action”双重限制；计划生成阶段只读取 MCP 的 tools/list 元数据，
 * 不会调用任何业务工具。</p>
 */
@Component
public class AgentToolPolicy {

    private static final Set<String> ALLOWED_TOOLS = Set.of(
            "fh_device_list", "fh_session_info", "fh_drone_snapshot", "fh_dock_snapshot",
            "fh_osd_snapshot", "fh_live_device", "fh_media_list", "fh_media_download",
            "fh_media_record", "fh_media_delete", "fh_flight_task", "fh_wayline_control",
            "fh_wayline_execute", "fh_wayline_status", "fh_wayline_recommend", "fh_workspace",
            "fh_live_start", "fh_camera", "fh_dock_control", "fh_takeoff", "fh_return_home",
            "fh_emergency_stop", "fh_flyto", "fh_control_acquire", "fh_control_release",
            "fh_payload_acquire", "fh_payload_release", "fh_flight_area_list", "fh_hms", "fh_ops"
    );

    private static final Set<String> HIGH_RISK_TOOLS = Set.of(
            "fh_media_delete", "fh_takeoff", "fh_return_home", "fh_emergency_stop",
            "fh_flyto", "fh_stick_move", "fh_poi", "fh_device_debug", "fh_firmware",
            "fh_flight_area_manage"
    );

    private static final Set<String> READ_ONLY_TOOLS = Set.of(
            "fh_device_list", "fh_session_info", "fh_drone_snapshot", "fh_dock_snapshot",
            "fh_osd_snapshot", "fh_live_device", "fh_media_list", "fh_media_download",
            "fh_wayline_status", "fh_wayline_recommend", "fh_flight_area_list", "fh_hms"
    );

    private static final Map<String, Set<String>> ALLOWED_ACTIONS = Map.ofEntries(
            Map.entry("fh_flight_task", Set.of(
                    "list", "detail", "list_command", "track", "create", "execute", "update_status")),
            Map.entry("fh_wayline_control", Set.of("pause", "resume", "cancel")),
            Map.entry("fh_media_record", Set.of(
                    "start", "stop", "list", "listen_state", "events", "listen_stop")),
            Map.entry("fh_media_download", Set.of("get_url", "batch_url")),
            Map.entry("fh_workspace", Set.of("list", "detail")),
            Map.entry("fh_ops", Set.of("status"))
    );

    public boolean isAllowedTool(String tool) {
        return tool != null && ALLOWED_TOOLS.contains(tool);
    }

    public boolean isAllowedAction(String tool, Object action) {
        Set<String> actions = ALLOWED_ACTIONS.get(tool);
        if (actions == null) {
            return true;
        }
        return action != null && actions.contains(String.valueOf(action));
    }

    public String riskOf(String tool, Map<String, Object> arguments) {
        String action = arguments == null ? null : String.valueOf(arguments.get("action"));
        if (HIGH_RISK_TOOLS.contains(tool)) {
            return AgentModels.RISK_HIGH;
        }
        if ("fh_flight_task".equals(tool)) {
            if (Set.of("list", "detail", "list_command", "track").contains(action)) {
                return AgentModels.RISK_LOW;
            }
            return AgentModels.RISK_MEDIUM;
        }
        if ("fh_wayline_control".equals(tool)) {
            if ("pause".equals(action) || "resume".equals(action)) {
                return AgentModels.RISK_LOW;
            }
            return AgentModels.RISK_HIGH;
        }
        if ("fh_camera".equals(tool)) {
            return action != null && action.startsWith("get_")
                    ? AgentModels.RISK_LOW
                    : AgentModels.RISK_MEDIUM;
        }
        if ("fh_media_record".equals(tool)) {
            return Set.of("start", "stop").contains(action)
                    ? AgentModels.RISK_MEDIUM
                    : AgentModels.RISK_LOW;
        }
        if (READ_ONLY_TOOLS.contains(tool)) {
            return AgentModels.RISK_LOW;
        }
        return AgentModels.RISK_MEDIUM;
    }

    public boolean requiresConfirm(String risk) {
        return AgentModels.RISK_HIGH.equals(risk);
    }

    /** 对单个步骤做白名单、action 与参数 Schema 校验，返回人类可读的错误列表。 */
    public List<String> validateStep(
            String stepId,
            String tool,
            Map<String, Object> arguments,
            JsonNode toolSchema
    ) {
        List<String> errors = new ArrayList<>();
        if (!isAllowedTool(tool)) {
            errors.add(stepId + "：工具 " + tool + " 不在白名单内");
            return errors;
        }
        if (toolSchema == null || !toolSchema.isObject()) {
            errors.add(stepId + "：MCP 未返回工具 " + tool + " 的参数 Schema");
            return errors;
        }
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        Object action = args.get("action");
        if (!isAllowedAction(tool, action)) {
            errors.add(stepId + "：工具 " + tool + " 不允许 action=" + action);
        }
        validateObject("$", toolSchema, args, errors);
        return errors;
    }

    private void validateObject(String path, JsonNode schema, Map<String, Object> value, List<String> errors) {
        JsonNode required = schema.path("required");
        if (required.isArray()) {
            for (JsonNode item : required) {
                String key = item.asText();
                if (!value.containsKey(key) || value.get(key) == null) {
                    errors.add(path + "：缺少必填参数 " + key);
                }
            }
        }
        JsonNode properties = schema.path("properties");
        if (properties.isObject()) {
            for (Map.Entry<String, Object> entry : value.entrySet()) {
                JsonNode propertySchema = properties.get(entry.getKey());
                if (propertySchema == null) {
                    errors.add(path + "：存在未定义参数 " + entry.getKey());
                    continue;
                }
                validateValue(path + "." + entry.getKey(), propertySchema, entry.getValue(), errors);
            }
        }
    }

    private void validateValue(String path, JsonNode schema, Object value, List<String> errors) {
        if (value == null) {
            if (schema.path("nullable").asBoolean(false)) {
                return;
            }
            errors.add(path + "：不能为 null");
            return;
        }
        JsonNode enumNode = schema.path("enum");
        if (enumNode.isArray() && enumNode.size() > 0) {
            boolean matched = false;
            for (JsonNode candidate : enumNode) {
                if (candidate.toString().equals(String.valueOf(value))
                        || candidate.asText().equals(String.valueOf(value))) {
                    matched = true;
                    break;
                }
                if (candidate.isNumber() && value instanceof Number
                        && candidate.asDouble() == ((Number) value).doubleValue()) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                errors.add(path + "：取值 " + value + " 不在枚举范围内");
            }
        }
        String type = schema.path("type").asText("");
        switch (type) {
            case "object" -> {
                if (!(value instanceof Map<?, ?> map)) {
                    errors.add(path + "：应为 object");
                    return;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) map;
                validateObject(path, schema, cast, errors);
            }
            case "array" -> {
                if (!(value instanceof List<?> list)) {
                    errors.add(path + "：应为 array");
                    return;
                }
                if (schema.has("minItems") && list.size() < schema.path("minItems").asInt()) {
                    errors.add(path + "：至少需要 " + schema.path("minItems").asInt() + " 项");
                }
                if (schema.has("maxItems") && list.size() > schema.path("maxItems").asInt()) {
                    errors.add(path + "：最多允许 " + schema.path("maxItems").asInt() + " 项");
                }
                JsonNode itemSchema = schema.path("items");
                for (int i = 0; i < list.size(); i++) {
                    validateValue(path + "[" + i + "]", itemSchema, list.get(i), errors);
                }
            }
            case "integer" -> {
                if (!(value instanceof Integer || value instanceof Long
                        || value instanceof Short || value instanceof java.math.BigInteger)) {
                    if (value instanceof Number number && number.doubleValue() == Math.rint(number.doubleValue())) {
                        return;
                    }
                    errors.add(path + "：应为 integer");
                }
            }
            case "number" -> {
                if (!(value instanceof Number)) {
                    errors.add(path + "：应为 number");
                }
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)) {
                    errors.add(path + "：应为 boolean");
                }
            }
            case "string" -> {
                if (!(value instanceof String)) {
                    errors.add(path + "：应为 string");
                }
            }
            default -> {
                // 未知类型不做额外限制
            }
        }
    }

    /** 从 MCP tools/list 中提取白名单工具的简要信息，供前端展示与提示词使用。 */
    public List<AgentModels.ToolSummary> summarize(JsonNode tools) {
        Map<String, AgentModels.ToolSummary> result = new LinkedHashMap<>();
        if (tools == null || !tools.isArray()) {
            return List.of();
        }
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText("");
            if (!isAllowedTool(name)) {
                continue;
            }
            JsonNode schema = tool.path("inputSchema");
            List<String> actions = new ArrayList<>();
            JsonNode actionEnum = schema.path("properties").path("action").path("enum");
            if (actionEnum.isArray()) {
                for (JsonNode item : actionEnum) {
                    String action = item.asText();
                    if (isAllowedAction(name, action)) {
                        actions.add(action);
                    }
                }
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> schemaMap = schema.isObject()
                    ? new com.fasterxml.jackson.databind.ObjectMapper().convertValue(schema, Map.class)
                    : Map.of();
            result.put(name, new AgentModels.ToolSummary(
                    name,
                    tool.path("description").asText(""),
                    riskOf(name, actions.isEmpty() ? Map.of() : Map.of("action", actions.get(0))),
                    actions,
                    schemaMap
            ));
        }
        return new ArrayList<>(result.values());
    }

    public Set<String> allowedToolNames() {
        return new LinkedHashSet<>(ALLOWED_TOOLS);
    }
}
