package com.example.drone.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * dji-cloud-api MCP 的 SSE 客户端（JSON-RPC 2.0）。
 *
 * <p>规划阶段只使用 {@code tools/list} 读取工具元数据；任何 {@code tools/call}
 * 都必须在计划经人工确认后由执行器触发。</p>
 */
@Component
public class AgentMcpClient {

    private static final Logger log = LoggerFactory.getLogger(AgentMcpClient.class);

    private final ObjectMapper objectMapper;
    private final ExecutorService readerExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "agent-mcp-sse-reader");
        thread.setDaemon(true);
        return thread;
    });

    @Value("${agent.mcp.base-url:http://10.43.106.219:8080/pf-devkit/ai-plugin/mcp}")
    private String baseUrl;

    @Value("${agent.mcp.token:}")
    private String tokenProperty;

    @Value("${agent.mcp.token-file:config/mcp_sse_token.txt}")
    private String tokenFile;

    private final Object sessionLock = new Object();
    private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicInteger requestIds = new AtomicInteger();

    private volatile HttpClient httpClient;
    private volatile URI messageEndpoint;
    private volatile CompletableFuture<String> endpointFuture = new CompletableFuture<>();
    private volatile JsonNode tools;
    private volatile boolean businessConnected;
    private volatile long toolsLoadedAt;
    private volatile String lastError;

    public AgentMcpClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record ToolOutcome(boolean success, String text, JsonNode data, String error) {
    }

    public JsonNode tools() {
        ensureSession();
        return tools;
    }

    public long toolsLoadedAt() {
        return toolsLoadedAt;
    }

    public String lastError() {
        return lastError;
    }

    public boolean ready() {
        try {
            ensureSession();
            return tools != null;
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** 业务工具调用：自动建立 SDK 会话（fh_connect），失败时重连重试一次。 */
    public ToolOutcome callTool(String name, Map<String, Object> arguments) {
        ensureBusinessSession();
        try {
            return execute(name, arguments);
        } catch (RuntimeException error) {
            log.warn("MCP 工具 {} 调用失败，重连后重试：{}", name, error.getMessage());
            resetSession();
            ensureBusinessSession();
            return execute(name, arguments);
        }
    }

    private ToolOutcome execute(String name, Map<String, Object> arguments) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", arguments == null ? Map.of() : arguments);
        JsonNode result = rpc("tools/call", params);
        String text = "";
        JsonNode content = result.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                if ("text".equals(item.path("type").asText())) {
                    text = item.path("text").asText("");
                    break;
                }
            }
        }
        JsonNode data = null;
        if (!text.isBlank()) {
            try {
                data = objectMapper.readTree(text);
            } catch (Exception ignored) {
                // 非 JSON 文本保留原文
            }
        }
        boolean isError = result.path("isError").asBoolean(false);
        String errorMessage = null;
        if (data != null) {
            if (data.path("success").isBoolean() && !data.path("success").asBoolean()) {
                isError = true;
                errorMessage = data.path("error_message").asText("工具返回失败");
            }
            if (isError && errorMessage == null) {
                errorMessage = data.path("error_message").asText("工具返回失败");
            }
        }
        if (errorMessage == null && isError) {
            errorMessage = "MCP 工具返回错误";
        }
        return new ToolOutcome(!isError, text, data, errorMessage);
    }

    private void ensureBusinessSession() {
        ensureSession();
        if (businessConnected) {
            return;
        }
        synchronized (sessionLock) {
            if (businessConnected) {
                return;
            }
            ToolOutcome outcome = execute("fh_connect", Map.of());
            if (!outcome.success()) {
                throw new IllegalStateException("MCP 会话初始化失败：" + outcome.error());
            }
            businessConnected = true;
            log.info("MCP 业务会话已连接：{}", baseUrl);
        }
    }

    private void ensureSession() {
        if (messageEndpoint != null && tools != null) {
            return;
        }
        synchronized (sessionLock) {
            if (messageEndpoint != null && tools != null) {
                return;
            }
            openSession();
        }
    }

    private void openSession() {
        closeSession();
        endpointFuture = new CompletableFuture<>();
        try {
            httpClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(6))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/sse"))
                    .header("Accept", "text/event-stream")
                    .header("Authorization", "Bearer " + token())
                    .GET()
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                String body = readBounded(response.body());
                throw new IllegalStateException(
                        "MCP SSE 握手失败 HTTP " + response.statusCode() + "：" + body);
            }
            InputStream stream = response.body();
            readerExecutor.submit(() -> readStream(stream));
            String endpoint = endpointFuture.get(10, TimeUnit.SECONDS);
            messageEndpoint = URI.create(baseUrl).resolve(endpoint);
            Map<String, Object> initParams = new LinkedHashMap<>();
            initParams.put("protocolVersion", "2024-11-05");
            initParams.put("capabilities", Map.of());
            initParams.put("clientInfo", Map.of("name", "drone-platform-agent", "version", "0.1.0"));
            JsonNode init = rpc("initialize", initParams);
            log.info("MCP initialize 成功：{}", init.path("serverInfo"));
            notifyInitialized();
            JsonNode list = rpc("tools/list", Map.of());
            tools = list.path("tools");
            toolsLoadedAt = System.currentTimeMillis();
            lastError = null;
            log.info("MCP 工具元数据已加载，共 {} 个", tools.size());
        } catch (Exception error) {
            lastError = error.getMessage();
            closeSession();
            throw new IllegalStateException("无法连接 dji-cloud-api MCP：" + error.getMessage(), error);
        }
    }

    private String token() {
        if (tokenProperty != null && !tokenProperty.isBlank()) {
            return tokenProperty.trim();
        }
        try {
            Path path = Path.of(tokenFile);
            if (Files.isRegularFile(path)) {
                return Files.readString(path, StandardCharsets.UTF_8).trim();
            }
        } catch (IOException error) {
            throw new IllegalStateException("读取 MCP Token 失败：" + error.getMessage(), error);
        }
        throw new IllegalStateException("未配置 MCP Token：请设置 agent.mcp.token 或 " + tokenFile);
    }

    private void readStream(InputStream stream) {
        String event = "message";
        StringBuilder data = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    dispatch(event, data.toString());
                    event = "message";
                    data.setLength(0);
                    continue;
                }
                if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).trim());
                }
            }
        } catch (IOException error) {
            if (messageEndpoint != null) {
                log.warn("MCP SSE 流断开：{}", error.getMessage());
            }
        } finally {
            onDisconnected();
        }
    }

    private void dispatch(String event, String data) {
        if ("endpoint".equals(event)) {
            endpointFuture.complete(data);
            return;
        }
        if (data == null || data.isBlank()) {
            return;
        }
        try {
            JsonNode message = objectMapper.readTree(data);
            if (message.has("id")) {
                int id = message.path("id").asInt(-1);
                CompletableFuture<JsonNode> future = pending.remove(id);
                if (future != null) {
                    if (message.has("error")) {
                        future.completeExceptionally(new IllegalStateException(
                                "MCP 错误：" + message.path("error").toString()));
                    } else {
                        future.complete(message.path("result"));
                    }
                }
            }
        } catch (Exception error) {
            log.debug("忽略无法解析的 MCP SSE 消息：{}", data);
        }
    }

    private void notifyInitialized() throws IOException, InterruptedException {
        Map<String, Object> body = Map.of(
                "jsonrpc", "2.0",
                "method", "notifications/initialized",
                "params", Map.of());
        post(body);
    }

    private JsonNode rpc(String method, Map<String, Object> params) {
        int id = requestIds.incrementAndGet();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("method", method);
        body.put("params", params == null ? Map.of() : params);
        try {
            post(body);
            return future.get(60, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            pending.remove(id);
            throw new IllegalStateException("MCP 调用被中断：" + method, error);
        } catch (ExecutionException | TimeoutException error) {
            pending.remove(id);
            throw new IllegalStateException("MCP 调用失败：" + method + " - " + error.getMessage(), error);
        } catch (IOException error) {
            pending.remove(id);
            throw new IllegalStateException("MCP 请求发送失败：" + method, error);
        }
    }

    private void post(Map<String, Object> body) throws IOException, InterruptedException {
        URI endpoint = messageEndpoint;
        if (endpoint == null) {
            throw new IOException("MCP 会话尚未建立");
        }
        String json = objectMapper.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token())
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = httpClient.send(request,
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("MCP POST HTTP " + response.statusCode() + "："
                    + truncate(response.body(), 300));
        }
    }

    private void onDisconnected() {
        if (messageEndpoint == null && tools == null) {
            return;
        }
        CompletableFuture<String> endpoint = endpointFuture;
        if (endpoint != null && !endpoint.isDone()) {
            endpoint.completeExceptionally(new IllegalStateException("MCP SSE 流已断开"));
        }
        log.warn("MCP SSE 会话结束，等待下一次调用重建");
        resetSession();
    }

    public void resetSession() {
        synchronized (sessionLock) {
            closeSession();
        }
    }

    private void closeSession() {
        messageEndpoint = null;
        tools = null;
        businessConnected = false;
        CompletableFuture<String> endpoint = endpointFuture;
        if (endpoint != null && !endpoint.isDone()) {
            endpoint.completeExceptionally(new IllegalStateException("MCP 会话已关闭"));
        }
        for (Iterator<Map.Entry<Integer, CompletableFuture<JsonNode>>> it = pending.entrySet().iterator();
                it.hasNext();) {
            Map.Entry<Integer, CompletableFuture<JsonNode>> entry = it.next();
            entry.getValue().completeExceptionally(new IllegalStateException("MCP 会话已关闭"));
            it.remove();
        }
    }

    private static String readBounded(InputStream stream) {
        try {
            byte[] bytes = stream.readNBytes(512);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException error) {
            return "";
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    @PreDestroy
    void shutdown() {
        closeSession();
        readerExecutor.shutdownNow();
    }
}
