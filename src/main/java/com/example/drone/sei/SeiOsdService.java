package com.example.drone.sei;

import com.dji.flighthubsdk.FlightHubSDK;
import com.dji.flighthubsdk.bean.AircraftAttitude;
import com.dji.flighthubsdk.bean.AircraftBatteryInfo;
import com.dji.flighthubsdk.bean.AircraftLocation;
import com.dji.flighthubsdk.bean.AircraftModeCode;
import com.dji.flighthubsdk.bean.AircraftPayloadCameraInfo;
import com.dji.flighthubsdk.bean.AircraftPayloadGimbalAttitude;
import com.dji.flighthubsdk.bean.AircraftPayloadsCamerasList;
import com.dji.flighthubsdk.bean.AircraftPayloadsGimbalAttitude;
import com.dji.flighthubsdk.bean.AircraftPayloadsOsdInfo;
import com.dji.flighthubsdk.bean.AircraftPayloadsOsdInfoList;
import com.dji.flighthubsdk.bean.AircraftSpeed;
import com.dji.flighthubsdk.bean.ArSeiInfo;
import com.dji.flighthubsdk.bean.Device;
import com.dji.flighthubsdk.bean.DeviceTopo;
import com.dji.flighthubsdk.bean.DockLocation;
import com.dji.flighthubsdk.bean.FlightHubError;
import com.dji.flighthubsdk.bean.FovSeiInfo;
import com.dji.flighthubsdk.bean.LiveInfo;
import com.dji.flighthubsdk.core.DeviceManageModule;
import com.dji.flighthubsdk.core.Dock;
import com.dji.flighthubsdk.core.DockOsdModule;
import com.dji.flighthubsdk.core.Drone;
import com.dji.flighthubsdk.core.DroneOsdModule;
import com.dji.flighthubsdk.core.LiveDeviceModule;
import com.dji.flighthubsdk.core.LiveModule;
import com.dji.flighthubsdk.core.Workspace;
import com.dji.flighthubsdk.value.DroneModeCode;
import com.example.drone.dashboard.DashboardService;
import com.example.drone.imagery.SatelliteFrameRenderer;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * SEI / OSD 实时遥测。
 *
 * <p>SEI 内嵌在直播码流中，必须先用 {@link LiveDeviceModule} 选择负载、
 * {@link Drone#getLiveStream(LiveInfo)} 获取直播模块并 start 成功，才能订阅
 * {@link ArSeiInfo} / {@link FovSeiInfo}。OSD 通过 {@link DroneOsdModule} 的
 * WebSocket 推送获取，固定约 0.5Hz（2 秒）。所有 listenId 都会保存并在停止时释放。</p>
 */
@Service
@DependsOn("dashboardService")
public class SeiOsdService {

    private static final Logger log = LoggerFactory.getLogger(SeiOsdService.class);

    private static final String DEFAULT_DOCK_SN = "PFVL9YICNIJGOR";
    private static final String DEFAULT_DRONE_SN = "PFHSQC5144CS57B1O4N7";
    /** 主云台相机负载序号，M4TD 为 99-0-0；按顺序匹配，避免默认选中 FPV。 */
    private static final List<String> PREFERRED_PAYLOAD_INDEXES =
            List.of("99-0-0", "80-0-0", "67-0-0", "66-0-0", "39-0-0");
    private static final long LIVE_RANGE_TIMEOUT_SECONDS = 12;
    private static final long LIVE_START_TIMEOUT_SECONDS = 20;
    private static final long OSD_BROADCAST_INTERVAL_MILLIS = 2_000;
    private static final double EARTH_RADIUS_M = 6_371_393;
    private static final double TWO_POW_32 = 4_294_967_296.0;

    private final DashboardService dashboardService;
    private final SeiSocketHub socketHub;
    private final ObjectMapper objectMapper;
    private final SatelliteFrameRenderer frameRenderer;
    private final ScheduledExecutorService scheduler;

    private final Map<String, Integer> droneOsdListenIds = new ConcurrentHashMap<>();
    private final Map<String, Integer> dockOsdListenIds = new ConcurrentHashMap<>();

    private volatile boolean active;
    private volatile boolean liveStarted;
    private volatile String message = "SEI / OSD 模块尚未启动";
    private volatile String error;
    private volatile String droneSn;
    private volatile String dockSn;
    private volatile String payloadIndex;
    private volatile List<String> availablePayloads = List.of();

    private volatile int rangeListenId = -1;
    private volatile int arListenId = -1;
    private volatile int fovListenId = -1;
    private volatile int liveStreamListenId = -1;
    private volatile LiveModule liveModule;

    private volatile long startedAt;
    private volatile long lastSeiAt;
    private volatile long lastFovAt;
    private volatile long lastOsdAt;
    private volatile long lastSeiSentAt;
    private volatile long lastOsdSentAt;
    private volatile long lastFrameAt;
    private volatile String seiNalPreview;

    private final AtomicLong seiCount = new AtomicLong();
    private final AtomicLong fovCount = new AtomicLong();
    private final AtomicLong osdBroadcastCount = new AtomicLong();
    private final AtomicLong liveFrameCount = new AtomicLong();
    private final AtomicLong seiNalCount = new AtomicLong();
    private final AtomicBoolean firstFrameLogged = new AtomicBoolean(false);
    private final AtomicBoolean seiDirty = new AtomicBoolean(false);
    private final AtomicBoolean osdDirty = new AtomicBoolean(false);
    private final AtomicBoolean statusDirty = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    private volatile ArSeiInfo latestAr;
    private volatile FovSeiInfo latestFov;
    private volatile AircraftLocation latestAircraftLocation;
    private volatile AircraftAttitude latestAttitude;
    private volatile AircraftModeCode latestMode;
    private volatile AircraftBatteryInfo latestBattery;
    private volatile AircraftSpeed latestSpeed;
    private volatile AircraftPayloadGimbalAttitude latestGimbal;
    private volatile DockLocation latestDockLocation;
    private volatile Double latestCameraZoom;
    private volatile Double latestPayloadZoom;

    /** 演示回放：内置录制航线，按 10 Hz 模拟 SEI、2 秒模拟 OSD。 */
    private volatile boolean demoActive;
    private volatile SeiDemoTrack demoTrack;
    private volatile Geo demoOrigin;
    private volatile long demoStartedAt;
    private volatile long demoLoop;
    private volatile long lastDemoSeiAt;
    private volatile long lastDemoOsdAt;
    private volatile long demoStatusAt;

    public SeiOsdService(
            DashboardService dashboardService,
            SeiSocketHub socketHub,
            ObjectMapper objectMapper,
            SatelliteFrameRenderer frameRenderer
    ) {
        this.dashboardService = dashboardService;
        this.socketHub = socketHub;
        this.objectMapper = objectMapper;
        this.frameRenderer = frameRenderer;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "sei-osd-broadcaster");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PostConstruct
    void start() {
        scheduler.scheduleAtFixedRate(this::tick, 0, 100, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        shuttingDown.set(true);
        scheduler.shutdownNow();
        stopInternal();
    }

    public synchronized SeiModels.StartResponse start(SeiModels.StartRequest request) {
        if (request != null && Boolean.TRUE.equals(request.demo())) {
            return startDemo(request);
        }
        String requestedDrone = trimToNull(request == null ? null : request.droneSn());
        String requestedDock = trimToNull(request == null ? null : request.dockSn());
        String requestedPayload = trimToNull(request == null ? null : request.payloadIndex());

        if (active && liveStarted && error == null
                && (requestedDrone == null || requestedDrone.equals(droneSn))
                && (requestedPayload == null || requestedPayload.equals(payloadIndex))) {
            message = "SEI / OSD 会话已运行";
            return new SeiModels.StartResponse(
                    java.time.Instant.now().toString(), true, message, status());
        }

        stopInternal();

        String resolvedDrone = requestedDrone == null ? DEFAULT_DRONE_SN : requestedDrone;
        String resolvedDock = requestedDock == null ? resolveDockSn(resolvedDrone) : requestedDock;
        if (resolvedDock == null) {
            resolvedDock = DEFAULT_DOCK_SN;
        }

        Workspace workspace = dashboardService.workspace();
        if (workspace == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "FlightHub SDK 尚未就绪：" + dashboardService.sdkMessage());
        }
        Drone drone = FlightHubSDK.getDroneInstance(resolvedDrone);
        if (drone == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "飞机 " + resolvedDrone + " 不在线或未找到，无法启动直播与 SEI 订阅");
        }

        droneSn = resolvedDrone;
        dockSn = resolvedDock;
        payloadIndex = requestedPayload;
        active = true;
        liveStarted = false;
        error = null;
        startedAt = System.currentTimeMillis();
        liveFrameCount.set(0);
        seiNalCount.set(0);
        seiNalPreview = null;
        lastFrameAt = 0;
        firstFrameLogged.set(false);
        message = "正在订阅 OSD 遥测…";

        subscribeOsd(drone);
        subscribeDockOsd();
        statusDirty.set(true);

        try {
            startLive(drone);
            message = "直播已启动，ArSeiInfo / FovSeiInfo 订阅成功";
        } catch (Exception failure) {
            error = shortMessage(failure);
            message = "OSD 已订阅，但直播 / SEI 启动失败：" + error;
            log.warn(message, failure);
            stopLiveOnly();
        }

        statusDirty.set(true);
        broadcastStatus();
        boolean success = liveStarted;
        return new SeiModels.StartResponse(
                java.time.Instant.now().toString(),
                success,
                message,
                status()
        );
    }

    /**
     * 演示回放：模拟器码流不含 SEI 时，用内置录制航线模拟 ArSeiInfo / FovSeiInfo，
     * 经同一 WebSocket 通道按 SEI 节奏推送，前端 Cesium 场景在卫星底图上回放。
     */
    private SeiModels.StartResponse startDemo(SeiModels.StartRequest request) {
        stopInternal();

        String requestedDrone = trimToNull(request.droneSn());
        String requestedDock = trimToNull(request.dockSn());
        String resolvedDrone = requestedDrone == null ? DEFAULT_DRONE_SN : requestedDrone;
        String resolvedDock = requestedDock == null ? DEFAULT_DOCK_SN : requestedDock;

        Geo origin = resolveDemoOrigin(resolvedDock, resolvedDrone);
        SeiDemoTrack track = new SeiDemoTrack();
        frameRenderer.configure(origin.lat(), origin.lng());

        droneSn = resolvedDrone;
        dockSn = resolvedDock;
        payloadIndex = "99-0-0";
        availablePayloads = List.of("99-0-0 · RECORDED · demo");
        demoTrack = track;
        demoOrigin = origin;
        active = true;
        liveStarted = true;
        demoActive = true;
        error = null;
        startedAt = System.currentTimeMillis();
        demoStartedAt = startedAt;
        demoLoop = 0;
        lastDemoSeiAt = 0;
        lastDemoOsdAt = 0;
        demoStatusAt = 0;
        lastSeiAt = startedAt;
        lastFovAt = startedAt;
        lastOsdAt = startedAt;
        lastSeiSentAt = 0;
        lastOsdSentAt = 0;
        lastFrameAt = startedAt;
        seiCount.set(0);
        fovCount.set(0);
        osdBroadcastCount.set(0);
        liveFrameCount.set(0);
        seiNalCount.set(0);
        seiNalPreview = null;
        message = "演示回放：内置录制航线 " + track.sampleCount() + " 帧 / "
                + (track.durationMs() / 1000) + " 秒，模拟 SEI 10 Hz、OSD 0.5 Hz，"
                + "每帧按相机位姿从真实卫星瓦片重采样成像";
        statusDirty.set(true);
        broadcastStatus();
        log.info("SEI 演示回放已启动：origin={},{}（{}），帧数={}",
                origin.lat(), origin.lng(), origin.source(), track.sampleCount());
        return new SeiModels.StartResponse(
                java.time.Instant.now().toString(), true, message, status());
    }

    private Geo resolveDemoOrigin(String dock, String drone) {
        DashboardService.LatestPosition dockPosition = dashboardService.latestPosition(dock);
        if (dockPosition != null
                && validCoordinate(dockPosition.latitude(), dockPosition.longitude())) {
            return new Geo(dockPosition.latitude(), dockPosition.longitude(),
                    dockPosition.height(), dockPosition.source());
        }
        DashboardService.LatestPosition dronePosition = dashboardService.latestPosition(drone);
        if (dronePosition != null
                && validCoordinate(dronePosition.latitude(), dronePosition.longitude())) {
            return new Geo(dronePosition.latitude(), dronePosition.longitude(),
                    dronePosition.height(), dronePosition.source());
        }
        // 底座尚未上报定位时，退到深圳演示坐标，保证离线也能演示。
        return new Geo(114.0579, 22.5431, 0, "demo-fallback");
    }

    public synchronized SeiModels.StatusResponse stop() {
        stopInternal();
        message = "已停止直播与 SEI / OSD 订阅";
        broadcastStatus();
        return new SeiModels.StatusResponse(java.time.Instant.now().toString(), status());
    }

    public SeiModels.StatusResponse statusResponse() {
        return new SeiModels.StatusResponse(java.time.Instant.now().toString(), status());
    }

    public SeiModels.SessionStatus status() {
        boolean demo = demoActive;
        SeiDemoTrack track = demoTrack;
        // 三元表达式显式装箱：demo 常量是 double，混用会触发二元数值提升，
        // 把 hFovDeg 的可空返回值拆箱，非演示态无 FOV 数据时 NPE。
        Double hFov = demo ? Double.valueOf(SeiDemoTrack.H_FOV_DEG) : hFovDeg(latestFov);
        Double vFov = demo ? Double.valueOf(SeiDemoTrack.V_FOV_DEG) : vFovDeg(latestFov);
        Double focalMm = latestFov == null || latestFov.getCurActualFocalLength() <= 0
                ? null
                : latestFov.getCurActualFocalLength() / 1000.0;
        double demoProgress = 0.0;
        if (demo && track != null && track.durationMs() > 0) {
            long elapsed = Math.max(0, System.currentTimeMillis() - demoStartedAt);
            demoProgress = (double) Math.floorMod(elapsed, track.durationMs()) / track.durationMs();
        }
        return new SeiModels.SessionStatus(
                active,
                liveStarted,
                message,
                error,
                droneSn,
                dockSn,
                payloadIndex,
                availablePayloads,
                rangeListenId,
                arListenId,
                fovListenId,
                liveStreamListenId,
                seiCount.get(),
                fovCount.get(),
                osdBroadcastCount.get(),
                lastSeiAt,
                lastOsdAt,
                startedAt,
                hFov,
                vFov,
                focalMm,
                demo || seiNonZero(),
                liveFrameCount.get(),
                seiNalCount.get(),
                seiNalPreview,
                lastFrameAt,
                demo,
                demoProgress,
                demo ? demoLoop : 0
        );
    }

    private void startLive(Drone drone) throws Exception {
        LiveDeviceModule liveDevice = drone.getLiveDeviceModule();
        if (liveDevice == null) {
            throw new IllegalStateException("当前飞机没有 LiveDeviceModule");
        }

        CountDownLatch rangeLatch = new CountDownLatch(1);
        AtomicReference<List<LiveInfo>> rangesRef = new AtomicReference<>(List.of());
        int listenId = liveDevice.listenLiveAvailableRange(ranges -> {
            if (ranges != null && !ranges.isEmpty()) {
                rangesRef.set(List.copyOf(ranges));
                rangeLatch.countDown();
            }
        });
        if (listenId < 0) {
            throw new IllegalStateException("订阅直播可用范围失败，listenId=" + listenId);
        }
        rangeListenId = listenId;

        if (!rangeLatch.await(LIVE_RANGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("等待直播可用范围超时");
        }
        if (shuttingDown.get()) {
            throw new IllegalStateException("服务正在关闭");
        }

        List<LiveInfo> ranges = rangesRef.get();
        List<LiveInfo> matched = new ArrayList<>();
        for (LiveInfo info : ranges) {
            if (info != null && (droneSn == null || info.getDeviceSn() == null
                    || droneSn.equals(info.getDeviceSn()))) {
                matched.add(info);
            }
        }
        if (matched.isEmpty()) {
            matched.addAll(ranges);
        }
        if (matched.isEmpty()) {
            throw new IllegalStateException("没有可用的直播负载");
        }
        availablePayloads = ranges.stream()
                .filter(info -> info != null)
                .map(info -> info.getPayloadIndex() + " · " + info.getDeviceSn()
                        + " · " + info.getVideoId())
                .toList();

        LiveInfo selected = selectPayload(matched, payloadIndex);
        payloadIndex = selected.getPayloadIndex();

        LiveModule live = drone.getLiveStream(selected);
        if (live == null) {
            throw new IllegalStateException("getLiveStream 返回 null，负载 "
                    + selected.getPayloadIndex() + " 不可用");
        }

        CountDownLatch startLatch = new CountDownLatch(1);
        AtomicReference<FlightHubError> startError = new AtomicReference<>();
        live.start(err -> {
            startError.set(err);
            startLatch.countDown();
        });
        if (!startLatch.await(LIVE_START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            try {
                live.stop();
            } catch (Exception ignored) {
                // 启动超时后尽力停止
            }
            throw new IllegalStateException("直播启动超时");
        }
        FlightHubError err = startError.get();
        if (err != null && !err.isSuccess()) {
            try {
                live.stop();
            } catch (Exception ignored) {
                // 启动失败后尽力停止
            }
            throw new IllegalStateException("直播启动失败：" + describe(err));
        }

        liveModule = live;
        liveStarted = true;

        int arId = live.subscribeArSeiInfo(ar -> {
            if (ar == null) {
                return;
            }
            latestAr = ar;
            lastSeiAt = System.currentTimeMillis();
            seiCount.incrementAndGet();
            seiDirty.set(true);
        });
        if (arId >= 0) {
            arListenId = arId;
        } else {
            log.warn("订阅 ArSeiInfo 失败，listenId={}", arId);
        }

        int fovId = live.subscribeFovSeiInfo(fov -> {
            if (fov == null) {
                return;
            }
            latestFov = fov;
            lastFovAt = System.currentTimeMillis();
            fovCount.incrementAndGet();
            seiDirty.set(true);
        });
        if (fovId >= 0) {
            fovListenId = fovId;
        } else {
            log.warn("订阅 FovSeiInfo 失败，listenId={}", fovId);
        }

        // 原始码流帧计数 + SEI NAL 探测，用于确认底座码流是否携带 SEI。
        int streamId = live.subscribeLiveStream((bytes, info) -> {
            if (bytes == null || bytes.length == 0) {
                return;
            }
            liveFrameCount.incrementAndGet();
            lastFrameAt = System.currentTimeMillis();
            scanSeiNal(bytes);
        });
        if (streamId >= 0) {
            liveStreamListenId = streamId;
        } else {
            log.warn("订阅原始码流失败，listenId={}", streamId);
        }

        if (rangeListenId >= 0) {
            try {
                liveDevice.cancelListenLiveAvailableRange(rangeListenId);
            } catch (Exception ignored) {
                // 已选到负载，取消范围监听失败不影响 SEI
            }
            rangeListenId = -1;
        }

        log.info("SEI 直播已启动：drone={}，payload={}，arListenId={}，fovListenId={}",
                droneSn, payloadIndex, arListenId, fovListenId);
    }

    /**
     * 统计 H.264 帧中的 SEI NAL（类型 6），同时兼容 Annex-B 起始码与 AVCC 长度前缀。
     */
    private void scanSeiNal(byte[] data) {
        boolean logFrame = firstFrameLogged.compareAndSet(false, true);
        int[] nalTypes = logFrame ? new int[32] : null;
        int length = data.length;
        boolean annexB = false;
        int pos = 0;
        while (pos + 3 < length) {
            int start;
            if (data[pos] == 0 && data[pos + 1] == 0 && data[pos + 2] == 1) {
                start = pos + 3;
            } else if (data[pos] == 0 && data[pos + 1] == 0
                    && data[pos + 2] == 0 && data[pos + 3] == 1) {
                start = pos + 4;
            } else {
                pos++;
                continue;
            }
            annexB = true;
            if (start >= length) {
                break;
            }
            int next = findStartCode(data, start);
            int end = next < 0 ? length : next;
            recordNal(data, start, end, nalTypes);
            pos = Math.max(end, start + 1);
        }
        if (annexB) {
            logNalTypes(logFrame, data, nalTypes, true);
            return;
        }
        // AVCC：每帧开头为 4 字节大端长度。
        int offset = 0;
        while (offset + 4 < length) {
            int size = ((data[offset] & 0xFF) << 24)
                    | ((data[offset + 1] & 0xFF) << 16)
                    | ((data[offset + 2] & 0xFF) << 8)
                    | (data[offset + 3] & 0xFF);
            if (size <= 0 || size > length - offset - 4) {
                logNalTypes(logFrame, data, nalTypes, false);
                return;
            }
            recordNal(data, offset + 4, offset + 4 + size, nalTypes);
            offset += 4 + size;
        }
        logNalTypes(logFrame, data, nalTypes, false);
    }

    private void logNalTypes(boolean logFrame, byte[] data, int[] nalTypes, boolean annexB) {
        if (!logFrame) {
            return;
        }
        StringBuilder types = new StringBuilder();
        if (nalTypes != null) {
            for (int i = 0; i < nalTypes.length; i++) {
                if (nalTypes[i] > 0) {
                    types.append(i).append('×').append(nalTypes[i]).append(' ');
                }
            }
        }
        log.info("首帧：len={}，起始码={}，前 48 字节={}，NAL 类型=[{}]",
                data.length, annexB ? "Annex-B" : "AVCC/未知",
                hex(data, 0, Math.min(48, data.length)), types.toString().trim());
    }

    private static String hex(byte[] data, int start, int end) {
        StringBuilder builder = new StringBuilder((end - start) * 3);
        for (int i = start; i < end; i++) {
            builder.append(String.format("%02x", data[i] & 0xFF));
        }
        return builder.toString();
    }

    private int findStartCode(byte[] data, int from) {
        for (int i = from; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    private void recordNal(byte[] data, int start, int end, int[] nalTypes) {
        if (start >= end) {
            return;
        }
        int type = data[start] & 0x1F;
        if (nalTypes != null && type < nalTypes.length) {
            nalTypes[type]++;
        }
        if (type != 6) {
            return;
        }
        seiNalCount.incrementAndGet();
        if (seiNalPreview == null) {
            int limit = Math.min(end, start + 96);
            seiNalPreview = hex(data, start, limit);
            log.info("检测到 SEI NAL：length={}，preview={}", end - start, seiNalPreview);
        }
    }

    private LiveInfo selectPayload(List<LiveInfo> candidates, String wanted) {
        if (wanted != null) {
            for (LiveInfo info : candidates) {
                if (wanted.equals(info.getPayloadIndex())) {
                    return info;
                }
            }
        }
        // SEI / FOV 由主云台相机下发，优先选择主相机而非 FPV。
        for (String preferred : PREFERRED_PAYLOAD_INDEXES) {
            for (LiveInfo info : candidates) {
                if (preferred.equals(info.getPayloadIndex())) {
                    return info;
                }
            }
        }
        for (LiveInfo info : candidates) {
            if (!"176-0-0".equals(info.getPayloadIndex())) {
                return info;
            }
        }
        return candidates.get(0);
    }

    private void subscribeOsd(Drone drone) {
        DroneOsdModule osd = drone.getDroneOsdModule();
        if (osd == null) {
            log.warn("飞机 {} 没有 DroneOsdModule，OSD 不可用", droneSn);
            return;
        }
        storeDroneListener("location", osd.listenAircraftLocation(location -> {
            if (location != null) {
                latestAircraftLocation = location;
                markOsd();
            }
        }));
        storeDroneListener("attitude", osd.listenAircraftAttitude(attitude -> {
            if (attitude != null) {
                latestAttitude = attitude;
                markOsd();
            }
        }));
        storeDroneListener("gimbal", osd.listenAircraftPayloadsGimbalAttitude(gimbal -> {
            if (gimbal != null) {
                latestGimbal = selectGimbal(gimbal);
                markOsd();
            }
        }));
        // 相机倍率用于在 SEI 缺失时推导 FOV（视锥降级数据源，界面会标注来源）。
        storeDroneListener("cameras", osd.listenAircraftPayloadsCamerasList(cameras -> {
            Double zoom = selectCameraZoom(cameras);
            if (zoom != null) {
                latestCameraZoom = zoom;
                markOsd();
            }
        }));
        storeDroneListener("payloads", osd.listenAircraftPayloadsOsdInfo(payloads -> {
            Double zoom = selectPayloadZoom(payloads);
            if (zoom != null) {
                latestPayloadZoom = zoom;
                markOsd();
            }
        }));
        storeDroneListener("mode", osd.listenAircraftModeCode(mode -> {
            if (mode != null) {
                latestMode = mode;
                markOsd();
            }
        }));
        storeDroneListener("battery", osd.listenAircraftBatteryInfo(battery -> {
            if (battery != null) {
                latestBattery = battery;
                markOsd();
            }
        }));
        storeDroneListener("speed", osd.listenAircraftSpeed(speed -> {
            if (speed != null) {
                latestSpeed = speed;
                markOsd();
            }
        }));
        log.info("飞机 {} 已订阅 OSD，listenIds={}", droneSn, droneOsdListenIds);
    }

    private void subscribeDockOsd() {
        if (dockSn == null) {
            return;
        }
        Dock dock = FlightHubSDK.getDockInstance(dockSn);
        if (dock == null) {
            log.warn("机场 {} 不在线或未找到，SEI 将回退飞机位置", dockSn);
            return;
        }
        DockOsdModule osd = dock.getDockOsdModule();
        if (osd == null) {
            return;
        }
        int listenId = osd.listenDockLocation(location -> {
            if (location != null && validCoordinate(location.getLatitude(), location.getLongitude())) {
                latestDockLocation = location;
                markOsd();
            }
        });
        if (listenId >= 0) {
            dockOsdListenIds.put("location", listenId);
        } else {
            log.warn("订阅机场 {} 定位失败，listenId={}", dockSn, listenId);
        }
        log.info("机场 {} 已订阅定位，listenIds={}", dockSn, dockOsdListenIds);
    }

    private void storeDroneListener(String key, int listenId) {
        if (listenId >= 0) {
            droneOsdListenIds.put(key, listenId);
        } else {
            log.warn("飞机 {} 订阅 {} 失败，listenId={}", droneSn, key, listenId);
        }
    }

    private AircraftPayloadGimbalAttitude selectGimbal(AircraftPayloadsGimbalAttitude gimbal) {
        List<AircraftPayloadGimbalAttitude> items = gimbal.getPayloadsGimbalAttitude();
        if (items == null || items.isEmpty()) {
            return null;
        }
        if (payloadIndex != null) {
            for (AircraftPayloadGimbalAttitude item : items) {
                if (item != null && payloadIndex.equals(item.getPayloadIndex())) {
                    return item;
                }
            }
        }
        return items.get(0);
    }

    private Double selectCameraZoom(AircraftPayloadsCamerasList cameras) {
        if (cameras == null || cameras.getCamerasList() == null) {
            return null;
        }
        Double fallback = null;
        for (AircraftPayloadCameraInfo camera : cameras.getCamerasList()) {
            if (camera == null || camera.getZoomFactor() <= 0) {
                continue;
            }
            if (payloadIndex != null && payloadIndex.equals(camera.getPayloadIndex())) {
                return camera.getZoomFactor();
            }
            if (fallback == null) {
                fallback = camera.getZoomFactor();
            }
        }
        return fallback;
    }

    private Double selectPayloadZoom(AircraftPayloadsOsdInfoList payloads) {
        if (payloads == null || payloads.getPayloadsInfoList() == null) {
            return null;
        }
        Double fallback = null;
        for (AircraftPayloadsOsdInfo payload : payloads.getPayloadsInfoList()) {
            if (payload == null || payload.getZoomFactor() <= 0) {
                continue;
            }
            if (payloadIndex != null && payloadIndex.equals(payload.getPayloadIndex())) {
                return payload.getZoomFactor();
            }
            if (fallback == null) {
                fallback = payload.getZoomFactor();
            }
        }
        return fallback;
    }

    private void markOsd() {
        lastOsdAt = System.currentTimeMillis();
        osdDirty.set(true);
    }

    private void tick() {
        if (shuttingDown.get() || !active) {
            return;
        }
        if (demoActive) {
            tickDemo();
            return;
        }
        try {
            if (statusDirty.getAndSet(false)) {
                broadcastStatus();
            }
            if (seiDirty.getAndSet(false) && (latestAr != null || latestFov != null)) {
                broadcastSei(false);
            } else {
                // 码流中暂时没有 SEI（如飞机停靠机场）时，按 OSD 频率推送由 OSD 推算的位姿/FOV，
                // 保证前端场景仍可随云台与飞行姿态更新；frontend 通过 fallback=true 标注来源。
                long now = System.currentTimeMillis();
                if (latestAr == null && latestFov == null
                        && now - lastSeiSentAt >= OSD_BROADCAST_INTERVAL_MILLIS
                        && (latestGimbal != null || latestAttitude != null
                        || latestAircraftLocation != null)) {
                    broadcastSei(true);
                }
            }
            long now = System.currentTimeMillis();
            if (now - lastOsdSentAt >= OSD_BROADCAST_INTERVAL_MILLIS
                    && (latestAircraftLocation != null || latestAttitude != null
                    || latestDockLocation != null || latestGimbal != null)) {
                broadcastOsd(now);
            }
        } catch (Exception failure) {
            log.debug("SEI / OSD 广播异常：{}", shortMessage(failure));
        }
    }

    /** 演示回放调度：按 10 Hz 推 SEI、按 2 秒推 OSD，并每秒刷新一次会话状态。 */
    private void tickDemo() {
        SeiDemoTrack track = demoTrack;
        Geo origin = demoOrigin;
        if (track == null || origin == null) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            long elapsed = Math.max(0, now - demoStartedAt);
            long loop = elapsed / track.durationMs();
            if (loop != demoLoop) {
                demoLoop = loop;
                statusDirty.set(true);
            }
            SeiDemoTrack.Sample sample = track.sampleAt(elapsed);
            if (lastDemoSeiAt == 0
                    || now - lastDemoSeiAt >= SeiDemoTrack.SAMPLE_INTERVAL_MS - 10) {
                broadcastDemoSei(sample, origin, now);
                lastDemoSeiAt = now;
            }
            if (lastDemoOsdAt == 0 || now - lastDemoOsdAt >= OSD_BROADCAST_INTERVAL_MILLIS) {
                broadcastDemoOsd(sample, origin, now, elapsed);
                lastDemoOsdAt = now;
            }
            if (now - demoStatusAt >= 1_000) {
                demoStatusAt = now;
                statusDirty.set(true);
            }
            if (statusDirty.getAndSet(false)) {
                broadcastStatus();
            }
        } catch (Exception failure) {
            log.debug("SEI 演示回放推送异常：{}", shortMessage(failure));
        }
    }

    private void broadcastDemoSei(SeiDemoTrack.Sample sample, Geo origin, long now) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "sei");
        message.put("fallback", false);
        message.put("demo", true);
        message.put("sentAt", now);
        message.put("intervalMs", lastSeiSentAt <= 0 ? 0 : now - lastSeiSentAt);
        message.put("data", buildDemoSeiData(sample, origin, now));
        lastSeiSentAt = now;
        lastSeiAt = now;
        lastFovAt = now;
        seiCount.incrementAndGet();
        fovCount.incrementAndGet();
        broadcast(message);
    }

    private void broadcastDemoOsd(SeiDemoTrack.Sample sample, Geo origin, long now, long elapsed) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "osd");
        message.put("demo", true);
        message.put("sentAt", now);
        message.put("intervalMs", lastOsdSentAt <= 0 ? 0 : now - lastOsdSentAt);
        message.put("data", buildDemoOsdData(sample, origin, now, elapsed));
        message.put("session", status());
        lastOsdSentAt = now;
        lastOsdAt = now;
        osdBroadcastCount.incrementAndGet();
        broadcast(message);
    }

    private Map<String, Object> buildDemoSeiData(SeiDemoTrack.Sample sample, Geo origin, long now) {
        Geo position = offsetToGeo(origin, sample.east(), sample.north(), sample.up());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("demo", true);
        data.put("cameraYaw", sample.gimbalYawDeg());
        data.put("cameraPitch", sample.gimbalPitchDeg());
        data.put("cameraRoll", sample.gimbalRollDeg());
        data.put("poseYaw", sample.gimbalYawDeg());
        data.put("posePitch", sample.gimbalPitchDeg());
        data.put("poseRoll", sample.gimbalRollDeg());
        data.put("poseSource", "demo");
        data.put("hFovDeg", SeiDemoTrack.H_FOV_DEG);
        data.put("vFovDeg", SeiDemoTrack.V_FOV_DEG);
        data.put("fovSource", "demo");
        data.put("zoomFactor", 1.0);
        data.put("originLat", origin.lat());
        data.put("originLng", origin.lng());
        data.put("originHeight", origin.height());
        data.put("originSource", origin.source());
        data.put("cameraLat", position.lat());
        data.put("cameraLng", position.lng());
        data.put("cameraHeight", position.height());
        data.put("positionSource", "demo-track");
        data.put("aircraftLat", position.lat());
        data.put("aircraftLng", position.lng());
        data.put("aircraftHeight", sample.up());
        data.put("aircraftElevation", origin.height());
        data.put("aircraftHeading", sample.headingDeg());
        data.put("aircraftPitch", 0.0);
        data.put("aircraftRoll", 0.0);
        data.put("gimbalPayloadIndex", "99-0-0");
        data.put("gimbalYaw", sample.gimbalYawDeg());
        data.put("gimbalPitch", sample.gimbalPitchDeg());
        data.put("gimbalRoll", sample.gimbalRollDeg());
        data.put("demoFrameIndex", sample.frameIndex());
        data.put("demoFrameUrl", "/api/sei/demo/frame/" + sample.frameIndex());
        data.put("demoFrameWidth", SatelliteFrameRenderer.FRAME_WIDTH);
        data.put("demoFrameHeight", SatelliteFrameRenderer.FRAME_HEIGHT);
        data.put("seiUpdatedAt", now);
        data.put("fovUpdatedAt", now);
        data.put("osdUpdatedAt", lastOsdAt);
        return data;
    }

    private Map<String, Object> buildDemoOsdData(
            SeiDemoTrack.Sample sample, Geo origin, long now, long elapsed) {
        Geo position = offsetToGeo(origin, sample.east(), sample.north(), sample.up());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("demo", true);

        Map<String, Object> location = new LinkedHashMap<>();
        location.put("latitude", position.lat());
        location.put("longitude", position.lng());
        location.put("height", sample.up());
        location.put("elevation", origin.height());
        data.put("location", location);

        Map<String, Object> attitude = new LinkedHashMap<>();
        attitude.put("heading", sample.headingDeg());
        attitude.put("pitch", 0.0);
        attitude.put("roll", 0.0);
        data.put("attitude", attitude);

        Map<String, Object> gimbal = new LinkedHashMap<>();
        gimbal.put("payloadIndex", "99-0-0");
        gimbal.put("yaw", sample.gimbalYawDeg());
        gimbal.put("pitch", sample.gimbalPitchDeg());
        gimbal.put("roll", sample.gimbalRollDeg());
        data.put("gimbal", gimbal);

        Map<String, Object> mode = new LinkedHashMap<>();
        mode.put("name", "DEMO_REPLAY");
        mode.put("value", 0);
        data.put("mode", mode);

        long minutes = elapsed / 60_000;
        Map<String, Object> battery = new LinkedHashMap<>();
        battery.put("capacityPercent", Math.max(20, 95 - (int) Math.min(70, minutes)));
        battery.put("remainFlightTime", Math.max(5, 35 - minutes));
        battery.put("returnHomePower", 25);
        battery.put("landingPower", 15);
        data.put("battery", battery);

        Map<String, Object> speed = new LinkedHashMap<>();
        speed.put("horizontal", sample.horizontalSpeed());
        speed.put("vertical", sample.verticalSpeed());
        data.put("speed", speed);

        Map<String, Object> dock = new LinkedHashMap<>();
        dock.put("latitude", origin.lat());
        dock.put("longitude", origin.lng());
        dock.put("height", origin.height());
        dock.put("heading", 0.0);
        data.put("dock", dock);

        data.put("zoomFactor", 1.0);
        data.put("updatedAt", now);
        return data;
    }

    private Geo offsetToGeo(Geo origin, double east, double north, double up) {
        double latitudeRad = Math.toRadians(origin.lat());
        double latitude = origin.lat() + (north / EARTH_RADIUS_M) * (180.0 / Math.PI);
        double longitude = origin.lng()
                + (east / (EARTH_RADIUS_M * Math.cos(latitudeRad))) * (180.0 / Math.PI);
        return new Geo(latitude, longitude, origin.height() + up, "demo-track");
    }

    private void broadcastSei(boolean fallback) {
        long now = System.currentTimeMillis();
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "sei");
        message.put("fallback", fallback);
        message.put("sentAt", now);
        message.put("intervalMs", lastSeiSentAt <= 0 ? 0 : now - lastSeiSentAt);
        message.put("data", buildSeiData());
        lastSeiSentAt = now;
        broadcast(message);
    }

    private void broadcastOsd(long now) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "osd");
        message.put("sentAt", now);
        message.put("intervalMs", lastOsdSentAt <= 0 ? 0 : now - lastOsdSentAt);
        message.put("data", buildOsdData());
        message.put("session", status());
        lastOsdSentAt = now;
        osdBroadcastCount.incrementAndGet();
        osdDirty.set(false);
        broadcast(message);
    }

    private void broadcastStatus() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "status");
        message.put("sentAt", System.currentTimeMillis());
        message.put("session", status());
        broadcast(message);
    }

    private void broadcast(Map<String, Object> payload) {
        if (socketHub.clientCount() == 0) {
            return;
        }
        try {
            socketHub.broadcast(objectMapper.writeValueAsString(payload));
        } catch (Exception failure) {
            log.debug("序列化 SEI / OSD 消息失败：{}", shortMessage(failure));
        }
    }

    private Map<String, Object> buildSeiData() {
        ArSeiInfo ar = latestAr;
        FovSeiInfo fov = latestFov;
        Map<String, Object> data = new LinkedHashMap<>();

        if (ar != null) {
            data.put("cameraYaw", ar.getCameraYaw());
            data.put("cameraPitch", ar.getCameraPitch());
            data.put("cameraRoll", ar.getCameraRoll());
            data.put("cameraPosX", ar.getCameraPosX());
            data.put("cameraPosY", ar.getCameraPosY());
            data.put("cameraPosZ", ar.getCameraPosZ());
            data.put("latitude", ar.getLatitude());
            data.put("longitude", ar.getLongitude());
            data.put("gndOriginZ", ar.getGndOriginZ());
            data.put("altitude", ar.getAltitude());
            data.put("decodedSeiLatitude", ar.getLatitude() * 180.0 / TWO_POW_32);
            data.put("decodedSeiLongitude", ar.getLongitude() * 360.0 / TWO_POW_32);
        }
        if (fov != null) {
            data.put("fovHorizontal", fov.getFovHorizontal());
            data.put("fovVertical", fov.getFovVertical());
            data.put("curActualFocalLength", fov.getCurActualFocalLength());
        }

        // 相机姿态：优先 SEI；码流不含 SEI 时用飞机航向 + 云台姿态推导，并标注来源。
        Double poseYaw = null;
        Double posePitch = null;
        Double poseRoll = null;
        String poseSource = null;
        if (ar != null) {
            poseYaw = ar.getCameraYaw();
            posePitch = ar.getCameraPitch();
            poseRoll = ar.getCameraRoll();
            poseSource = "sei";
        } else if (latestGimbal != null) {
            double yaw = latestGimbal.getGimbalYaw();
            if (latestAttitude != null) {
                yaw += latestAttitude.getAttitudeHead();
            }
            poseYaw = ((yaw % 360.0) + 360.0) % 360.0;
            posePitch = latestGimbal.getGimbalPitch();
            poseRoll = latestGimbal.getGimbalRoll();
            poseSource = "osd";
        } else if (latestAttitude != null) {
            // 云台 OSD 尚未推送时，至少用飞机姿态驱动场景，避免视锥完全静止。
            poseYaw = ((latestAttitude.getAttitudeHead() % 360.0) + 360.0) % 360.0;
            posePitch = latestAttitude.getAttitudePitch();
            poseRoll = latestAttitude.getAttitudeRoll();
            poseSource = "osd";
        }
        if (poseYaw != null) {
            data.put("poseYaw", poseYaw);
            data.put("posePitch", posePitch);
            data.put("poseRoll", poseRoll);
            data.put("poseSource", poseSource);
        }

        Double hFov = hFovDeg(fov);
        Double vFov = vFovDeg(fov);
        Double zoom = latestCameraZoom != null ? latestCameraZoom : latestPayloadZoom;
        if (zoom != null) {
            data.put("zoomFactor", zoom);
        }
        if (hFov != null) {
            data.put("hFovDeg", hFov);
            data.put("vFovDeg", vFov);
            data.put("fovSource", "sei");
        } else {
            // M4TD 主相机广角端约 84°×50°；缺失 SEI 时按倍率缩放，仅供视锥示意。
            double effectiveZoom = zoom == null || zoom <= 0 ? 1.0 : zoom;
            data.put("hFovDeg", scaledFov(84.0, effectiveZoom));
            data.put("vFovDeg", scaledFov(50.0, effectiveZoom));
            data.put("fovSource", zoom == null ? "default" : "osd-zoom");
        }
        if (fov != null && fov.getCurActualFocalLength() > 0) {
            data.put("focalLengthMm", fov.getCurActualFocalLength() / 1000.0);
        }

        Geo origin = resolveOrigin();
        if (origin != null) {
            data.put("originLat", origin.lat());
            data.put("originLng", origin.lng());
            data.put("originHeight", origin.height());
            data.put("originSource", origin.source());
        }

        Geo camera = resolveCamera(ar, origin);
        if (camera != null) {
            data.put("cameraLat", camera.lat());
            data.put("cameraLng", camera.lng());
            data.put("cameraHeight", camera.height());
            data.put("positionSource", camera.source());
        }

        AircraftLocation aircraft = latestAircraftLocation;
        if (aircraft != null && validCoordinate(aircraft.getLatitude(), aircraft.getLongitude())) {
            data.put("aircraftLat", aircraft.getLatitude());
            data.put("aircraftLng", aircraft.getLongitude());
            data.put("aircraftHeight", aircraft.getHeight());
            data.put("aircraftElevation", aircraft.getElevation());
        }
        AircraftAttitude attitude = latestAttitude;
        if (attitude != null) {
            data.put("aircraftHeading", attitude.getAttitudeHead());
            data.put("aircraftPitch", attitude.getAttitudePitch());
            data.put("aircraftRoll", attitude.getAttitudeRoll());
        }
        AircraftPayloadGimbalAttitude gimbal = latestGimbal;
        if (gimbal != null) {
            data.put("gimbalPayloadIndex", gimbal.getPayloadIndex());
            data.put("gimbalYaw", gimbal.getGimbalYaw());
            data.put("gimbalPitch", gimbal.getGimbalPitch());
            data.put("gimbalRoll", gimbal.getGimbalRoll());
        }
        data.put("seiUpdatedAt", lastSeiAt);
        data.put("fovUpdatedAt", lastFovAt);
        data.put("osdUpdatedAt", lastOsdAt);
        return data;
    }

    private Geo resolveOrigin() {
        DockLocation dock = latestDockLocation;
        if (dock != null && validCoordinate(dock.getLatitude(), dock.getLongitude())) {
            return new Geo(dock.getLatitude(), dock.getLongitude(), dock.getHeight(), "dock-osd");
        }
        ArSeiInfo ar = latestAr;
        if (ar != null && ar.getLatitude() != 0 && ar.getLongitude() != 0) {
            double lat = ar.getLatitude() * 180.0 / TWO_POW_32;
            double lng = ar.getLongitude() * 360.0 / TWO_POW_32;
            if (validCoordinate(lat, lng)) {
                return new Geo(lat, lng, 0, "sei-gnd-origin");
            }
        }
        AircraftLocation aircraft = latestAircraftLocation;
        if (aircraft != null && validCoordinate(aircraft.getLatitude(), aircraft.getLongitude())) {
            return new Geo(
                    aircraft.getLatitude(),
                    aircraft.getLongitude(),
                    aircraft.getElevation() != 0 ? aircraft.getElevation() : aircraft.getHeight(),
                    "aircraft-fallback");
        }
        return null;
    }

    private Geo resolveCamera(ArSeiInfo ar, Geo origin) {
        if (ar != null && origin != null && !"aircraft-fallback".equals(origin.source())) {
            boolean hasOffset = ar.getCameraPosX() != 0
                    || ar.getCameraPosY() != 0
                    || ar.getAltitude() != 0;
            if (hasOffset) {
                double north = ar.getCameraPosX() / 1000.0;
                double east = ar.getCameraPosY() / 1000.0;
                double up = ar.getAltitude() / 1000.0;
                double latRad = origin.lat() * Math.PI / 180.0;
                double lat = origin.lat() + (north / EARTH_RADIUS_M) * (180.0 / Math.PI);
                double lng = origin.lng()
                        + (east / (EARTH_RADIUS_M * Math.cos(latRad))) * (180.0 / Math.PI);
                return new Geo(lat, lng, origin.height() + up, "sei-offset");
            }
        }
        AircraftLocation aircraft = latestAircraftLocation;
        if (aircraft != null && validCoordinate(aircraft.getLatitude(), aircraft.getLongitude())) {
            double height = aircraft.getElevation() != 0
                    ? aircraft.getElevation() : aircraft.getHeight();
            return new Geo(
                    aircraft.getLatitude(), aircraft.getLongitude(), height, "aircraft-fallback");
        }
        if (origin != null) {
            return origin;
        }
        return null;
    }

    private Map<String, Object> buildOsdData() {
        Map<String, Object> data = new LinkedHashMap<>();
        AircraftLocation location = latestAircraftLocation;
        if (location != null) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("latitude", location.getLatitude());
            item.put("longitude", location.getLongitude());
            item.put("height", location.getHeight());
            item.put("elevation", location.getElevation());
            data.put("location", item);
        }
        AircraftAttitude attitude = latestAttitude;
        if (attitude != null) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("heading", attitude.getAttitudeHead());
            item.put("pitch", attitude.getAttitudePitch());
            item.put("roll", attitude.getAttitudeRoll());
            data.put("attitude", item);
        }
        AircraftPayloadGimbalAttitude gimbal = latestGimbal;
        if (gimbal != null) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("payloadIndex", gimbal.getPayloadIndex());
            item.put("yaw", gimbal.getGimbalYaw());
            item.put("pitch", gimbal.getGimbalPitch());
            item.put("roll", gimbal.getGimbalRoll());
            data.put("gimbal", item);
        }
        Double zoom = latestCameraZoom != null ? latestCameraZoom : latestPayloadZoom;
        if (zoom != null) {
            data.put("zoomFactor", zoom);
        }
        AircraftModeCode mode = latestMode;
        if (mode != null && mode.getModeCode() != null) {
            DroneModeCode code = mode.getModeCode();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", code.name());
            item.put("value", code.getValue());
            data.put("mode", item);
        }
        AircraftBatteryInfo battery = latestBattery;
        if (battery != null) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("capacityPercent", battery.getCapacityPercent());
            item.put("remainFlightTime", battery.getRemainFlightTime());
            item.put("returnHomePower", battery.getReturnHomePower());
            item.put("landingPower", battery.getLandingPower());
            data.put("battery", item);
        }
        AircraftSpeed speed = latestSpeed;
        if (speed != null) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("horizontal", speed.getHorizontalSpeed());
            item.put("vertical", speed.getVerticalSpeed());
            data.put("speed", item);
        }
        DockLocation dock = latestDockLocation;
        if (dock != null && validCoordinate(dock.getLatitude(), dock.getLongitude())) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("latitude", dock.getLatitude());
            item.put("longitude", dock.getLongitude());
            item.put("height", dock.getHeight());
            item.put("heading", dock.getHeading());
            data.put("dock", item);
        }
        data.put("updatedAt", lastOsdAt);
        return data;
    }

    private boolean seiNonZero() {
        ArSeiInfo ar = latestAr;
        if (ar != null && (ar.getCameraYaw() != 0 || ar.getCameraPitch() != 0
                || ar.getCameraRoll() != 0 || ar.getCameraPosX() != 0
                || ar.getCameraPosY() != 0 || ar.getCameraPosZ() != 0
                || ar.getLatitude() != 0 || ar.getLongitude() != 0
                || ar.getGndOriginZ() != 0 || ar.getAltitude() != 0)) {
            return true;
        }
        FovSeiInfo fov = latestFov;
        return fov != null && (fov.getFovHorizontal() != 0
                || fov.getFovVertical() != 0
                || fov.getCurActualFocalLength() != 0);
    }

    /** 以广角端 FOV 为基准，按相机倍率近似缩放视场角。 */
    private static double scaledFov(double baseDegrees, double zoom) {
        return Math.toDegrees(2 * Math.atan(Math.tan(Math.toRadians(baseDegrees / 2.0)) / zoom));
    }

    private Double hFovDeg(FovSeiInfo fov) {
        if (fov == null || fov.getFovHorizontal() <= 0 || fov.getCurActualFocalLength() <= 0) {
            return null;
        }
        return Math.toDegrees(2 * Math.atan(
                fov.getFovHorizontal() / (2.0 * fov.getCurActualFocalLength())));
    }

    private Double vFovDeg(FovSeiInfo fov) {
        if (fov == null || fov.getFovVertical() <= 0 || fov.getCurActualFocalLength() <= 0) {
            return null;
        }
        return Math.toDegrees(2 * Math.atan(
                fov.getFovVertical() / (2.0 * fov.getCurActualFocalLength())));
    }

    private synchronized void stopInternal() {
        stopLiveOnly();

        Drone drone = droneSn == null ? null : FlightHubSDK.getDroneInstance(droneSn);
        DroneOsdModule osd = drone == null ? null : drone.getDroneOsdModule();
        if (osd != null) {
            cancel(osd::cancelListenAircraftLocation, "location");
            cancel(osd::cancelListenAircraftAttitude, "attitude");
            cancel(osd::cancelListenAircraftPayloadsGimbalAttitude, "gimbal");
            cancel(osd::cancelListenAircraftPayloadsCamerasList, "cameras");
            cancel(osd::cancelListenAircraftPayloadsOsdInfo, "payloads");
            cancel(osd::cancelListenAircraftModeCode, "mode");
            cancel(osd::cancelListenAircraftBatteryInfo, "battery");
            cancel(osd::cancelListenAircraftSpeed, "speed");
        }
        droneOsdListenIds.clear();

        Dock dock = dockSn == null ? null : FlightHubSDK.getDockInstance(dockSn);
        DockOsdModule dockOsd = dock == null ? null : dock.getDockOsdModule();
        if (dockOsd != null) {
            Integer id = dockOsdListenIds.get("location");
            if (id != null && id >= 0) {
                try {
                    dockOsd.cancelListenDockLocation(id);
                } catch (Exception ignored) {
                    // 停止阶段忽略
                }
            }
        }
        dockOsdListenIds.clear();

        active = false;
        liveStarted = false;
        error = null;
        startedAt = 0;
        lastSeiSentAt = 0;
        lastOsdSentAt = 0;
        latestAr = null;
        latestFov = null;
        latestAircraftLocation = null;
        latestAttitude = null;
        latestMode = null;
        latestBattery = null;
        latestSpeed = null;
        latestGimbal = null;
        latestDockLocation = null;
        latestCameraZoom = null;
        latestPayloadZoom = null;
        demoActive = false;
        demoTrack = null;
        demoOrigin = null;
        demoStartedAt = 0;
        demoLoop = 0;
        lastDemoSeiAt = 0;
        lastDemoOsdAt = 0;
        demoStatusAt = 0;
        seiDirty.set(false);
        osdDirty.set(false);
        statusDirty.set(false);
    }

    private void stopLiveOnly() {
        LiveModule live = liveModule;
        if (live != null) {
            if (arListenId >= 0) {
                try {
                    live.unSubscribeArSeiInfo(arListenId);
                } catch (Exception ignored) {
                    // 忽略退订异常
                }
                arListenId = -1;
            }
            if (fovListenId >= 0) {
                try {
                    live.unSubscribeFovSeiInfo(fovListenId);
                } catch (Exception ignored) {
                    // 忽略退订异常
                }
                fovListenId = -1;
            }
            if (liveStreamListenId >= 0) {
                try {
                    live.unSubscribeLiveStream(liveStreamListenId);
                } catch (Exception ignored) {
                    // 忽略退订异常
                }
                liveStreamListenId = -1;
            }
            try {
                live.stop();
            } catch (Exception ignored) {
                // 忽略停止异常
            }
            liveModule = null;
        }
        if (rangeListenId >= 0 && droneSn != null) {
            Drone drone = FlightHubSDK.getDroneInstance(droneSn);
            LiveDeviceModule liveDevice = drone == null ? null : drone.getLiveDeviceModule();
            if (liveDevice != null) {
                try {
                    liveDevice.cancelListenLiveAvailableRange(rangeListenId);
                } catch (Exception ignored) {
                    // 忽略退订异常
                }
            }
            rangeListenId = -1;
        }
        liveStarted = false;
    }

    private void cancel(java.util.function.IntConsumer cancel, String key) {
        Integer id = droneOsdListenIds.get(key);
        if (id != null && id >= 0) {
            try {
                cancel.accept(id);
            } catch (Exception ignored) {
                // 停止阶段忽略
            }
        }
    }

    private String resolveDockSn(String drone) {
        Workspace workspace = dashboardService.workspace();
        if (workspace == null) {
            return DEFAULT_DOCK_SN;
        }
        DeviceManageModule module = workspace.getDeviceManageModule();
        if (module == null) {
            return DEFAULT_DOCK_SN;
        }
        try {
            CompletableFuture<List<DeviceTopo>> future = new CompletableFuture<>();
            module.getDeviceList((devices, error) -> {
                if (error != null && !error.isSuccess()) {
                    future.completeExceptionally(new IllegalStateException(describe(error)));
                } else {
                    future.complete(devices == null ? List.of() : devices);
                }
            });
            for (DeviceTopo topo : future.get(8, TimeUnit.SECONDS)) {
                Device parent = topo.getDevice();
                if (parent == null || topo.getSubDevices() == null) {
                    continue;
                }
                for (Device sub : topo.getSubDevices()) {
                    if (sub != null && drone.equals(trimToNull(sub.getDeviceSn()))) {
                        return trimToNull(parent.getDeviceSn());
                    }
                }
            }
        } catch (Exception failure) {
            log.debug("解析飞机所属机场失败：{}", shortMessage(failure));
        }
        return DEFAULT_DOCK_SN;
    }

    private static boolean validCoordinate(double latitude, double longitude) {
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude)) {
            return false;
        }
        if (latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180) {
            return false;
        }
        return Math.abs(latitude) > 1e-7 || Math.abs(longitude) > 1e-7;
    }

    private static String describe(FlightHubError error) {
        if (error == null) {
            return "未知错误";
        }
        return "sdk=" + error.getErrorCode()
                + ", http=" + error.getHttpCode()
                + ", server=" + error.getServerCode()
                + ", device=" + error.getDeviceCode()
                + ", message=" + error.getServerMessage();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String shortMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String text = current.getMessage();
        return text == null || text.isBlank() ? current.getClass().getSimpleName() : text;
    }

    private record Geo(double lat, double lng, double height, String source) {
    }
}
