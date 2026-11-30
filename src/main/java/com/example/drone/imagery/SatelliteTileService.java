package com.example.drone.imagery;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.imageio.ImageIO;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 卫星瓦片拉取与缓存（进程内）。
 *
 * <p>既供 {@link ImageryProxyController} 给 Cesium 提供同源瓦片，也供演示回放
 * 逐帧渲染“模拟相机视角下的卫星图”。服务器统一出口拉取 Esri / Bing / 高德瓦片，
 * 避免客户端网络差异与 CORS；字节级 LRU 缓存 1024 片，另对解码后的瓦片做缓存。</p>
 */
@Component
public class SatelliteTileService {

    private static final Logger log = LoggerFactory.getLogger(SatelliteTileService.class);

    private static final String ESRI_TEMPLATE =
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/%d/%d/%d";
    private static final String BING_TEMPLATE =
            "https://ecn.t%d.tiles.virtualearth.net/tiles/a%s.jpeg?g=1";
    private static final String GAODE_TEMPLATE =
            "https://webst0%d.is.autonavi.com/appmaptile?style=6&x=%d&y=%d&z=%d";

    private static final int MAX_LEVEL = 19;
    private static final int BYTE_CACHE_LIMIT = 1024;
    private static final int IMAGE_CACHE_LIMIT = 160;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final Map<String, byte[]> byteCache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > BYTE_CACHE_LIMIT;
        }
    };

    private final Map<String, BufferedImage> imageCache = new LinkedHashMap<>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, BufferedImage> eldest) {
            return size() > IMAGE_CACHE_LIMIT;
        }
    };

    /** 取瓦片原始字节；失败返回 null。 */
    public byte[] tile(String source, int z, int x, int y) {
        if (!valid(source, z, x, y)) {
            return null;
        }
        String key = source + "/" + z + "/" + x + "/" + y;
        synchronized (byteCache) {
            byte[] cached = byteCache.get(key);
            if (cached != null) {
                return cached;
            }
        }

        URI uri = switch (source) {
            case "esri" -> URI.create(String.format(ESRI_TEMPLATE, z, y, x));
            case "bing" -> URI.create(String.format(
                    BING_TEMPLATE, Math.floorMod(x + y, 4), quadKey(z, x, y)));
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
        synchronized (byteCache) {
            byteCache.put(key, body);
        }
        return body;
    }

    /** 取解码后的瓦片图像；失败返回 null。 */
    public BufferedImage image(String source, int z, int x, int y) {
        String key = source + "/" + z + "/" + x + "/" + y;
        synchronized (imageCache) {
            BufferedImage cached = imageCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        byte[] bytes = tile(source, z, x, y);
        if (bytes == null) {
            return null;
        }
        try {
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(bytes));
            if (decoded == null) {
                return null;
            }
            BufferedImage rgb = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
            var graphics = rgb.createGraphics();
            try {
                graphics.drawImage(decoded, 0, 0, null);
            } finally {
                graphics.dispose();
            }
            synchronized (imageCache) {
                imageCache.put(key, rgb);
            }
            return rgb;
        } catch (IOException e) {
            return null;
        }
    }

    public static boolean valid(String source, int z, int x, int y) {
        if (!"esri".equals(source) && !"bing".equals(source) && !"gaode".equals(source)) {
            return false;
        }
        if (z < 0 || z > MAX_LEVEL) {
            return false;
        }
        int limit = 1 << z;
        return x >= 0 && y >= 0 && x < limit && y < limit;
    }

    /** Web 墨卡托 z/x/y → Bing quadkey（z 位，自高位到低位，位值 1=东、2=南）。 */
    private static String quadKey(int z, int x, int y) {
        StringBuilder key = new StringBuilder(z);
        for (int level = z; level > 0; level--) {
            int digit = 0;
            int mask = 1 << (level - 1);
            if ((x & mask) != 0) {
                digit |= 1;
            }
            if ((y & mask) != 0) {
                digit |= 2;
            }
            key.append(digit);
        }
        return key.toString();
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
