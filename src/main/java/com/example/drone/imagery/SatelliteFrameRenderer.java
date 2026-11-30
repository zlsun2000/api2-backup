package com.example.drone.imagery;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PreDestroy;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import com.example.drone.sei.SeiDemoTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 演示回放：按模拟相机位姿逐帧渲染“真实卫星影像”。
 *
 * <p>不是 Cesium 截图，而是把 Bing 卫星瓦片按相机的地面投影关系重采样成相机画面：
 * 每个输出像素从相机出发沿视线与地平面求交，落到经纬度后再从 Web 墨卡托瓦片上双线性采样。
 * 因此每一帧都是真实卫星瓦片在“实际模拟视角”下的成像，帧号与 {@link SeiDemoTrack} 的
 * SEI 样本一一对应，可随 SEI 同步传输、逐帧播放。</p>
 */
@Component
public class SatelliteFrameRenderer {

    private static final Logger log = LoggerFactory.getLogger(SatelliteFrameRenderer.class);

    /** 与前端底图保持同一瓦片源，贴到地图上的画面才能与底图地物逐点对应。 */
    private static final String SOURCE = "bing";
    private static final int ZOOM = 18;
    private static final int TILE_COUNT = 1 << ZOOM;
    private static final int TILE_SIZE = 256;
    private static final double EARTH_RADIUS_M = 6_371_393.0;
    private static final double DEG_PER_RAD = 180.0 / Math.PI;
    private static final double MAX_GROUND_DISTANCE_M = 4_000.0;

    public static final int FRAME_WIDTH = 480;
    public static final int FRAME_HEIGHT = 270;

    private static final int BACKGROUND = 0xFF0F1A28;
    /** 演示录制按最高画质编码，不做有损压缩妥协。 */
    private static final float JPEG_QUALITY = 1.0f;
    /** 最高画质下单帧约 100–130 KB；缓存整轮 1200 帧（约 150 MB），循环播放时无需重渲染。 */
    private static final int FRAME_CACHE_LIMIT = 1200;
    /** 预取范围：覆盖整条椭圆航线及相机前视落点。 */
    private static final double PREFETCH_RADIUS_M = 900.0;
    private static final int PREFETCH_THREADS = 8;

    private final SatelliteTileService tiles;
    private final SeiDemoTrack track = new SeiDemoTrack();
    private final ExecutorService prefetchExecutor = Executors.newFixedThreadPool(
            PREFETCH_THREADS, runnable -> {
                Thread thread = new Thread(runnable, "sei-demo-prefetch");
                thread.setDaemon(true);
                return thread;
            });

    private final Map<Integer, byte[]> frameCache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> eldest) {
            return size() > FRAME_CACHE_LIMIT;
        }
    };

    private volatile double originLat = Double.NaN;
    private volatile double originLng = Double.NaN;
    private volatile double originLngScale = Double.NaN;
    private volatile long prefetchGeneration;

    public SatelliteFrameRenderer(SatelliteTileService tiles) {
        this.tiles = tiles;
    }

    /** 演示开始时设置机场基准点，并在后台预取航线覆盖的卫星瓦片。 */
    public void configure(double latitude, double longitude) {
        originLat = latitude;
        originLng = longitude;
        originLngScale = EARTH_RADIUS_M * Math.cos(Math.toRadians(latitude));
        prefetchGeneration += 1;
        synchronized (frameCache) {
            frameCache.clear();
        }
        long generation = prefetchGeneration;
        prefetchExecutor.submit(() -> prefetchTiles(generation));
        log.info("卫星逐帧渲染器已配置：origin={},{}，帧尺寸={}x{}",
                latitude, longitude, FRAME_WIDTH, FRAME_HEIGHT);
    }

    @PreDestroy
    void shutdown() {
        prefetchExecutor.shutdownNow();
    }

    /** 渲染指定帧号的卫星相机画面（JPEG）；未配置基准点或帧号越界时返回 null。 */
    public byte[] frame(int index) {
        if (!Double.isFinite(originLat) || index < 0 || index >= track.sampleCount()) {
            return null;
        }
        synchronized (frameCache) {
            byte[] cached = frameCache.get(index);
            if (cached != null) {
                return cached;
            }
        }
        SeiDemoTrack.Sample sample = track.sampleAt((long) index * SeiDemoTrack.SAMPLE_INTERVAL_MS);
        byte[] jpeg = render(sample);
        if (jpeg != null) {
            synchronized (frameCache) {
                frameCache.put(index, jpeg);
            }
        }
        return jpeg;
    }

    private byte[] render(SeiDemoTrack.Sample sample) {
        double yaw = Math.toRadians(sample.gimbalYawDeg());
        double pitch = Math.toRadians(sample.gimbalPitchDeg());
        double roll = Math.toRadians(sample.gimbalRollDeg());
        double cosPitch = Math.cos(pitch);
        double sinPitch = Math.sin(pitch);

        double fx = Math.sin(yaw) * cosPitch;
        double fy = Math.cos(yaw) * cosPitch;
        double fz = sinPitch;

        double rx0 = Math.cos(yaw);
        double ry0 = -Math.sin(yaw);
        double rz0 = 0.0;
        double ux0 = ry0 * fz - rz0 * fy;
        double uy0 = rz0 * fx - rx0 * fz;
        double uz0 = rx0 * fy - ry0 * fx;

        double cosRoll = Math.cos(roll);
        double sinRoll = Math.sin(roll);
        double rx = rx0 * cosRoll + ux0 * sinRoll;
        double ry = ry0 * cosRoll + uy0 * sinRoll;
        double rz = rz0 * cosRoll + uz0 * sinRoll;
        double ux = -rx0 * sinRoll + ux0 * cosRoll;
        double uy = -ry0 * sinRoll + uy0 * cosRoll;
        double uz = -rz0 * sinRoll + uz0 * cosRoll;

        double tanH = Math.tan(Math.toRadians(SeiDemoTrack.H_FOV_DEG / 2));
        double tanV = Math.tan(Math.toRadians(SeiDemoTrack.V_FOV_DEG / 2));
        double cameraHeight = Math.max(1.0, sample.up());
        double lat0 = originLat;
        double lng0 = originLng;
        double lngScale = originLngScale;

        int width = FRAME_WIDTH;
        int height = FRAME_HEIGHT;
        int[] pixels = new int[width * height];
        for (int py = 0; py < height; py++) {
            double ndcY = (height / 2.0 - (py + 0.5)) / (height / 2.0);
            for (int px = 0; px < width; px++) {
                double ndcX = (px + 0.5 - width / 2.0) / (width / 2.0);
                double dirE = fx + rx * ndcX * tanH + ux * ndcY * tanV;
                double dirN = fy + ry * ndcX * tanH + uy * ndcY * tanV;
                double dirU = fz + rz * ndcX * tanH + uz * ndcY * tanV;
                if (dirU >= -1e-6) {
                    pixels[py * width + px] = BACKGROUND;
                    continue;
                }
                double distance = cameraHeight / -dirU;
                if (!Double.isFinite(distance) || distance <= 0 || distance > MAX_GROUND_DISTANCE_M) {
                    pixels[py * width + px] = BACKGROUND;
                    continue;
                }
                double east = sample.east() + dirE * distance;
                double north = sample.north() + dirN * distance;
                double lat = lat0 + (north / EARTH_RADIUS_M) * DEG_PER_RAD;
                double lng = lng0 + (east / lngScale) * DEG_PER_RAD;
                double worldX = (lng + 180.0) / 360.0 * TILE_SIZE * TILE_COUNT;
                double sinLat = Math.sin(Math.toRadians(lat));
                double worldY = (0.5 - Math.log((1 + sinLat) / (1 - sinLat)) / (4 * Math.PI))
                        * TILE_SIZE * TILE_COUNT;
                int rgb = sampleSatellite(worldX, worldY);
                pixels[py * width + px] = rgb == -1 ? BACKGROUND : rgb;
            }
        }

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, width, height, pixels, 0, width);
        return encodeJpeg(image);
    }

    /** 双线性采样 Web 墨卡托世界像素坐标处的卫星颜色。 */
    private int sampleSatellite(double worldX, double worldY) {
        double gx = worldX - 0.5;
        double gy = worldY - 0.5;
        int x0 = (int) Math.floor(gx);
        int y0 = (int) Math.floor(gy);
        double tx = gx - x0;
        double ty = gy - y0;
        int c00 = pixelAt(x0, y0);
        if (c00 == -1) {
            return -1;
        }
        int c10 = pixelAt(x0 + 1, y0);
        int c01 = pixelAt(x0, y0 + 1);
        int c11 = pixelAt(x0 + 1, y0 + 1);
        if (c10 == -1) {
            c10 = c00;
        }
        if (c01 == -1) {
            c01 = c00;
        }
        if (c11 == -1) {
            c11 = c00;
        }
        double w00 = (1 - tx) * (1 - ty);
        double w10 = tx * (1 - ty);
        double w01 = (1 - tx) * ty;
        double w11 = tx * ty;
        int r = clampChannel((c00 >> 16 & 0xFF) * w00 + (c10 >> 16 & 0xFF) * w10
                + (c01 >> 16 & 0xFF) * w01 + (c11 >> 16 & 0xFF) * w11);
        int g = clampChannel((c00 >> 8 & 0xFF) * w00 + (c10 >> 8 & 0xFF) * w10
                + (c01 >> 8 & 0xFF) * w01 + (c11 >> 8 & 0xFF) * w11);
        int b = clampChannel((c00 & 0xFF) * w00 + (c10 & 0xFF) * w10
                + (c01 & 0xFF) * w01 + (c11 & 0xFF) * w11);
        return (r << 16) | (g << 8) | b;
    }

    private int pixelAt(int worldX, int worldY) {
        int tileX = Math.floorDiv(worldX, TILE_SIZE);
        int tileY = Math.floorDiv(worldY, TILE_SIZE);
        if (tileX < 0 || tileY < 0 || tileX >= TILE_COUNT || tileY >= TILE_COUNT) {
            return -1;
        }
        BufferedImage tile = tiles.image(SOURCE, ZOOM, tileX, tileY);
        if (tile == null) {
            return -1;
        }
        int px = Math.floorMod(worldX, TILE_SIZE);
        int py = Math.floorMod(worldY, TILE_SIZE);
        return tile.getRGB(px, py);
    }

    private static int clampChannel(double value) {
        int rounded = (int) Math.round(value);
        return rounded < 0 ? 0 : Math.min(255, rounded);
    }

    private byte[] encodeJpeg(BufferedImage image) {
        try {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            ByteArrayOutputStream out = new ByteArrayOutputStream(65_536);
            try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
                writer.setOutput(stream);
                writer.write(null, new IIOImage(image, null, null), param);
            } finally {
                writer.dispose();
            }
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            log.debug("卫星帧编码失败：{}", e.getMessage());
            return null;
        }
    }

    private void prefetchTiles(long generation) {
        try {
            double lat0 = originLat;
            double lng0 = originLng;
            if (!Double.isFinite(lat0)) {
                return;
            }
            double latSpan = PREFETCH_RADIUS_M / EARTH_RADIUS_M * DEG_PER_RAD;
            double lngSpan = PREFETCH_RADIUS_M
                    / (EARTH_RADIUS_M * Math.cos(Math.toRadians(lat0))) * DEG_PER_RAD;
            int minX = tileX(lng0 - lngSpan);
            int maxX = tileX(lng0 + lngSpan);
            int minY = tileY(lat0 + latSpan);
            int maxY = tileY(lat0 - latSpan);
            List<CompletableFuture<Void>> jobs = new ArrayList<>();
            for (int ty = minY; ty <= maxY; ty++) {
                for (int tx = minX; tx <= maxX; tx++) {
                    int tileXValue = tx;
                    int tileYValue = ty;
                    jobs.add(CompletableFuture.runAsync(() -> {
                        if (prefetchGeneration == generation) {
                            tiles.tile(SOURCE, ZOOM, tileXValue, tileYValue);
                        }
                    }, prefetchExecutor));
                }
            }
            CompletableFuture.allOf(jobs.toArray(new CompletableFuture[0])).join();
            log.info("演示航线卫星瓦片预取完成：{}×{} 片", maxX - minX + 1, maxY - minY + 1);
        } catch (RuntimeException e) {
            log.debug("卫星瓦片预取异常：{}", e.getMessage());
        }
    }

    private static int tileX(double longitude) {
        double world = (longitude + 180.0) / 360.0 * TILE_COUNT;
        return (int) Math.floor(world);
    }

    private static int tileY(double latitude) {
        double sinLat = Math.sin(Math.toRadians(latitude));
        double world = (0.5 - Math.log((1 + sinLat) / (1 - sinLat)) / (4 * Math.PI)) * TILE_COUNT;
        return (int) Math.floor(world);
    }
}
