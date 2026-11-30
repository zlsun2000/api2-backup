package com.example.drone.imagery;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 卫星影像瓦片代理。
 *
 * <p>Cesium 默认从浏览器直连 Esri / 高德瓦片服务，客户端网络受限或跨域时会一直显示深色地球。
 * 这里把瓦片改为经后端同源代理：浏览器只访问 {@code /api/imagery/...}，由服务器出口拉取瓦片，
 * 避免 CORS、混合内容与客户端网络差异；同时带内存缓存，减少重复拉取。</p>
 *
 * <p>支持两种源：{@code esri}（Esri World Imagery，WGS84/Web 墨卡托，与 SEI 坐标对齐）
 * 与 {@code gaode}（高德卫星，GCJ-02，作为回退）。</p>
 */
@RestController
@RequestMapping("/api/imagery")
public class ImageryProxyController {

    private static final Logger log = LoggerFactory.getLogger(ImageryProxyController.class);

    private static final String ESRI_TEMPLATE =
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/%d/%d/%d";
    private static final String GAODE_TEMPLATE =
            "https://webst0%d.is.autonavi.com/appmaptile?style=6&x=%d&y=%d&z=%d";

    private static final int MAX_LEVEL = 19;
    private static final int CACHE_LIMIT = 1024;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final Map<String, byte[]> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > CACHE_LIMIT;
        }
    };

    @GetMapping(value = "/{source}/{z}/{x}/{y}", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> tile(
            @PathVariable String source,
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y
    ) {
        byte[] body = loadTile(source, z, x, y);
        if (body == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofHours(24)).cachePublic())
                .body(body);
    }

    private byte[] loadTile(String source, int z, int x, int y) {
        if (z < 0 || z > MAX_LEVEL) {
            return null;
        }
        int limit = 1 << z;
        if (x < 0 || y < 0 || x >= limit || y >= limit) {
            return null;
        }
        String key = source + "/" + z + "/" + x + "/" + y;
        synchronized (cache) {
            byte[] cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }

        URI uri = switch (source) {
            case "esri" -> URI.create(String.format(ESRI_TEMPLATE, z, y, x));
            case "gaode" -> URI.create(String.format(
                    GAODE_TEMPLATE, Math.floorMod(x + y, 4) + 1, x, y, z));
            default -> null;
        };
        if (uri == null) {
            return null;
        }

        byte[] body = fetch(uri, Duration.ofSeconds(8));
        if (body == null) {
            log.debug("瓦片拉取失败: {}", uri);
            return null;
        }
        synchronized (cache) {
            cache.put(key, body);
        }
        return body;
    }

    private byte[] fetch(URI uri, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("User-Agent", "drone-platform/1.0")
                .GET()
                .build();
        try {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                return null;
            }
            byte[] body = response.body();
            return body != null && body.length > 64 ? body : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            return null;
        }
    }
}
