package com.example.drone.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * FlightHub SDK 的本地 HTTP 协议桥。
 *
 * <p>当前底座把直播播放地址下发为 SRS WHEP（{@code url_type=srs}），而 SDK 3.3.5
 * 的本地构建移除了 SRS provider，只保留 libwebrtc(WHEP) 通道；直接 start 会返回
 * {@code ERROR_INVALID_PARAM}（原生日志 {@code channel is null}）。本桥把 SDK 的
 * HTTP 流量转发到真实底座，仅将 pf-live 启动响应中的 {@code url_type} 由
 * {@code srs} 标注为 SDK 能识别的 {@code agora}，从而命中 provider 5 的
 * {@code LibwebrtcLiveStreamChannel}，用同一个 WHEP 地址正常拉流。</p>
 *
 * <p>其余请求 / 响应（设备、任务、航线等）逐字节透传，桥只监听 127.0.0.1。</p>
 */
public class SdkLiveStreamBridge {

    private static final Logger log = LoggerFactory.getLogger(SdkLiveStreamBridge.class);

    private static final String LOOPBACK_ADDRESS = "http://127.0.0.1";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final List<String> SKIPPED_REQUEST_HEADERS = List.of(
            "host", "connection", "content-length", "expect", "upgrade", "transfer-encoding");
    private static final List<String> SKIPPED_RESPONSE_HEADERS = List.of(
            "content-length", "connection", "transfer-encoding", "keep-alive");

    private final FlightHubSdkProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient client;
    private final AtomicBoolean rewriteLogged = new AtomicBoolean(false);

    private HttpServer server;
    private ExecutorService executor;

    public SdkLiveStreamBridge(FlightHubSdkProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * 启动桥并返回 SDK 应使用的地址；启动失败时返回 null，调用方回退直连底座。
     */
    public synchronized String start() {
        if (server != null) {
            return LOOPBACK_ADDRESS;
        }
        int port = properties.getLiveStreamBridgePort();
        try {
            HttpServer candidate = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            ExecutorService pool = Executors.newFixedThreadPool(8, runnable -> {
                Thread thread = new Thread(runnable, "fh-sdk-bridge");
                thread.setDaemon(true);
                return thread;
            });
            candidate.createContext("/", this::handle);
            candidate.setExecutor(pool);
            candidate.start();
            server = candidate;
            executor = pool;
            log.info("直播协议桥已启动：127.0.0.1:{} -> {}", port, upstreamBase());
            return LOOPBACK_ADDRESS;
        } catch (IOException error) {
            log.warn("直播协议桥启动失败（127.0.0.1:{}）：{}", port, error.getMessage());
            return null;
        }
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public int port() {
        return properties.getLiveStreamBridgePort();
    }

    public boolean isRunning() {
        return server != null;
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] requestBody = exchange.getRequestBody().readAllBytes();
        String rawPath = exchange.getRequestURI().getRawPath();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        String upstream = upstreamBase() + (rawPath == null ? "/" : rawPath)
                + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery);

        int status;
        byte[] responseBody;
        Headers responseHeaders;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(upstream))
                    .timeout(REQUEST_TIMEOUT)
                    .method(exchange.getRequestMethod(), requestBody.length == 0
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(requestBody));
            copyRequestHeaders(exchange.getRequestHeaders(), builder);

            HttpResponse<byte[]> response = client.send(
                    builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            status = response.statusCode();
            responseBody = rewriteIfNeeded(rawPath, response.body());
            Headers collectedHeaders = new Headers();
            response.headers().map().forEach((name, values) -> {
                if (!SKIPPED_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    collectedHeaders.put(name, values);
                }
            });
            responseHeaders = collectedHeaders;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            status = 504;
            responseBody = bridgeError("上游请求被中断");
            responseHeaders = new Headers();
        } catch (Exception error) {
            status = 502;
            responseBody = bridgeError("上游请求失败：" + error.getMessage());
            responseHeaders = new Headers();
            log.warn("直播协议桥转发失败：{} {} -> {}", exchange.getRequestMethod(), rawPath,
                    error.getMessage());
        }

        if (responseHeaders.getFirst("Content-Type") == null) {
            responseHeaders.set("Content-Type", "application/json; charset=utf-8");
        }
        exchange.getResponseHeaders().putAll(responseHeaders);
        exchange.sendResponseHeaders(status, responseBody.length);
        exchange.getResponseBody().write(responseBody);
        exchange.close();
    }

    private void copyRequestHeaders(Headers source, HttpRequest.Builder builder) {
        source.forEach((name, values) -> {
            if (!SKIPPED_REQUEST_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                for (String value : values) {
                    try {
                        builder.header(name, value);
                    } catch (IllegalArgumentException ignored) {
                        // HttpClient 禁止设置的受限头直接跳过
                    }
                }
            }
        });
    }

    /**
     * 仅改写直播启动 / 续期响应：SRS WHEP 地址标注为 SDK 能识别的 WebRTC provider。
     */
    private byte[] rewriteIfNeeded(String rawPath, byte[] body) {
        if (body == null || body.length == 0 || rawPath == null) {
            return body;
        }
        String path = rawPath.toLowerCase(Locale.ROOT);
        if (!path.contains("/pf-live/api/v1/stream/start")
                && !path.contains("/live-channels/stream/update-token")) {
            return body;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode data = root.path("data");
            if (!data.isObject()) {
                return body;
            }
            String urlType = data.path("url_type").asText("");
            String url = data.path("url").asText("");
            if (!"srs".equalsIgnoreCase(urlType) || !url.contains("whep")) {
                return body;
            }
            ((ObjectNode) data).put("url_type", properties.getLiveStreamBridgeUrlType());
            if (rewriteLogged.compareAndSet(false, true)) {
                log.info("已将 pf-live 直播标注由 srs 改写为 {}，SDK 将使用内置 WHEP 通道拉流",
                        properties.getLiveStreamBridgeUrlType());
            }
            return objectMapper.writeValueAsBytes(root);
        } catch (Exception error) {
            log.debug("解析直播启动响应失败，保持原样：{}", error.getMessage());
            return body;
        }
    }

    private byte[] bridgeError(String message) throws IOException {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("proxyError", message);
        return objectMapper.writeValueAsBytes(node);
    }

    private String upstreamBase() {
        String address = properties.getAddress().trim();
        while (address.endsWith("/")) {
            address = address.substring(0, address.length() - 1);
        }
        String port = properties.getPort() == null ? "" : properties.getPort().trim();
        return port.isEmpty() || address.matches(".*:\\d+$") ? address : address + ":" + port;
    }
}
