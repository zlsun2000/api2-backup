package com.example.drone.dashboard;

import com.dji.flighthubsdk.FlightHubSDK;
import com.dji.flighthubsdk.bean.AircraftLocation;
import com.dji.flighthubsdk.bean.Device;
import com.dji.flighthubsdk.bean.DeviceTopo;
import com.dji.flighthubsdk.bean.DockLocation;
import com.dji.flighthubsdk.bean.FlightHubError;
import com.dji.flighthubsdk.bean.HeaderKeyValue;
import com.dji.flighthubsdk.bean.FlightHubSdkConfig;
import com.dji.flighthubsdk.core.DeviceManageModule;
import com.dji.flighthubsdk.core.DeviceStateModule;
import com.dji.flighthubsdk.core.Dock;
import com.dji.flighthubsdk.core.DockOsdModule;
import com.dji.flighthubsdk.core.Drone;
import com.dji.flighthubsdk.core.DroneOsdModule;
import com.dji.flighthubsdk.core.JniLibraryLoader;
import com.dji.flighthubsdk.core.Workspace;
import com.dji.flighthubsdk.generated.FlightHubSdkErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 通过本地 FlightHub SDK 读取真实机场、飞机在线状态和位置。
 *
 * <p>设备列表来自 {@code DeviceManageModule.getDeviceList}；位置来自机场 / 飞机的 OSD 推送。
 * SDK 的所有 listen 都会保存 listenId，并在应用关闭时取消。</p>
 */
@Service
public class DashboardService {

    private static final Logger log = LoggerFactory.getLogger(DashboardService.class);

    private static final long DEVICE_FETCH_TIMEOUT_SECONDS = 8;
    private static final long SUBSCRIBE_RETRY_MILLIS = 20_000;
    private static final long INIT_RETRY_MILLIS = 30_000;

    private final FlightHubSdkProperties properties;
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService initializer;
    private SdkLiveStreamBridge liveStreamBridge;

    private final ReentrantLock fetchLock = new ReentrantLock();
    private final Object cacheLock = new Object();
    private final AtomicBoolean initInProgress = new AtomicBoolean(false);
    private final AtomicLong lastInitAttempt = new AtomicLong(0);

    private final Map<String, DeviceInfo> deviceCache = new LinkedHashMap<>();
    private final Map<String, Position> positions = new ConcurrentHashMap<>();
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();

    private volatile Workspace workspace;
    private volatile boolean initialized;
    private volatile boolean shuttingDown;
    private volatile String sdkMessage = "SDK 尚未初始化";
    private volatile String lastFetchError;
    private volatile String lastSummary;

    public DashboardService(FlightHubSdkProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "fh-sdk-refresher");
            thread.setDaemon(true);
            return thread;
        });
        this.initializer = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "fh-sdk-initializer");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PostConstruct
    void start() {
        if (!properties.isEnabled()) {
            sdkMessage = "FlightHub SDK 已按配置禁用";
            log.warn(sdkMessage);
            return;
        }
        initializer.execute(this::initializeSdk);
        scheduler.scheduleWithFixedDelay(this::tick, 3, 10, TimeUnit.SECONDS);
    }

    /**
     * SDK 是否已完成初始化，设备管理等下游服务应等待该状态后再访问 FlightHubSDK 静态入口。
     */
    public boolean isSdkReady() {
        return initialized && workspace != null;
    }

    public String sdkMessage() {
        return sdkMessage;
    }

    /**
     * 已初始化的 Workspace；未就绪时返回 null，调用方必须自行判空。
     */
    public Workspace workspace() {
        return initialized ? workspace : null;
    }

    /**
     * 最近一次 OSD 上报的设备位置；尚未收到定位时返回 null。
     *
     * <p>与看板列表不同，这里不做“飞机缺失时回退机场位置”的补偿，
     * 调用方（如任务实时地图）需要区分真实飞机位置与机场位置。</p>
     */
    public LatestPosition latestPosition(String sn) {
        if (sn == null || sn.isBlank()) {
            return null;
        }
        Position position = positions.get(sn);
        if (position == null) {
            return null;
        }
        return new LatestPosition(
                position.latitude,
                position.longitude,
                position.height,
                position.heading,
                position.source,
                position.updatedAt
        );
    }

    public DashboardOverview overview() {
        boolean refreshed = refreshNow();
        List<DeviceInfo> cachedDevices;
        synchronized (cacheLock) {
            cachedDevices = new ArrayList<>(deviceCache.values());
        }

        List<DashboardOverview.DashboardDevice> devices = new ArrayList<>();
        for (DeviceInfo info : cachedDevices) {
            if (info.category() != Category.OTHER) {
                devices.add(toDashboardDevice(info));
            }
        }
        devices.sort((left, right) -> {
            int byOnline = Boolean.compare(right.online(), left.online());
            if (byOnline != 0) {
                return byOnline;
            }
            int byCategory = left.category().compareTo(right.category());
            if (byCategory != 0) {
                return byCategory;
            }
            return left.name().compareToIgnoreCase(right.name());
        });

        boolean connected = initialized;
        String status;
        String message;
        if (!properties.isEnabled()) {
            status = "DISABLED";
            message = "FlightHub SDK 已禁用";
        } else if (!initialized) {
            status = "CONNECTING";
            message = sdkMessage;
        } else if (refreshed) {
            status = "LIVE";
            message = "数据来自本地 FlightHub SDK，每 10 秒自动刷新";
        } else {
            status = "DEGRADED";
            message = "设备列表刷新失败：" + (lastFetchError == null ? "未知错误" : lastFetchError);
        }

        return new DashboardOverview(
                Instant.now().toString(),
                connected,
                refreshed,
                status,
                message,
                stats(devices, Category.AIRPORT),
                stats(devices, Category.DRONE),
                List.copyOf(devices)
        );
    }

    private void tick() {
        if (shuttingDown || !properties.isEnabled()) {
            return;
        }
        if (!initialized) {
            long now = System.currentTimeMillis();
            if (now - lastInitAttempt.get() >= INIT_RETRY_MILLIS) {
                initializer.execute(this::initializeSdk);
            }
            return;
        }
        refreshNow();
    }

    private void initializeSdk() {
        if (!initInProgress.compareAndSet(false, true)) {
            return;
        }
        try {
            if (initialized || shuttingDown) {
                return;
            }
            lastInitAttempt.set(System.currentTimeMillis());
            sdkMessage = "正在连接本地 FlightHub SDK...";

            // 第 0 步：加载 JNI，否则鉴权头注入会静默失败。
            JniLibraryLoader.loadLibrary();

            // 第 1 步：注入 HTTP / WebSocket 鉴权头。
            List<HeaderKeyValue> headers = new ArrayList<>();
            headers.add(new HeaderKeyValue(properties.getAuthHeaderKey(), properties.getAuthHeaderValue()));
            FlightHubSdkErrorCode httpCode = FlightHubSDK.setHttpHeaders(headers);
            FlightHubSdkErrorCode websocketCode = FlightHubSDK.setWebSocketAuthHeaders(headers);
            if (httpCode != FlightHubSdkErrorCode.SUCCESS
                    || websocketCode != FlightHubSdkErrorCode.SUCCESS) {
                sdkMessage = "鉴权头注入失败：http=" + httpCode + ", websocket=" + websocketCode;
                log.error(sdkMessage);
                return;
            }

            // 第 2 步：初始化 SDK。底座当前下发 srs 直播地址，而 SDK 3.3.5 本地构建
            // 移除了 srs provider；经本地桥把直播标注改写为 agora 后即可走内置 WHEP 通道，
            // 其余 HTTP 流量原样转发。
            String sdkAddress = properties.getAddress();
            String sdkPort = properties.getPort();
            if (properties.isLiveStreamBridgeEnabled()) {
                if (liveStreamBridge == null) {
                    liveStreamBridge = new SdkLiveStreamBridge(properties, objectMapper);
                }
                String bridgeAddress = liveStreamBridge.start();
                if (bridgeAddress != null) {
                    sdkAddress = bridgeAddress;
                    sdkPort = String.valueOf(liveStreamBridge.port());
                } else {
                    log.warn("直播协议桥未启动，SDK 将直连底座");
                }
            }

            FlightHubSdkConfig config = new FlightHubSdkConfig();
            config.setAddress(sdkAddress);
            config.setPort(sdkPort);
            config.setNotificationServerAddress(properties.getNotificationServerAddress());
            config.setLogLevel(properties.getLogLevel());
            config.setLogToConsole(true);
            config.setShowVersionInfo(true);

            // Linux 下飞机 DRTC 拉流（SEI 内嵌直播）必须先指定 DRTC 节点配置，
            // 否则 LiveModule.start 会因 RTC 通道未初始化返回 ERROR_INVALID_PARAM。
            Path drtcConfig = Path.of("config", "drtc_config_node.json").toAbsolutePath();
            if (Files.isRegularFile(drtcConfig)) {
                config.setDrtcConfigPath(drtcConfig.toString());
                log.info("DRTC 配置路径：{}", drtcConfig);
            } else {
                log.warn("未找到 DRTC 配置 {}，SEI 直播拉流可能失败", drtcConfig);
            }

            FlightHubSdkErrorCode initCode = FlightHubSDK.initialize(config);
            if (initCode != FlightHubSdkErrorCode.SUCCESS
                    && initCode != FlightHubSdkErrorCode.ERROR_ALREADY_INITIALIZED) {
                sdkMessage = "FlightHub SDK 初始化失败：" + initCode;
                log.error(sdkMessage);
                return;
            }

            Workspace currentWorkspace = FlightHubSDK.getWorkspaceInstance();
            if (currentWorkspace == null) {
                sdkMessage = "FlightHub SDK 初始化成功，但 Workspace 为空";
                log.error(sdkMessage);
                return;
            }

            workspace = currentWorkspace;
            initialized = true;
            sdkMessage = "已连接本地 FlightHub SDK";
            log.info("FlightHub SDK 初始化成功，网关={}:{}（上游 {}:{}）",
                    sdkAddress, sdkPort, properties.getAddress(), properties.getPort());
            refreshNow();
        } catch (Throwable error) {
            sdkMessage = "FlightHub SDK 初始化异常：" + shortMessage(error);
            log.error(sdkMessage, error);
        } finally {
            initInProgress.set(false);
        }
    }

    /**
     * 立即拉取一次设备列表，并确保每台设备都已订阅位置推送。
     *
     * @return 本次是否成功从 SDK 拉到实时数据
     */
    private boolean refreshNow() {
        if (!initialized || shuttingDown) {
            return false;
        }
        fetchLock.lock();
        try {
            List<DeviceTopo> topologies = fetchDeviceList();
            updateDeviceCache(topologies);
            lastFetchError = null;
            ensureSubscriptions();
            return true;
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            lastFetchError = shortMessage(error);
            log.warn("刷新 FlightHub 设备列表失败：{}", lastFetchError);
            return false;
        } finally {
            fetchLock.unlock();
        }
    }

    private List<DeviceTopo> fetchDeviceList() throws Exception {
        Workspace currentWorkspace = workspace;
        if (currentWorkspace == null) {
            throw new IllegalStateException("Workspace 未就绪");
        }
        DeviceManageModule module = currentWorkspace.getDeviceManageModule();
        if (module == null) {
            throw new IllegalStateException("DeviceManageModule 不可用");
        }

        CompletableFuture<List<DeviceTopo>> future = new CompletableFuture<>();
        module.getDeviceList((devices, error) -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("getDeviceList 失败：" + describeError(error)));
            } else if (devices == null) {
                future.completeExceptionally(new IllegalStateException("getDeviceList 返回 null"));
            } else {
                future.complete(devices);
            }
        });
        return future.get(DEVICE_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void updateDeviceCache(List<DeviceTopo> topologies) {
        Map<String, DeviceInfo> next = new LinkedHashMap<>();
        for (DeviceTopo topo : topologies) {
            if (topo == null) {
                continue;
            }
            Device parent = topo.getDevice();
            if (parent != null) {
                addDevice(parent, null, next);
            }
            if (topo.getSubDevices() != null) {
                String parentSn = parent == null ? null : trimToNull(parent.getDeviceSn());
                for (Device subDevice : topo.getSubDevices()) {
                    addDevice(subDevice, parentSn, next);
                }
            }
        }
        synchronized (cacheLock) {
            deviceCache.clear();
            deviceCache.putAll(next);
        }

        long airports = next.values().stream().filter(d -> d.category() == Category.AIRPORT).count();
        long aircraft = next.values().stream().filter(d -> d.category() == Category.DRONE).count();
        long onlineAirports = next.values().stream()
                .filter(d -> d.category() == Category.AIRPORT && d.online()).count();
        long onlineAircraft = next.values().stream()
                .filter(d -> d.category() == Category.DRONE && d.online()).count();
        String summary = "设备=" + next.size()
                + "，机场=" + airports + "（在线 " + onlineAirports + "）"
                + "，飞机=" + aircraft + "（在线 " + onlineAircraft + "）";
        if (!summary.equals(lastSummary)) {
            lastSummary = summary;
            log.info("SDK 实时设备列表：{}", summary);
        }
    }

    private void addDevice(Device device, String fallbackParentSn, Map<String, DeviceInfo> next) {
        if (device == null) {
            return;
        }
        String sn = trimToNull(device.getDeviceSn());
        if (sn == null) {
            return;
        }
        String deviceClass = lower(trimToNull(device.getDeviceClass()));
        Category category = Category.from(deviceClass);
        String name = firstNonBlank(device.getDeviceName(), device.getNickname(), sn);
        String nickname = trimToNull(device.getNickname());

        List<String> parentSns = new ArrayList<>();
        if (device.getParentSns() != null) {
            for (String parentSn : device.getParentSns()) {
                String cleaned = trimToNull(parentSn);
                if (cleaned != null) {
                    parentSns.add(cleaned);
                }
            }
        }
        if (parentSns.isEmpty() && fallbackParentSn != null) {
            parentSns.add(fallbackParentSn);
        }

        next.put(sn, new DeviceInfo(
                sn,
                name,
                nickname,
                deviceClass,
                category,
                trimToNull(device.getModelKey()),
                device.isOnline(),
                List.copyOf(parentSns)
        ));
    }

    private void ensureSubscriptions() {
        List<DeviceInfo> devices;
        synchronized (cacheLock) {
            devices = new ArrayList<>(deviceCache.values());
        }
        for (DeviceInfo info : devices) {
            if (info.category() == Category.OTHER) {
                continue;
            }
            Subscription subscription = subscriptions.computeIfAbsent(
                    info.sn(), sn -> new Subscription(sn, info.category()));
            long now = System.currentTimeMillis();
            if (info.category() == Category.AIRPORT) {
                ensureDockSubscription(subscription, now);
            } else if (info.category() == Category.DRONE) {
                ensureDroneSubscription(subscription, now);
            }
        }
    }

    private void ensureDockSubscription(Subscription subscription, long now) {
        if (subscription.dockLocationId >= 0
                || now - subscription.lastDockAttempt < SUBSCRIBE_RETRY_MILLIS) {
            return;
        }
        subscription.lastDockAttempt = now;
        try {
            Dock dock = FlightHubSDK.getDockInstance(subscription.sn);
            if (dock == null) {
                log.debug("机场 {} 暂不可用，稍后重试订阅定位", subscription.sn);
                return;
            }
            DockOsdModule osdModule = dock.getDockOsdModule();
            if (osdModule == null) {
                log.debug("机场 {} 没有 DockOsdModule", subscription.sn);
                return;
            }
            int locationListenId = osdModule.listenDockLocation(location -> {
                if (location != null) {
                    storePosition(subscription.sn, location, null);
                }
            });
            if (locationListenId >= 0) {
                subscription.dockLocationId = locationListenId;
                log.info("已订阅机场 {} 的定位推送", subscription.sn);
            } else {
                log.warn("订阅机场 {} 定位失败，listenId={}", subscription.sn, locationListenId);
            }

            DeviceStateModule stateModule = dock.getDeviceStateModule();
            if (stateModule != null && subscription.dockOnlineId < 0) {
                int onlineListenId = stateModule.listenDockOnlineStatus(status -> {
                    if (status != null) {
                        log.info("机场 {} 在线状态推送：{}", subscription.sn, status.isOnline() ? "在线" : "离线");
                    }
                });
                if (onlineListenId >= 0) {
                    subscription.dockOnlineId = onlineListenId;
                }
            }
        } catch (Throwable error) {
            log.warn("订阅机场 {} 定位异常：{}", subscription.sn, shortMessage(error));
        }
    }

    private void ensureDroneSubscription(Subscription subscription, long now) {
        if (subscription.droneLocationId >= 0
                || now - subscription.lastDroneAttempt < SUBSCRIBE_RETRY_MILLIS) {
            return;
        }
        subscription.lastDroneAttempt = now;
        try {
            Drone drone = FlightHubSDK.getDroneInstance(subscription.sn);
            if (drone == null) {
                log.debug("飞机 {} 暂不可用，稍后重试订阅定位", subscription.sn);
                return;
            }
            DroneOsdModule osdModule = drone.getDroneOsdModule();
            if (osdModule == null) {
                log.debug("飞机 {} 没有 DroneOsdModule", subscription.sn);
                return;
            }
            int locationListenId = osdModule.listenAircraftLocation(location -> {
                if (location != null) {
                    storePosition(subscription.sn, null, location);
                }
            });
            if (locationListenId >= 0) {
                subscription.droneLocationId = locationListenId;
                log.info("已订阅飞机 {} 的定位推送", subscription.sn);
            } else {
                log.warn("订阅飞机 {} 定位失败，listenId={}", subscription.sn, locationListenId);
            }

            DeviceStateModule stateModule = drone.getDeviceStateModule();
            if (stateModule != null && subscription.droneOnlineId < 0) {
                int onlineListenId = stateModule.listenDroneOnlineStatus(status -> {
                    if (status != null) {
                        log.info("飞机 {} 在线状态推送：{}", subscription.sn, status.isOnline() ? "在线" : "离线");
                    }
                });
                if (onlineListenId >= 0) {
                    subscription.droneOnlineId = onlineListenId;
                }
            }
        } catch (Throwable error) {
            log.warn("订阅飞机 {} 定位异常：{}", subscription.sn, shortMessage(error));
        }
    }

    private void storePosition(String sn, DockLocation dockLocation, AircraftLocation aircraftLocation) {
        double latitude;
        double longitude;
        Double height;
        Double heading = null;
        String source;
        if (dockLocation != null) {
            latitude = dockLocation.getLatitude();
            longitude = dockLocation.getLongitude();
            height = dockLocation.getHeight();
            heading = dockLocation.getHeading();
            source = "dock-osd";
        } else if (aircraftLocation != null) {
            latitude = aircraftLocation.getLatitude();
            longitude = aircraftLocation.getLongitude();
            height = aircraftLocation.getHeight();
            source = "aircraft-osd";
        } else {
            return;
        }
        if (!isValidCoordinate(latitude, longitude)) {
            return;
        }
        positions.put(sn, new Position(
                latitude,
                longitude,
                height,
                heading,
                source,
                System.currentTimeMillis()
        ));
        log.debug("设备 {} 定位更新：{}, {}（{}）", sn, latitude, longitude, source);
    }

    private DashboardOverview.DashboardDevice toDashboardDevice(DeviceInfo info) {
        Position position = positions.get(info.sn());
        boolean fallback = false;

        // 飞机停在机场内时，飞机定位暂时缺失则跟随所属机场的位置，避免掉点。
        if (position == null && info.category() == Category.DRONE) {
            for (String parentSn : info.parentSns()) {
                Position parentPosition = positions.get(parentSn);
                if (parentPosition != null) {
                    position = parentPosition;
                    fallback = true;
                    break;
                }
            }
        }

        return new DashboardOverview.DashboardDevice(
                info.sn(),
                info.name(),
                info.nickname(),
                info.deviceClass(),
                info.category().code(),
                info.modelKey(),
                info.online(),
                info.parentSns(),
                position == null ? null : position.latitude(),
                position == null ? null : position.longitude(),
                position == null || fallback ? null : position.height(),
                position == null || fallback ? null : position.heading(),
                position == null ? null : (fallback ? "parent-dock" : position.source()),
                position == null ? null : position.updatedAt()
        );
    }

    private static DashboardOverview.DeviceStats stats(
            List<DashboardOverview.DashboardDevice> devices, Category category) {
        int online = 0;
        int total = 0;
        for (DashboardOverview.DashboardDevice device : devices) {
            if (category.code().equals(device.category())) {
                total++;
                if (device.online()) {
                    online++;
                }
            }
        }
        return new DashboardOverview.DeviceStats(online, total - online, total);
    }

    private static String describeError(FlightHubError error) {
        if (error == null) {
            return "未知错误";
        }
        StringBuilder builder = new StringBuilder();
        builder.append("sdk=").append(error.getErrorCode())
                .append(", http=").append(error.getHttpCode())
                .append(", server=").append(error.getServerCode());
        if (error.getServerMessage() != null && !error.getServerMessage().isBlank()) {
            builder.append(", message=").append(error.getServerMessage());
        }
        return builder.toString();
    }

    private static boolean isValidCoordinate(double latitude, double longitude) {
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude)) {
            return false;
        }
        if (latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180) {
            return false;
        }
        return Math.abs(latitude) > 1e-7 || Math.abs(longitude) > 1e-7;
    }

    private static String shortMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            String cleaned = trimToNull(value);
            if (cleaned != null) {
                return cleaned;
            }
        }
        return "";
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase();
    }

    @PreDestroy
    void stop() {
        shuttingDown = true;
        scheduler.shutdownNow();
        initializer.shutdownNow();
        cancelSubscriptions();
        try {
            if (initialized) {
                FlightHubSdkErrorCode code = FlightHubSDK.shutdown();
                log.info("FlightHub SDK 已关闭：{}", code);
            }
        } catch (Throwable error) {
            log.warn("关闭 FlightHub SDK 异常：{}", shortMessage(error));
        } finally {
            if (liveStreamBridge != null) {
                liveStreamBridge.stop();
            }
        }
    }

    private void cancelSubscriptions() {
        for (Subscription subscription : subscriptions.values()) {
            try {
                if (subscription.category == Category.AIRPORT) {
                    Dock dock = FlightHubSDK.getDockInstance(subscription.sn);
                    if (dock == null) {
                        continue;
                    }
                    if (subscription.dockLocationId >= 0) {
                        DockOsdModule osdModule = dock.getDockOsdModule();
                        if (osdModule != null) {
                            osdModule.cancelListenDockLocation(subscription.dockLocationId);
                        }
                    }
                    if (subscription.dockOnlineId >= 0) {
                        DeviceStateModule stateModule = dock.getDeviceStateModule();
                        if (stateModule != null) {
                            stateModule.cancelListenDockOnlineStatus(subscription.dockOnlineId);
                        }
                    }
                } else if (subscription.category == Category.DRONE) {
                    Drone drone = FlightHubSDK.getDroneInstance(subscription.sn);
                    if (drone == null) {
                        continue;
                    }
                    if (subscription.droneLocationId >= 0) {
                        DroneOsdModule osdModule = drone.getDroneOsdModule();
                        if (osdModule != null) {
                            osdModule.cancelListenAircraftLocation(subscription.droneLocationId);
                        }
                    }
                    if (subscription.droneOnlineId >= 0) {
                        DeviceStateModule stateModule = drone.getDeviceStateModule();
                        if (stateModule != null) {
                            stateModule.cancelListenDroneOnlineStatus(subscription.droneOnlineId);
                        }
                    }
                }
            } catch (Throwable error) {
                log.debug("取消设备 {} 订阅失败：{}", subscription.sn, shortMessage(error));
            }
        }
        subscriptions.clear();
    }

    private enum Category {
        AIRPORT("airport"),
        DRONE("drone"),
        OTHER("other");

        private final String code;

        Category(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }

        public static Category from(String deviceClass) {
            if ("airport".equals(deviceClass) || "dock".equals(deviceClass)) {
                return AIRPORT;
            }
            if ("drone".equals(deviceClass)) {
                return DRONE;
            }
            return OTHER;
        }
    }

    private record DeviceInfo(
            String sn,
            String name,
            String nickname,
            String deviceClass,
            Category category,
            String modelKey,
            boolean online,
            List<String> parentSns
    ) {
    }

    public record LatestPosition(
            double latitude,
            double longitude,
            Double height,
            Double heading,
            String source,
            long updatedAt
    ) {
    }

    private record Position(
            double latitude,
            double longitude,
            Double height,
            Double heading,
            String source,
            long updatedAt
    ) {
    }

    private static final class Subscription {
        private final String sn;
        private final Category category;
        private int dockLocationId = -1;
        private int dockOnlineId = -1;
        private int droneLocationId = -1;
        private int droneOnlineId = -1;
        private long lastDockAttempt;
        private long lastDroneAttempt;

        private Subscription(String sn, Category category) {
            this.sn = sn;
            this.category = category;
        }
    }
}
