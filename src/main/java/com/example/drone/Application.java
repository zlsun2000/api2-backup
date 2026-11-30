package com.example.drone;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class Application {
    private static final int DEFAULT_PORT = 9090;
    private static final String DEVICE_PAGE_PREFIX = "/devices";
    private static final String DEVICE_PAGE_RESOURCE = "/static/device-list/";
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "svg", "image/svg+xml",
            "json", "application/json; charset=utf-8",
            "ico", "image/x-icon"
    );

    public static void main(String[] args) throws IOException {
        int port = DEFAULT_PORT;
        String envPort = System.getenv("APP_PORT");
        if (envPort != null && !envPort.isEmpty()) {
            port = Integer.parseInt(envPort);
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", Application::handleRoot);
        server.createContext(DEVICE_PAGE_PREFIX, Application::handleDevices);
        // 返回 UP：平台 curl 探活统一按日志 Contains("UP") 判定就绪。
        server.createContext("/health", exchange -> respond(exchange, "UP"));
        server.start();
    }

    private static void handleRoot(HttpExchange exchange) throws IOException {
        if (!"/".equals(exchange.getRequestURI().getPath())) {
            respondNotFound(exchange);
            return;
        }
        exchange.getResponseHeaders().set("Location", DEVICE_PAGE_PREFIX + "/");
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private static void handleDevices(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.equals(DEVICE_PAGE_PREFIX)) {
            exchange.getResponseHeaders().set("Location", DEVICE_PAGE_PREFIX + "/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        if (!path.startsWith(DEVICE_PAGE_PREFIX + "/")) {
            respondNotFound(exchange);
            return;
        }

        String relative = path.substring(DEVICE_PAGE_PREFIX.length());
        if (relative.isEmpty() || "/".equals(relative)) {
            relative = "/index.html";
        }
        if (relative.contains("..") || relative.contains("\\")) {
            respondNotFound(exchange);
            return;
        }
        serveResource(exchange, relative);
    }

    private static void serveResource(HttpExchange exchange, String relative) throws IOException {
        String method = exchange.getRequestMethod();
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        try (InputStream in = Application.class.getResourceAsStream(
                DEVICE_PAGE_RESOURCE + relative.substring(1))) {
            if (in == null) {
                respondNotFound(exchange);
                return;
            }

            byte[] bytes = in.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", contentTypeFor(relative));
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");

            boolean head = "HEAD".equals(method);
            exchange.sendResponseHeaders(200, head ? -1 : bytes.length);
            if (head) {
                exchange.close();
                return;
            }
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static String contentTypeFor(String path) {
        int dot = path.lastIndexOf('.');
        if (dot >= 0 && dot < path.length() - 1) {
            String type = CONTENT_TYPES.get(path.substring(dot + 1).toLowerCase());
            if (type != null) {
                return type;
            }
        }
        return "application/octet-stream";
    }

    private static void respondNotFound(HttpExchange exchange) throws IOException {
        respond(exchange, 404, "Not Found");
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        respond(exchange, 200, body);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
