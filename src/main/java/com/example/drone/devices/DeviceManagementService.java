package com.example.drone.devices;

import com.dji.flighthubsdk.FlightHubSDK;
import com.dji.flighthubsdk.bean.AircraftAttitude;
import com.dji.flighthubsdk.bean.AircraftBatteryInfo;
import com.dji.flighthubsdk.bean.AircraftLocation;
import com.dji.flighthubsdk.bean.AircraftModeCode;
import com.dji.flighthubsdk.bean.AircraftSpeed;
import com.dji.flighthubsdk.bean.AircraftWindSpeed;
import com.dji.flighthubsdk.bean.Device;
import com.dji.flighthubsdk.bean.DeviceChange;
import com.dji.flighthubsdk.bean.DeviceDetailInfo;
import com.dji.flighthubsdk.bean.DeviceStatusModel;
import com.dji.flighthubsdk.bean.DeviceTopo;
import com.dji.flighthubsdk.bean.DeviceTopoChange;
import com.dji.flighthubsdk.bean.DockCoverState;
import com.dji.flighthubsdk.bean.DockDroneChargeState;
import com.dji.flighthubsdk.bean.DockLocation;
import com.dji.flighthubsdk.bean.DockMeteorologicalInfo;
import com.dji.flighthubsdk.bean.DockModeCode;
import com.dji.flighthubsdk.bean.DockNetworkState;
import com.dji.flighthubsdk.bean.DockPowerState;
import com.dji.flighthubsdk.bean.DockStatusBackupBatteryResult;
import com.dji.flighthubsdk.bean.DockStatusItemResult;
import com.dji.flighthubsdk.bean.DockStatusNetworkStateResult;
import com.dji.flighthubsdk.bean.DockStatusPositionStateResult;
import com.dji.flighthubsdk.bean.DockStatusPropertiesResult;
import com.dji.flighthubsdk.bean.DockStatusTiltAngleResult;
import com.dji.flighthubsdk.bean.DockStorageState;
import com.dji.flighthubsdk.bean.DroneStatusBatteryResult;
import com.dji.flighthubsdk.bean.DroneStatusItemResult;
import com.dji.flighthubsdk.bean.DroneStatusPositionStateResult;
import com.dji.flighthubsdk.bean.DroneStatusPropertiesResult;
import com.dji.flighthubsdk.bean.DroneStatusStorageResult;
import com.dji.flighthubsdk.bean.FlightHubError;
import com.dji.flighthubsdk.bean.ModelInfo;
import com.dji.flighthubsdk.bean.SubDeviceInfo;
import com.dji.flighthubsdk.bean.WorkspaceDeviceChange;
import com.dji.flighthubsdk.core.DeviceManageModule;
import com.dji.flighthubsdk.core.DeviceStateModule;
import com.dji.flighthubsdk.core.Dock;
import com.dji.flighthubsdk.core.DockOsdModule;
import com.dji.flighthubsdk.core.Drone;
import com.dji.flighthubsdk.core.DroneOsdModule;
import com.dji.flighthubsdk.core.Workspace;
import com.dji.flighthubsdk.generated.FlightHubSdkErrorCode;
import com.dji.flighthubsdk.value.DroneModeCode;
import com.example.drone.dashboard.DashboardService;
import com.example.drone.dashboard.FlightHubSdkProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

/**
 * 设备管理模块：设备拓扑、设备详情、机场状态快照、OSD / 在线状态订阅。
 *
 * <p>SDK 由 {@code DashboardService} 统一初始化，本服务只读取已经初始化的
 * {@link Workspace}，避免重复初始化。设备与拓扑变更订阅的 listenId 会在启动后打印到日志。</p>
 */
@Service
@DependsOn("dashboardService")
public class DeviceManagementService {

    private static final Logger log = LoggerFactory.getLogger(DeviceManagementService.class);

    private static final long CALLBACK_TIMEOUT_SECONDS = 8;
    private static final long TOPOLOGY_REFRESH_MILLIS = 5_000;
    private static final long SUBSCRIBE_RETRY_MILLIS = 20_000;
    private static final int MAX_EVENTS = 300;
    private static final int MAX_OSD_CHANGES = 600;

    private static final List<String> DOCK_OSD_ORDER = List.of(
            "location", "power", "meteorology", "network", "storage", "charge", "cover", "mode");
    private static final List<String> DRONE_OSD_ORDER = List.of(
            "location", "battery", "attitude", "speed", "mode", "wind");

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final FlightHubSdkProperties properties;
    private final DashboardService dashboardService;
    private final ScheduledExecutorService scheduler;

    private final ReentrantLock topologyLock = new ReentrantLock();
    private final Object deviceLock = new Object();
    private final Object subscriptionLock = new Object();
    private final Object eventLock = new Object();

    private final LinkedHashMap<String, DeviceNode> deviceCache = new LinkedHashMap<>();
    private final Map<String, DeviceSubscription> subscriptions = new ConcurrentHashMap<>();
    private final Map<String, Map<String, OsdFieldState>> osdFields = new ConcurrentHashMap<>();
    private final Deque<DeviceModels.DeviceEvent> events = new ArrayDeque<>();
    private final Deque<DeviceModels.OsdChange> osdChanges = new ArrayDeque<>();
    private final AtomicLong eventSequence = new AtomicLong();
    private final AtomicLong changeSequence = new AtomicLong();
    private final AtomicBoolean refreshRequested = new AtomicBoolean(false);

    private volatile Workspace workspace;
    private volatile DeviceManageModule manageModule;
    private volatile Integer deviceChangeListenId;
    private volatile Integer topoChangeListenId;
    private volatile long lastSubscriptionAttempt;
    private volatile long lastTopologyRefresh;
    private volatile long lastTopologyAttempt;
    private volatile String lastTopologyError;
    private volatile String lastSummary;
    private volatile String message = "等待 FlightHub SDK 初始化";
    private volatile boolean shuttingDown;

    public DeviceManagementService(
            FlightHubSdkProperties properties, DashboardService dashboardService) {
        this.properties = properties;
        this.dashboardService = dashboardService;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "fh-device-manager");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PostConstruct
    void start() {
        scheduler.scheduleWithFixedDelay(this::tick, 1, 2, TimeUnit.SECONDS);
    }

    private void tick() {
        if (shuttingDown) {
            return;
        }
        try {
            if (!properties.isEnabled()) {
                message = "FlightHub SDK 已按配置禁用";
                return;
            }
            if (!dashboardService.isSdkReady()) {
                // DashboardService 负责 JNI 与 SDK 初始化，未就绪前不能触碰 FlightHubSDK 静态入口。
                message = dashboardService.sdkMessage();
                return;
            }
            if (!ensureWorkspace()) {
                return;
            }
            ensureEventSubscriptions();
            long now = System.currentTimeMillis();
            if (refreshRequested.get() || now - lastTopologyRefresh >= TOPOLOGY_REFRESH_MILLIS) {
                refreshRequested.set(false);
                refreshTopology(false);
            }
            ensureDeviceSubscriptions(now);
        } catch (Throwable error) {
            log.warn("设备管理轮询异常：{}", shortMessage(error));
        }
    }

    private boolean ensureWorkspace() {
        Workspace current = workspace;
        if (current != null) {
            return true;
        }
        try {
            Workspace found = FlightHubSDK.getWorkspaceInstance();
            if (found == null) {
                if (!"等待 FlightHub SDK 初始化".equals(message)) {
                    message = "等待 FlightHub SDK 初始化";
                }
                return false;
            }
            DeviceManageModule module = found.getDeviceManageModule();
            if (module == null) {
                message = "FlightHub SDK 未提供 DeviceManageModule";
                return false;
            }
            workspace = found;
            manageModule = module;
            message = "设备管理模块已连接 FlightHub SDK";
            log.info("设备管理模块已连接 FlightHub SDK Workspace");
            refreshRequested.set(true);
            return true;
        } catch (Throwable error) {
            message = "读取 FlightHub SDK Workspace 失败：" + shortMessage(error);
            log.debug(message);
            return false;
        }
    }

    public DeviceModels.TopologyResponse topology(boolean forceRefresh) {
        if (forceRefresh) {
            refreshTopology(true);
        } else if (isCacheEmpty() && manageModule != null
                && System.currentTimeMillis() - lastTopologyAttempt > 3_000) {
            refreshTopology(true);
        }

        List<DeviceNode> flat = snapshotDevices();
        List<DeviceModels.TopologyNode> roots = buildTree(flat);
        List<DeviceModels.DeviceSummary> devices = flat.stream()
                .map(this::toSummary)
                .toList();

        String responseMessage;
        if (!properties.isEnabled()) {
            responseMessage = "FlightHub SDK 已按配置禁用";
        } else if (manageModule == null) {
            responseMessage = message;
        } else if (lastTopologyError != null) {
            responseMessage = "最近一次拓扑刷新失败：" + lastTopologyError;
        } else {
            responseMessage = "设备拓扑由 FlightHub SDK 实时提供";
        }

        return new DeviceModels.TopologyResponse(
                Instant.now().toString(),
                manageModule != null,
                responseMessage,
                subscriptionInfo(),
                devices.size(),
                roots,
                devices
        );
    }

    public boolean refreshNow() {
        return refreshTopology(true);
    }

    public DeviceModels.DeviceDetailResponse detail(String sn) {
        DeviceNode node = findDevice(sn);
        if (node == null) {
            return null;
        }
        DeviceManageModule module = manageModule;
        if (module == null) {
            return detailResponse(node, "SDK 尚未就绪：" + message, null);
        }
        try {
            DeviceDetailInfo info = fetchDeviceDetail(module, sn);
            return detailResponse(node, null, info);
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return detailResponse(node, shortMessage(error), null);
        }
    }

    public DeviceModels.SnapshotResponse snapshot(String sn) {
        DeviceNode node = findDevice(sn);
        if (node == null) {
            return null;
        }
        DeviceManageModule module = manageModule;
        if (module == null) {
            return emptySnapshot(node, "SDK 尚未就绪：" + message);
        }
        try {
            if (CATEGORY_AIRPORT.equals(node.category())) {
                return fetchDockSnapshot(node, module);
            }
            if (CATEGORY_DRONE.equals(node.category())) {
                return fetchDroneSnapshot(node, module);
            }
            return emptySnapshot(node, "该设备类型没有可用的状态快照");
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return emptySnapshot(node, "读取状态快照失败：" + shortMessage(error));
        }
    }

    public DeviceModels.OsdResponse osd(String sn, int limit) {
        DeviceNode node = findDevice(sn);
        if (node == null) {
            return null;
        }
        Map<String, OsdFieldState> states = osdFields.get(sn);
        List<DeviceModels.OsdField> fields = new ArrayList<>();
        if (states != null) {
            List<String> order = CATEGORY_AIRPORT.equals(node.category())
                    ? DOCK_OSD_ORDER
                    : DRONE_OSD_ORDER;
            for (String key : order) {
                OsdFieldState state = states.get(key);
                if (state != null) {
                    fields.add(new DeviceModels.OsdField(
                            key, state.label(), state.value(), state.updatedAt()));
                }
            }
            for (Map.Entry<String, OsdFieldState> entry : states.entrySet()) {
                if (!order.contains(entry.getKey())) {
                    OsdFieldState state = entry.getValue();
                    fields.add(new DeviceModels.OsdField(
                            entry.getKey(), state.label(), state.value(), state.updatedAt()));
                }
            }
        }

        String responseMessage;
        if (!fields.isEmpty()) {
            responseMessage = "OSD 数据由 FlightHub SDK 实时推送";
        } else if (!node.online()) {
            responseMessage = "设备离线，暂无 OSD 推送";
        } else if (CATEGORY_AIRPORT.equals(node.category()) || CATEGORY_DRONE.equals(node.category())) {
            responseMessage = "等待 FlightHub SDK 推送 OSD 数据";
        } else {
            responseMessage = "该设备类型没有 OSD 订阅";
        }

        return new DeviceModels.OsdResponse(
                node.sn(),
                node.name(),
                node.category(),
                node.online(),
                System.currentTimeMillis(),
                responseMessage,
                fields,
                osdChangesSnapshot(sn, limit)
        );
    }

    public DeviceModels.EventsResponse events(int limit, String sn) {
        int max = Math.max(1, Math.min(limit, MAX_EVENTS));
        List<DeviceModels.DeviceEvent> result = new ArrayList<>();
        synchronized (eventLock) {
            for (DeviceModels.DeviceEvent event : events) {
                if (sn == null || sn.isBlank() || sn.equals(event.sn())) {
                    result.add(event);
                    if (result.size() >= max) {
                        break;
                    }
                }
            }
        }
        return new DeviceModels.EventsResponse(System.currentTimeMillis(), result);
    }

    private boolean refreshTopology(boolean wait) {
        boolean locked = false;
        try {
            if (wait) {
                topologyLock.lock();
                locked = true;
            } else {
                locked = topologyLock.tryLock();
            }
            if (!locked) {
                return false;
            }
            if (shuttingDown) {
                return false;
            }
            DeviceManageModule module = manageModule;
            if (module == null) {
                return false;
            }
            lastTopologyAttempt = System.currentTimeMillis();
            List<DeviceTopo> topologies = fetchDeviceList(module);
            updateTopology(topologies);
            lastTopologyRefresh = System.currentTimeMillis();
            lastTopologyError = null;
            message = "设备拓扑由 FlightHub SDK 实时提供";
            refreshRequested.set(false);
            ensureDeviceSubscriptions(lastTopologyRefresh);
            return true;
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            lastTopologyError = shortMessage(error);
            log.warn("刷新设备拓扑失败：{}", lastTopologyError);
            return false;
        } finally {
            if (locked) {
                topologyLock.unlock();
            }
        }
    }

    private List<DeviceTopo> fetchDeviceList(DeviceManageModule module) throws Exception {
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
        return future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void updateTopology(List<DeviceTopo> topologies) {
        LinkedHashMap<String, DeviceNode> next = new LinkedHashMap<>();
        for (DeviceTopo topo : topologies) {
            if (topo == null) {
                continue;
            }
            Device parent = topo.getDevice();
            String parentSn = parent == null ? null : trimToNull(parent.getDeviceSn());
            addDevice(next, parent, null);
            if (topo.getSubDevices() != null) {
                for (Device subDevice : topo.getSubDevices()) {
                    addDevice(next, subDevice, parentSn);
                }
            }
        }

        synchronized (deviceLock) {
            deviceCache.clear();
            deviceCache.putAll(next);
        }

        long airports = next.values().stream()
                .filter(d -> CATEGORY_AIRPORT.equals(d.category())).count();
        long aircraft = next.values().stream()
                .filter(d -> CATEGORY_DRONE.equals(d.category())).count();
        long gateways = next.values().stream()
                .filter(d -> CATEGORY_GATEWAY.equals(d.category())).count();
        long online = next.values().stream().filter(DeviceNode::online).count();
        String summary = "设备=" + next.size()
                + "，机场=" + airports
                + "，飞机=" + aircraft
                + "，网关=" + gateways
                + "，在线=" + online;
        if (!summary.equals(lastSummary)) {
            lastSummary = summary;
            log.info("SDK 设备拓扑：{}，SN={}", summary, next.keySet());
        }
    }

    private static void addDevice(
            LinkedHashMap<String, DeviceNode> next, Device device, String fallbackParentSn) {
        if (device == null) {
            return;
        }
        String sn = trimToNull(device.getDeviceSn());
        if (sn == null) {
            return;
        }
        String deviceClass = lower(trimToNull(device.getDeviceClass()));
        String category = category(deviceClass);
        String name = firstNonBlank(device.getDeviceName(), device.getNickname(), sn);
        String nickname = trimToNull(device.getNickname());
        String modelKey = trimToNull(device.getModelKey());

        List<String> parentSns = new ArrayList<>();
        if (device.getParentSns() != null) {
            for (String parentSn : device.getParentSns()) {
                String cleaned = trimToNull(parentSn);
                if (cleaned != null && !cleaned.equals(sn) && !parentSns.contains(cleaned)) {
                    parentSns.add(cleaned);
                }
            }
        }
        if (parentSns.isEmpty() && fallbackParentSn != null && !fallbackParentSn.equals(sn)) {
            parentSns.add(fallbackParentSn);
        }

        DeviceNode existing = next.get(sn);
        if (existing != null) {
            if (parentSns.isEmpty()) {
                parentSns = existing.parentSns();
            }
            if (name.isBlank()) {
                name = existing.name();
            }
            if (nickname == null) {
                nickname = existing.nickname();
            }
            if (modelKey == null) {
                modelKey = existing.modelKey();
            }
        }

        next.put(sn, new DeviceNode(
                sn,
                name,
                nickname,
                deviceClass,
                category,
                modelKey,
                device.isOnline(),
                List.copyOf(parentSns)
        ));
    }

    private DeviceModels.DeviceDetailResponse detailResponse(
            DeviceNode node, String error, DeviceDetailInfo detail) {
        DeviceModels.DeviceDetail mapped = null;
        if (detail != null) {
            List<DeviceModels.SubDeviceView> subDevices = new ArrayList<>();
            if (detail.getSubDevices() != null) {
                for (SubDeviceInfo subDevice : detail.getSubDevices()) {
                    subDevices.add(mapSubDevice(subDevice));
                }
            }
            mapped = new DeviceModels.DeviceDetail(
                    detail.getNickname(),
                    mapModel(detail.getModelInfo()),
                    detail.getDeviceAddTime(),
                    detail.getDeviceFirmwareVersion(),
                    detail.getDeviceFirmwareStatus(),
                    detail.getDeviceWorkingStatus(),
                    detail.getCompleteMachineSn(),
                    List.copyOf(subDevices)
            );
        }
        return new DeviceModels.DeviceDetailResponse(
                node.sn(),
                node.name(),
                node.nickname(),
                node.deviceClass(),
                node.category(),
                node.modelKey(),
                node.online(),
                node.parentSns(),
                error,
                mapped
        );
    }

    private static DeviceModels.ModelView mapModel(ModelInfo info) {
        if (info == null) {
            return null;
        }
        return new DeviceModels.ModelView(
                info.getKey(),
                info.getDomain(),
                info.getType(),
                info.getSubType(),
                info.getName(),
                info.getDeviceClass(),
                info.getDevelopCode()
        );
    }

    private static DeviceModels.SubDeviceView mapSubDevice(SubDeviceInfo info) {
        if (info == null) {
            return null;
        }
        return new DeviceModels.SubDeviceView(
                info.getDeviceSn(),
                info.getNickname(),
                mapModel(info.getModelInfo()),
                info.isOnline(),
                info.getDeviceFirmwareVersion(),
                info.getDeviceFirmwareStatus(),
                info.getDeviceWorkingStatus(),
                info.getFlysafeDatabaseVersion(),
                info.getParentSns() == null ? List.of() : List.copyOf(info.getParentSns())
        );
    }

    private DeviceDetailInfo fetchDeviceDetail(DeviceManageModule module, String sn) throws Exception {
        CompletableFuture<DeviceDetailInfo> future = new CompletableFuture<>();
        module.getDeviceDetailInfo(sn, (error, detail) -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("getDeviceDetailInfo 失败：" + describeError(error)));
            } else if (detail == null) {
                future.completeExceptionally(
                        new IllegalStateException("getDeviceDetailInfo 返回 null"));
            } else {
                future.complete(detail);
            }
        });
        return future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private DeviceModels.SnapshotResponse fetchDockSnapshot(
            DeviceNode node, DeviceManageModule module) throws Exception {
        CompletableFuture<List<DockStatusItemResult>> future = new CompletableFuture<>();
        module.getDockDeviceStatus(List.of(node.sn()), (error, result) -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("getDockDeviceStatus 失败：" + describeError(error)));
            } else if (result == null) {
                future.completeExceptionally(
                        new IllegalStateException("getDockDeviceStatus 返回 null"));
            } else {
                future.complete(result);
            }
        });
        List<DockStatusItemResult> results = future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        DockStatusItemResult item = results == null ? null : results.stream()
                .filter(value -> node.sn().equals(value.getSn()))
                .findFirst()
                .orElse(results.isEmpty() ? null : results.get(0));
        if (item == null) {
            return emptySnapshot(node, "SDK 未返回该机场的状态快照");
        }

        List<DeviceModels.KeyValue> fields = new ArrayList<>();
        DeviceStatusModel model = item.getDeviceModel();
        if (model != null) {
            fields.add(keyValue("deviceModel", "设备型号", joinNonBlank(model.getName(), model.getKey())));
            fields.add(keyValue("deviceClass", "设备类别", joinNonBlank(model.getDeviceClass(), model.getKey())));
        }
        fields.add(keyValue("online", "在线状态", item.isOnline() ? "在线" : "离线"));
        fields.add(keyValue("updatedTime", "数据更新时间", formatTime(item.getUpdatedTime())));

        DockStatusPropertiesResult p = item.getProperties();
        if (p != null) {
            fields.add(keyValue("environmentTemperature", "环境温度",
                    number(p.getEnvironmentTemperature(), 1, " °C")));
            fields.add(keyValue("temperature", "舱内温度", number(p.getTemperature(), 1, " °C")));
            fields.add(keyValue("humidity", "湿度", percentage(p.getHumidity())));
            fields.add(keyValue("rainfall", "雨量", p.getRainfall() + " mm"));
            fields.add(keyValue("workingVoltage", "工作电压",
                    number(p.getWorkingVoltage() / 1000.0, 2, " V")));
            fields.add(keyValue("electricSupplyVoltage", "供电电压",
                    p.getElectricSupplyVoltage() + " V"));
            fields.add(keyValue("acdcPowerInput", "AC/DC 输入",
                    number(p.getAcdcPowerInput(), 1, " W")));
            fields.add(keyValue("poePowerOutput", "POE 输出",
                    number(p.getPoePowerOutput(), 1, " W")));
            fields.add(keyValue("jobNumber", "作业次数", String.valueOf(p.getJobNumber())));
            fields.add(keyValue("accTime", "累计运行", duration(p.getAccTime())));
            addDockNestedFields(fields, p);
        }

        return new DeviceModels.SnapshotResponse(
                node.sn(),
                node.name(),
                node.category(),
                item.isOnline(),
                item.getUpdatedTime(),
                model == null ? node.name() : joinNonBlank(model.getName(), model.getKey()),
                node.modelKey(),
                System.currentTimeMillis(),
                "机场状态快照来自 getDockDeviceStatus",
                List.copyOf(fields)
        );
    }

    private static void addDockNestedFields(
            List<DeviceModels.KeyValue> fields, DockStatusPropertiesResult p) {
        DockStatusBackupBatteryResult backupBattery = p.getBackupBattery();
        if (backupBattery != null) {
            fields.add(keyValue("backupBattery", "备份电池",
                    "电压 " + backupBattery.getVoltage() + " V · 温度 "
                            + number(backupBattery.getTemperature(), 1, " °C")
                            + " · 开关 " + backupBattery.getSwitchState()));
        }

        DockStatusNetworkStateResult network = p.getNetworkState();
        if (network != null) {
            fields.add(keyValue("networkState", "网络状态",
                    "类型 " + network.getType() + " · 质量 " + network.getQuality()
                            + " · 速率 " + network.getRate()));
        }

        DockStatusPositionStateResult position = p.getPositionState();
        if (position != null) {
            fields.add(keyValue("positionState", "定位状态",
                    "GPS " + position.getGpsNumber() + " · 质量 " + position.getQuality()
                            + " · RTK " + position.getRtkNumber()
                            + " · 固定 " + position.getFixed()
                            + " · 标定 " + position.getCalibration()));
        }

        DockStatusTiltAngleResult tilt = p.getTiltAngle();
        if (tilt != null) {
            fields.add(keyValue("tiltAngle", "机场倾角",
                    (tilt.getValid() == 1 ? number(tilt.getValue(), 2, "°") : "无效")));
        }
    }

    private DeviceModels.SnapshotResponse fetchDroneSnapshot(
            DeviceNode node, DeviceManageModule module) throws Exception {
        CompletableFuture<List<DroneStatusItemResult>> future = new CompletableFuture<>();
        module.getDroneDeviceStatus(List.of(node.sn()), (error, result) -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("getDroneDeviceStatus 失败：" + describeError(error)));
            } else if (result == null) {
                future.completeExceptionally(
                        new IllegalStateException("getDroneDeviceStatus 返回 null"));
            } else {
                future.complete(result);
            }
        });
        List<DroneStatusItemResult> results = future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        DroneStatusItemResult item = results == null ? null : results.stream()
                .filter(value -> node.sn().equals(value.getSn()))
                .findFirst()
                .orElse(results.isEmpty() ? null : results.get(0));
        if (item == null) {
            return emptySnapshot(node, "SDK 未返回该飞机的状态快照");
        }

        List<DeviceModels.KeyValue> fields = new ArrayList<>();
        DeviceStatusModel model = item.getDeviceModel();
        if (model != null) {
            fields.add(keyValue("deviceModel", "设备型号", joinNonBlank(model.getName(), model.getKey())));
            fields.add(keyValue("deviceClass", "设备类别", joinNonBlank(model.getDeviceClass(), model.getKey())));
        }
        fields.add(keyValue("online", "在线状态", item.isOnline() ? "在线" : "离线"));
        fields.add(keyValue("updatedTime", "数据更新时间", formatTime(item.getUpdatedTime())));

        DroneStatusPropertiesResult p = item.getProperties();
        if (p != null) {
            fields.add(keyValue("modeCode", "飞行模式", droneModeLabel(p.getModeCode())));
            fields.add(keyValue("heightLimit", "限高", p.getHeightLimit() + " m"));
            fields.add(keyValue("homeDistance", "返航点距离",
                    number(p.getHomeDistance(), 1, " m")));
            fields.add(keyValue("horizontalSpeed", "水平速度",
                    p.getHorizontalSpeed() + " m/s"));
            fields.add(keyValue("verticalSpeed", "垂直速度",
                    p.getVerticalSpeed() + " m/s"));
            fields.add(keyValue("remainingPowerForReturnHome", "返航电量",
                    p.getRemainingPowerForReturnHome() + " %"));
            fields.add(keyValue("totalFlightTime", "累计飞行时长",
                    number(p.getTotalFlightTime(), 1, " s")));
            fields.add(keyValue("totalFlightDistance", "累计飞行里程",
                    number(p.getTotalFlightDistance(), 1, " m")));
            fields.add(keyValue("totalFlightSorties", "累计架次",
                    String.valueOf(p.getTotalFlightSorties())));
            addDroneNestedFields(fields, p);
        }

        return new DeviceModels.SnapshotResponse(
                node.sn(),
                node.name(),
                node.category(),
                item.isOnline(),
                item.getUpdatedTime(),
                model == null ? node.name() : joinNonBlank(model.getName(), model.getKey()),
                node.modelKey(),
                System.currentTimeMillis(),
                "飞机状态快照来自 getDroneDeviceStatus",
                List.copyOf(fields)
        );
    }

    private static void addDroneNestedFields(
            List<DeviceModels.KeyValue> fields, DroneStatusPropertiesResult p) {
        DroneStatusBatteryResult battery = p.getBattery();
        if (battery != null) {
            fields.add(keyValue("battery", "电池",
                    battery.getCapacityPercent() + " % · 剩余飞行 "
                            + battery.getRemainFlightTime() + " min · 返航 "
                            + battery.getReturnHomePower() + " % · 降落 "
                            + battery.getLandingPower() + " %"));
        }

        DroneStatusStorageResult storage = p.getStorage();
        if (storage != null) {
            fields.add(keyValue("storage", "存储",
                    "已用 " + storage.getUsed() + " KB / 总计 " + storage.getTotal() + " KB"));
        }

        DroneStatusPositionStateResult position = p.getPositionState();
        if (position != null) {
            fields.add(keyValue("positionState", "定位状态",
                    "GPS " + position.getGpsNumber() + " · 质量 " + position.getQuality()
                            + " · RTK " + position.getRtkNumber()
                            + " · 固定 " + position.getFixed()));
        }
    }

    private DeviceModels.SnapshotResponse emptySnapshot(DeviceNode node, String message) {
        return new DeviceModels.SnapshotResponse(
                node.sn(),
                node.name(),
                node.category(),
                node.online(),
                0,
                node.name(),
                node.modelKey(),
                System.currentTimeMillis(),
                message,
                List.of()
        );
    }

    private static DeviceModels.KeyValue keyValue(String key, String label, String value) {
        return new DeviceModels.KeyValue(key, label, value == null || value.isBlank() ? "—" : value);
    }

    private List<DeviceModels.OsdChange> osdChangesSnapshot(String sn, int limit) {
        int max = Math.max(1, Math.min(limit, MAX_OSD_CHANGES));
        List<DeviceModels.OsdChange> result = new ArrayList<>();
        synchronized (eventLock) {
            for (DeviceModels.OsdChange change : osdChanges) {
                if (change.sn().equals(sn)) {
                    result.add(change);
                    if (result.size() >= max) {
                        break;
                    }
                }
            }
        }
        return result;
    }

    private DeviceModels.DeviceSummary toSummary(DeviceNode node) {
        return new DeviceModels.DeviceSummary(
                node.sn(),
                node.name(),
                node.nickname(),
                node.deviceClass(),
                node.category(),
                node.modelKey(),
                node.online(),
                node.parentSns()
        );
    }

    private List<DeviceModels.TopologyNode> buildTree(List<DeviceNode> flat) {
        Map<String, NodeBuilder> builders = new LinkedHashMap<>();
        for (DeviceNode node : flat) {
            builders.put(node.sn(), new NodeBuilder(node));
        }
        List<NodeBuilder> roots = new ArrayList<>();
        for (NodeBuilder builder : builders.values()) {
            NodeBuilder parent = null;
            for (String parentSn : builder.node.parentSns()) {
                if (!parentSn.equals(builder.node.sn()) && builders.containsKey(parentSn)) {
                    parent = builders.get(parentSn);
                    break;
                }
            }
            if (parent == null) {
                roots.add(builder);
            } else {
                parent.children.add(builder);
            }
        }
        return roots.stream().map(this::toTopologyNode).toList();
    }

    private DeviceModels.TopologyNode toTopologyNode(NodeBuilder builder) {
        DeviceNode node = builder.node;
        return new DeviceModels.TopologyNode(
                node.sn(),
                node.name(),
                node.nickname(),
                node.deviceClass(),
                node.category(),
                node.modelKey(),
                node.online(),
                node.parentSns(),
                builder.children.stream().map(this::toTopologyNode).toList()
        );
    }

    private DeviceModels.SubscriptionInfo subscriptionInfo() {
        boolean subscribed = deviceChangeListenId != null && topoChangeListenId != null;
        String info = subscribed
                ? "设备与拓扑变更事件已订阅"
                : "等待设备与拓扑变更事件订阅";
        return new DeviceModels.SubscriptionInfo(
                deviceChangeListenId,
                topoChangeListenId,
                subscribed,
                info
        );
    }

    private void ensureEventSubscriptions() {
        if (deviceChangeListenId != null && topoChangeListenId != null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastSubscriptionAttempt < SUBSCRIBE_RETRY_MILLIS) {
            return;
        }
        lastSubscriptionAttempt = now;
        DeviceManageModule module = manageModule;
        if (module == null) {
            return;
        }
        synchronized (subscriptionLock) {
            if (deviceChangeListenId == null) {
                try {
                    int listenId = module.listenWorkspaceDeviceChanged(this::onWorkspaceDeviceChanged);
                    if (listenId >= 0) {
                        deviceChangeListenId = listenId;
                        log.info("设备变更订阅成功：listenWorkspaceDeviceChanged listenId={}", listenId);
                    } else {
                        log.warn("设备变更订阅失败：listenWorkspaceDeviceChanged listenId={}", listenId);
                    }
                } catch (Throwable error) {
                    log.warn("设备变更订阅异常：{}", shortMessage(error));
                }
            }
            if (topoChangeListenId == null) {
                try {
                    int listenId = module.listenDeviceTopoChanged(this::onDeviceTopologyChanged);
                    if (listenId >= 0) {
                        topoChangeListenId = listenId;
                        log.info("拓扑变更订阅成功：listenDeviceTopoChanged listenId={}", listenId);
                    } else {
                        log.warn("拓扑变更订阅失败：listenDeviceTopoChanged listenId={}", listenId);
                    }
                } catch (Throwable error) {
                    log.warn("拓扑变更订阅异常：{}", shortMessage(error));
                }
            }
            if (deviceChangeListenId != null && topoChangeListenId != null) {
                log.info("设备管理事件订阅完成：deviceChangeListenId={}，topoChangeListenId={}",
                        deviceChangeListenId, topoChangeListenId);
            }
        }
    }

    private void onWorkspaceDeviceChanged(WorkspaceDeviceChange change) {
        if (change == null) {
            return;
        }
        List<String> parts = new ArrayList<>();
        String firstSn = null;
        if (change.getDeviceChanges() != null) {
            for (DeviceChange item : change.getDeviceChanges()) {
                if (item == null) {
                    continue;
                }
                List<String> sns = item.getChangeDevices() == null
                        ? List.of()
                        : item.getChangeDevices();
                if (firstSn == null && !sns.isEmpty()) {
                    firstSn = sns.get(0);
                }
                parts.add((item.getChangeType() == null ? "unknown" : item.getChangeType())
                        + "=" + String.join(",", sns));
            }
        }
        String detail = parts.isEmpty() ? "无设备明细" : String.join("；", parts);
        log.info("收到设备变更事件：{}", detail);
        addEvent("WORKSPACE_DEVICE_CHANGE", firstSn, "设备变更", detail);
        refreshRequested.set(true);
    }

    private void onDeviceTopologyChanged(DeviceTopoChange change) {
        if (change == null) {
            return;
        }
        List<String> devices = change.getDevices() == null ? List.of() : change.getDevices();
        String detail = "网关 " + safe(change.getGatewaySn()) + " · 设备 " + devices;
        log.info("收到拓扑变更事件：{}", detail);
        addEvent("TOPOLOGY_CHANGE", change.getGatewaySn(), "拓扑变更", detail);
        refreshRequested.set(true);
    }

    private void ensureDeviceSubscriptions(long now) {
        List<DeviceNode> nodes = snapshotDevices();
        for (DeviceNode node : nodes) {
            if (CATEGORY_AIRPORT.equals(node.category())) {
                if (!subscriptionDue(node, now)) {
                    continue;
                }
                Dock dock = null;
                try {
                    dock = FlightHubSDK.getDockInstance(node.sn());
                } catch (Throwable error) {
                    log.debug("获取机场实例失败 {}：{}", node.sn(), shortMessage(error));
                }
                if (dock == null) {
                    log.debug("机场 {} 暂不可用，稍后重试 OSD 订阅", node.sn());
                    continue;
                }
                DeviceSubscription subscription = subscriptions.computeIfAbsent(
                        node.sn(), key -> new DeviceSubscription(key, CATEGORY_AIRPORT));
                subscribeDock(node, dock, subscription);
            } else if (CATEGORY_DRONE.equals(node.category())) {
                if (!subscriptionDue(node, now)) {
                    continue;
                }
                Drone drone = null;
                try {
                    drone = FlightHubSDK.getDroneInstance(node.sn());
                } catch (Throwable error) {
                    log.debug("获取飞机实例失败 {}：{}", node.sn(), shortMessage(error));
                }
                if (drone == null) {
                    log.debug("飞机 {} 暂不可用，稍后重试 OSD 订阅", node.sn());
                    continue;
                }
                DeviceSubscription subscription = subscriptions.computeIfAbsent(
                        node.sn(), key -> new DeviceSubscription(key, CATEGORY_DRONE));
                subscribeDrone(node, drone, subscription);
            }
        }
    }

    private boolean subscriptionDue(DeviceNode node, long now) {
        DeviceSubscription subscription = subscriptions.get(node.sn());
        if (subscription != null && subscription.complete()) {
            return false;
        }
        return subscription == null || subscription.attemptDue(now);
    }

    private void subscribeDock(DeviceNode node, Dock dock, DeviceSubscription subscription) {
        DockOsdModule osd = dock.getDockOsdModule();
        int added = 0;
        if (osd != null) {
            if (!subscription.has("location")) {
                added += store(subscription, "location",
                        osd.listenDockLocation(location -> onDockLocation(node.sn(), location)));
            }
            if (!subscription.has("power")) {
                added += store(subscription, "power",
                        osd.listenDockPowerState(power -> onDockPower(node.sn(), power)));
            }
            if (!subscription.has("meteorology")) {
                added += store(subscription, "meteorology",
                        osd.listenDockMeteorologicalInfo(info -> onDockWeather(node.sn(), info)));
            }
            if (!subscription.has("network")) {
                added += store(subscription, "network",
                        osd.listenDockNetworkState(state -> onDockNetwork(node.sn(), state)));
            }
            if (!subscription.has("storage")) {
                added += store(subscription, "storage",
                        osd.listenDockStorageState(state -> onDockStorage(node.sn(), state)));
            }
            if (!subscription.has("charge")) {
                added += store(subscription, "charge",
                        osd.listenDockDroneChargeState(state -> onDockCharge(node.sn(), state)));
            }
            if (!subscription.has("cover")) {
                added += store(subscription, "cover",
                        osd.listenDockCoverState(state -> onDockCover(node.sn(), state)));
            }
            if (!subscription.has("mode")) {
                added += store(subscription, "mode",
                        osd.listenDockModeCode(state -> onDockMode(node.sn(), state)));
            }
        } else {
            log.debug("机场 {} 没有 DockOsdModule", node.sn());
        }

        DeviceStateModule stateModule = dock.getDeviceStateModule();
        if (stateModule != null && !subscription.has("online")) {
            added += store(subscription, "online",
                    stateModule.listenDockOnlineStatus(status -> {
                        if (status != null) {
                            onOnlineChange(node.sn(), status.isOnline());
                        }
                    }));
        }

        if (added > 0) {
            log.info("机场 {} 已订阅 OSD/在线状态，listenIds={}", node.sn(), subscription.ids());
        }
    }

    private void subscribeDrone(DeviceNode node, Drone drone, DeviceSubscription subscription) {
        DroneOsdModule osd = drone.getDroneOsdModule();
        int added = 0;
        if (osd != null) {
            if (!subscription.has("location")) {
                added += store(subscription, "location",
                        osd.listenAircraftLocation(location -> onAircraftLocation(node.sn(), location)));
            }
            if (!subscription.has("battery")) {
                added += store(subscription, "battery",
                        osd.listenAircraftBatteryInfo(battery -> onAircraftBattery(node.sn(), battery)));
            }
            if (!subscription.has("attitude")) {
                added += store(subscription, "attitude",
                        osd.listenAircraftAttitude(attitude -> onAircraftAttitude(node.sn(), attitude)));
            }
            if (!subscription.has("speed")) {
                added += store(subscription, "speed",
                        osd.listenAircraftSpeed(speed -> onAircraftSpeed(node.sn(), speed)));
            }
            if (!subscription.has("mode")) {
                added += store(subscription, "mode",
                        osd.listenAircraftModeCode(mode -> onAircraftMode(node.sn(), mode)));
            }
            if (!subscription.has("wind")) {
                added += store(subscription, "wind",
                        osd.listenAircraftWindSpeed(wind -> onAircraftWind(node.sn(), wind)));
            }
        } else {
            log.debug("飞机 {} 没有 DroneOsdModule", node.sn());
        }

        DeviceStateModule stateModule = drone.getDeviceStateModule();
        if (stateModule != null && !subscription.has("online")) {
            added += store(subscription, "online",
                    stateModule.listenDroneOnlineStatus(status -> {
                        if (status != null) {
                            onOnlineChange(node.sn(), status.isOnline());
                        }
                    }));
        }

        if (added > 0) {
            log.info("飞机 {} 已订阅 OSD/在线状态，listenIds={}", node.sn(), subscription.ids());
        }
    }

    private static int store(DeviceSubscription subscription, String key, int listenId) {
        if (listenId >= 0) {
            subscription.put(key, listenId);
            return 1;
        }
        log.warn("设备 {} 的 {} 订阅失败，listenId={}", subscription.sn, key, listenId);
        return 0;
    }

    private void onDockLocation(String sn, DockLocation location) {
        if (location == null || !validCoordinate(location.getLatitude(), location.getLongitude())) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "%.6f, %.6f · 高度 %.2f m · 航向 %.2f°",
                location.getLatitude(), location.getLongitude(),
                location.getHeight(), location.getHeading());
        updateField(sn, "location", "位置", value);
    }

    private void onDockPower(String sn, DockPowerState power) {
        if (power == null) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "供电 %d V · 工作 %.2f V / %.2f A",
                power.getElectricSupplyVoltage(),
                power.getWorkingVoltage() / 1000.0,
                power.getWorkingCurrent() / 1000.0);
        updateField(sn, "power", "供电", value);
    }

    private void onDockWeather(String sn, DockMeteorologicalInfo info) {
        if (info == null) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "温度 %.1f °C · 环境 %.1f °C · 湿度 %s · 风速 %.2f m/s · 雨量 %d",
                info.getTemperature(), info.getEnvironmentTemperature(),
                percentage(info.getHumidity()), info.getWindSpeed(), info.getRainfall());
        updateField(sn, "meteorology", "气象", value);
    }

    private void onDockNetwork(String sn, DockNetworkState state) {
        if (state == null) {
            return;
        }
        String value = "类型 " + state.getType() + " · 质量 " + state.getQuality()
                + " · 速率 " + state.getRate();
        updateField(sn, "network", "网络", value);
    }

    private void onDockStorage(String sn, DockStorageState state) {
        if (state == null) {
            return;
        }
        String value = storageText(state.getUsed(), state.getTotal());
        updateField(sn, "storage", "存储", value);
    }

    private void onDockCharge(String sn, DockDroneChargeState state) {
        if (state == null) {
            return;
        }
        String value = "状态码 " + state.getState() + " · 飞机电量 " + state.getCapacityPercent() + " %";
        updateField(sn, "charge", "充电", value);
    }

    private void onDockCover(String sn, DockCoverState state) {
        if (state == null) {
            return;
        }
        String value = switch (state.getCoverState()) {
            case 0 -> "关闭";
            case 1 -> "打开";
            default -> "状态码 " + state.getCoverState();
        };
        updateField(sn, "cover", "舱盖", value);
    }

    private void onDockMode(String sn, DockModeCode mode) {
        if (mode == null) {
            return;
        }
        updateField(sn, "mode", "机场模式", "模式码 " + mode.getModeCode());
    }

    private void onAircraftLocation(String sn, AircraftLocation location) {
        if (location == null || !validCoordinate(location.getLatitude(), location.getLongitude())) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "%.6f, %.6f · 高度 %.2f m · 海拔 %.2f m",
                location.getLatitude(), location.getLongitude(),
                location.getHeight(), location.getElevation());
        updateField(sn, "location", "位置", value);
    }

    private void onAircraftBattery(String sn, AircraftBatteryInfo battery) {
        if (battery == null) {
            return;
        }
        String value = battery.getCapacityPercent() + " % · 剩余飞行 "
                + battery.getRemainFlightTime() + " min · 返航 "
                + battery.getReturnHomePower() + " % · 降落 "
                + battery.getLandingPower() + " %";
        updateField(sn, "battery", "电池", value);
    }

    private void onAircraftAttitude(String sn, AircraftAttitude attitude) {
        if (attitude == null) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "航向 %.2f° · 俯仰 %.2f° · 横滚 %.2f°",
                attitude.getAttitudeHead(), attitude.getAttitudePitch(), attitude.getAttitudeRoll());
        updateField(sn, "attitude", "姿态", value);
    }

    private void onAircraftSpeed(String sn, AircraftSpeed speed) {
        if (speed == null) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "水平 %.2f m/s · 垂直 %.2f m/s",
                speed.getHorizontalSpeed(), speed.getVerticalSpeed());
        updateField(sn, "speed", "速度", value);
    }

    private void onAircraftMode(String sn, AircraftModeCode mode) {
        if (mode == null) {
            return;
        }
        String value = droneModeLabel(mode.getModeCode());
        updateField(sn, "mode", "飞行模式", value);
    }

    private void onAircraftWind(String sn, AircraftWindSpeed wind) {
        if (wind == null) {
            return;
        }
        String value = String.format(Locale.ROOT,
                "风速 %.2f m/s · 风向 %d°", wind.getWindSpeed(), wind.getWindDirection());
        updateField(sn, "wind", "风速", value);
    }

    private void onOnlineChange(String sn, boolean online) {
        DeviceNode node = findDevice(sn);
        if (node != null && node.online() == online) {
            return;
        }
        updateDeviceOnline(sn, online);
        String name = node == null ? sn : node.name();
        String title = online ? "设备上线" : "设备离线";
        String detail = name + " · " + sn + " · " + (online ? "在线" : "离线");
        log.info("收到设备在线状态事件：{}", detail);
        addEvent("ONLINE_CHANGE", sn, title, detail);
        refreshRequested.set(true);
    }

    private void updateDeviceOnline(String sn, boolean online) {
        synchronized (deviceLock) {
            DeviceNode node = deviceCache.get(sn);
            if (node == null) {
                return;
            }
            deviceCache.put(sn, new DeviceNode(
                    node.sn(),
                    node.name(),
                    node.nickname(),
                    node.deviceClass(),
                    node.category(),
                    node.modelKey(),
                    online,
                    node.parentSns()
            ));
        }
    }

    private void updateField(String sn, String key, String label, String value) {
        if (value == null) {
            return;
        }
        Map<String, OsdFieldState> fields =
                osdFields.computeIfAbsent(sn, ignored -> new ConcurrentHashMap<>());
        long now = System.currentTimeMillis();
        OsdFieldState previous = fields.put(key, new OsdFieldState(label, value, now));
        if (previous != null && !previous.value().equals(value)) {
            addOsdChange(sn, key, label, previous.value(), value, now);
        }
    }

    private void addOsdChange(
            String sn, String field, String label, String oldValue, String newValue, long timestamp) {
        DeviceModels.OsdChange change = new DeviceModels.OsdChange(
                changeSequence.incrementAndGet(), sn, field, label, oldValue, newValue, timestamp);
        synchronized (eventLock) {
            osdChanges.addFirst(change);
            while (osdChanges.size() > MAX_OSD_CHANGES) {
                osdChanges.removeLast();
            }
        }
    }

    private void addEvent(String type, String sn, String title, String detail) {
        DeviceModels.DeviceEvent event = new DeviceModels.DeviceEvent(
                eventSequence.incrementAndGet(),
                type,
                sn,
                title,
                detail,
                System.currentTimeMillis()
        );
        synchronized (eventLock) {
            events.addFirst(event);
            while (events.size() > MAX_EVENTS) {
                events.removeLast();
            }
        }
    }

    private List<DeviceNode> snapshotDevices() {
        synchronized (deviceLock) {
            return new ArrayList<>(deviceCache.values());
        }
    }

    private DeviceNode findDevice(String sn) {
        if (sn == null || sn.isBlank()) {
            return null;
        }
        synchronized (deviceLock) {
            return deviceCache.get(sn);
        }
    }

    private boolean isCacheEmpty() {
        synchronized (deviceLock) {
            return deviceCache.isEmpty();
        }
    }

    private static String storageText(long used, long total) {
        if (total <= 0) {
            return "已用 " + used + " / 总计 " + total;
        }
        double usedGb = used / 1024.0 / 1024.0;
        double totalGb = total / 1024.0 / 1024.0;
        double percent = used * 100.0 / total;
        return String.format(Locale.ROOT,
                "已用 %.2f / %.2f GB（%.1f%%）", usedGb, totalGb, percent);
    }

    private static String percentage(int value) {
        if (value < 0 || value > 100) {
            return "—";
        }
        return value + " %";
    }

    private static String duration(int seconds) {
        if (seconds <= 0) {
            return "0 min";
        }
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        return hours + " h " + minutes + " min";
    }

    private static String number(double value, int digits, String unit) {
        if (!Double.isFinite(value)) {
            return "—";
        }
        return String.format(Locale.ROOT, "%." + digits + "f%s", value, unit);
    }

    private static String formatTime(long epochMillis) {
        if (epochMillis <= 0) {
            return "—";
        }
        try {
            return TIME_FORMAT.format(Instant.ofEpochMilli(epochMillis));
        } catch (Throwable error) {
            return String.valueOf(epochMillis);
        }
    }

    private static String droneModeLabel(int code) {
        try {
            return droneModeLabel(DroneModeCode.fromValue(code));
        } catch (Throwable error) {
            return "模式码 " + code;
        }
    }

    private static String droneModeLabel(DroneModeCode mode) {
        if (mode == null) {
            return "—";
        }
        return switch (mode) {
            case STANDBY -> "待机";
            case TAKEOFF_PREPARATION -> "起飞准备";
            case READY_TO_TAKE_OFF -> "准备起飞";
            case MANUAL_FLIGHT -> "手动飞行";
            case AUTOMATIC_TAKEOFF -> "自动起飞";
            case ROUTE_FLIGHT -> "航线飞行";
            case PANORAMIC_PHOTO -> "全景拍照";
            case SMART_FOLLOW -> "智能跟随";
            case ADSB_AVOIDANCE -> "ADS-B 避让";
            case RETURN_HOME_AUTOMATICALLY -> "自动返航";
            case AUTOMATIC_LANDING -> "自动降落";
            case FORCED_LANDING -> "强制降落";
            case LANDING_WITH_THREE_BLADES -> "三桨叶降落";
            case UPGRADING -> "升级中";
            case NOT_CONNECTED -> "未连接";
            case APAS -> "APAS";
            case JOYSTICK -> "摇杆控制";
            case COMMAND_FLIGHT -> "指令飞行";
            case RTK_CONVERGING -> "RTK 收敛";
            case EXPLORATION_AND_SITING -> "探索选址";
            case POI -> "兴趣点环绕";
            case DEPARTURE_POINT -> "起飞点";
            case RELAY_SITING -> "中继选址";
            case UNKNOWN -> "未知";
        };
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

    private static String joinNonBlank(String... values) {
        List<String> parts = new ArrayList<>();
        for (String value : values) {
            String cleaned = trimToNull(value);
            if (cleaned != null) {
                parts.add(cleaned);
            }
        }
        return String.join(" · ", parts);
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "—" : value;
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
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static String category(String deviceClass) {
        if ("airport".equals(deviceClass) || "dock".equals(deviceClass)) {
            return CATEGORY_AIRPORT;
        }
        if ("drone".equals(deviceClass)) {
            return CATEGORY_DRONE;
        }
        if ("base_station".equals(deviceClass) || "gateway".equals(deviceClass)
                || "rc".equals(deviceClass)) {
            return CATEGORY_GATEWAY;
        }
        return "other";
    }

    @PreDestroy
    void stop() {
        shuttingDown = true;
        scheduler.shutdownNow();
        cancelEventSubscriptions();
        cancelDeviceSubscriptions();
    }

    private void cancelEventSubscriptions() {
        DeviceManageModule module = manageModule;
        if (module == null) {
            return;
        }
        Integer deviceId = deviceChangeListenId;
        if (deviceId != null) {
            try {
                module.cancelListenWorkspaceDeviceChanged(deviceId);
                log.info("已取消设备变更订阅：listenId={}", deviceId);
            } catch (Throwable error) {
                log.debug("取消设备变更订阅失败：{}", shortMessage(error));
            }
        }
        Integer topoId = topoChangeListenId;
        if (topoId != null) {
            try {
                module.cancelListenDeviceTopoChanged(topoId);
                log.info("已取消拓扑变更订阅：listenId={}", topoId);
            } catch (Throwable error) {
                log.debug("取消拓扑变更订阅失败：{}", shortMessage(error));
            }
        }
    }

    private void cancelDeviceSubscriptions() {
        for (DeviceSubscription subscription : subscriptions.values()) {
            try {
                if (CATEGORY_AIRPORT.equals(subscription.category)) {
                    cancelDockSubscription(subscription);
                } else if (CATEGORY_DRONE.equals(subscription.category)) {
                    cancelDroneSubscription(subscription);
                }
            } catch (Throwable error) {
                log.debug("取消设备 {} 订阅失败：{}", subscription.sn, shortMessage(error));
            }
        }
        subscriptions.clear();
    }

    private void cancelDockSubscription(DeviceSubscription subscription) {
        Dock dock = FlightHubSDK.getDockInstance(subscription.sn);
        if (dock == null) {
            return;
        }
        DockOsdModule osd = dock.getDockOsdModule();
        DeviceStateModule state = dock.getDeviceStateModule();
        for (Map.Entry<String, Integer> entry : subscription.ids().entrySet()) {
            int listenId = entry.getValue();
            switch (entry.getKey()) {
                case "location" -> {
                    if (osd != null) {
                        osd.cancelListenDockLocation(listenId);
                    }
                }
                case "power" -> {
                    if (osd != null) {
                        osd.cancelListenDockPowerState(listenId);
                    }
                }
                case "meteorology" -> {
                    if (osd != null) {
                        osd.cancelListenDockMeteorologicalInfo(listenId);
                    }
                }
                case "network" -> {
                    if (osd != null) {
                        osd.cancelListenDockNetworkState(listenId);
                    }
                }
                case "storage" -> {
                    if (osd != null) {
                        osd.cancelListenDockStorageState(listenId);
                    }
                }
                case "charge" -> {
                    if (osd != null) {
                        osd.cancelListenDockDroneChargeState(listenId);
                    }
                }
                case "cover" -> {
                    if (osd != null) {
                        osd.cancelListenDockCoverState(listenId);
                    }
                }
                case "mode" -> {
                    if (osd != null) {
                        osd.cancelListenDockModeCode(listenId);
                    }
                }
                case "online" -> {
                    if (state != null) {
                        state.cancelListenDockOnlineStatus(listenId);
                    }
                }
                default -> {
                }
            }
        }
    }

    private void cancelDroneSubscription(DeviceSubscription subscription) {
        Drone drone = FlightHubSDK.getDroneInstance(subscription.sn);
        if (drone == null) {
            return;
        }
        DroneOsdModule osd = drone.getDroneOsdModule();
        DeviceStateModule state = drone.getDeviceStateModule();
        for (Map.Entry<String, Integer> entry : subscription.ids().entrySet()) {
            int listenId = entry.getValue();
            switch (entry.getKey()) {
                case "location" -> {
                    if (osd != null) {
                        osd.cancelListenAircraftLocation(listenId);
                    }
                }
                case "battery" -> {
                    if (osd != null) {
                        osd.cancelListenAircraftBatteryInfo(listenId);
                    }
                }
                case "attitude" -> {
                    if (osd != null) {
                        osd.cancelListenAircraftAttitude(listenId);
                    }
                }
                case "speed" -> {
                    if (osd != null) {
                        osd.cancelListenAircraftSpeed(listenId);
                    }
                }
                case "mode" -> {
                    if (osd != null) {
                        osd.cancelListenAircraftModeCode(listenId);
                    }
                }
                case "wind" -> {
                    if (osd != null) {
                        osd.cancelListenAircraftWindSpeed(listenId);
                    }
                }
                case "online" -> {
                    if (state != null) {
                        state.cancelListenDroneOnlineStatus(listenId);
                    }
                }
                default -> {
                }
            }
        }
    }

    private static final String CATEGORY_AIRPORT = "airport";
    private static final String CATEGORY_DRONE = "drone";
    private static final String CATEGORY_GATEWAY = "gateway";

    private record DeviceNode(
            String sn,
            String name,
            String nickname,
            String deviceClass,
            String category,
            String modelKey,
            boolean online,
            List<String> parentSns
    ) {
    }

    private record OsdFieldState(
            String label,
            String value,
            long updatedAt
    ) {
    }

    private static final class NodeBuilder {
        private final DeviceNode node;
        private final List<NodeBuilder> children = new ArrayList<>();

        private NodeBuilder(DeviceNode node) {
            this.node = node;
        }
    }

    private static final class DeviceSubscription {
        private final String sn;
        private final String category;
        private final Map<String, Integer> listenIds = new ConcurrentHashMap<>();
        private volatile long lastAttempt;

        private DeviceSubscription(String sn, String category) {
            this.sn = sn;
            this.category = category;
        }

        private boolean has(String key) {
            return listenIds.containsKey(key);
        }

        private void put(String key, int listenId) {
            listenIds.put(key, listenId);
        }

        private Map<String, Integer> ids() {
            return new LinkedHashMap<>(listenIds);
        }

        private boolean attemptDue(long now) {
            if (now - lastAttempt < SUBSCRIBE_RETRY_MILLIS) {
                return false;
            }
            lastAttempt = now;
            return true;
        }

        private boolean complete() {
            int expected = CATEGORY_AIRPORT.equals(category) ? DOCK_OSD_ORDER.size() + 1
                    : DRONE_OSD_ORDER.size() + 1;
            return listenIds.size() >= expected;
        }
    }
}
