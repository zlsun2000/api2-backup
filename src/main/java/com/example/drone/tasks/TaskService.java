package com.example.drone.tasks;

import com.dji.flighthubsdk.FlightHubSDK;
import com.dji.flighthubsdk.bean.CreateTaskReq;
import com.dji.flighthubsdk.bean.CreateTaskResp;
import com.dji.flighthubsdk.bean.Device;
import com.dji.flighthubsdk.bean.DeviceTopo;
import com.dji.flighthubsdk.bean.FlightHubError;
import com.dji.flighthubsdk.bean.FlightTaskListParams;
import com.dji.flighthubsdk.bean.FlightTaskListResult;
import com.dji.flighthubsdk.bean.PaginationInfo;
import com.dji.flighthubsdk.bean.TaskDetail;
import com.dji.flighthubsdk.bean.WaylineTaskData;
import com.dji.flighthubsdk.bean.WaylineTaskEvent;
import com.dji.flighthubsdk.core.DeviceManageModule;
import com.dji.flighthubsdk.core.Drone;
import com.dji.flighthubsdk.core.FlightTaskControlModule;
import com.dji.flighthubsdk.core.FlightTaskModule;
import com.dji.flighthubsdk.core.Workspace;
import com.example.drone.dashboard.DashboardService;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 航线任务模块：工作空间级任务编排 + 飞机级实时暂停/恢复。
 *
 * <p>立即任务（{@code taskType=1}）创建后由底座自动下发执行，没有独立的执行接口；
 * 暂停/恢复必须走 {@link FlightTaskControlModule}，不能调用
 * {@code FlightTaskModule.updateFlightTaskStatus}。</p>
 */
@Service
@DependsOn("dashboardService")
public class TaskService {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);

    private static final long QUERY_TIMEOUT_SECONDS = 20;
    private static final int MAX_EVENTS_PER_TASK = 200;
    private static final long DEVICE_SN_CACHE_MILLIS = 60_000;
    private static final String DEFAULT_DOCK_SN = "PFVL9YICNIJGOR";
    private static final String DEFAULT_DRONE_SN = "PFHSQC5144CS57B1O4N7";
    private static final DateTimeFormatter NAME_FORMAT =
            DateTimeFormatter.ofPattern("MMdd-HHmmss").withZone(ZoneId.systemDefault());

    private final DashboardService dashboardService;
    private final TaskRuntimeTracker runtimeTracker;
    private final Map<String, Integer> eventListenIds = new ConcurrentHashMap<>();
    private final Map<String, Deque<TaskModels.TaskEventView>> taskEvents = new ConcurrentHashMap<>();
    /** 最近一次观测到的任务状态，用于在 SDK 不推送事件时补齐状态轨迹。 */
    private final Map<String, Integer> lastKnownStatus = new ConcurrentHashMap<>();
    private final AtomicLong localEventSeq = new AtomicLong();
    private volatile List<String> cachedDeviceSns = List.of();
    private volatile long cachedDeviceSnsAt;

    public TaskService(DashboardService dashboardService, TaskRuntimeTracker runtimeTracker) {
        this.dashboardService = dashboardService;
        this.runtimeTracker = runtimeTracker;
    }

    @PreDestroy
    void shutdown() {
        for (Map.Entry<String, Integer> entry : eventListenIds.entrySet()) {
            Drone drone = FlightHubSDK.getDroneInstance(entry.getKey());
            if (drone == null) {
                continue;
            }
            FlightTaskControlModule control = drone.getFlightTaskControlModule();
            if (control != null && entry.getValue() >= 0) {
                try {
                    control.cancelListenWaylineTaskEvent(entry.getValue());
                } catch (Exception ignored) {
                    // 关闭阶段尽力释放
                }
            }
        }
        eventListenIds.clear();
    }

    public TaskModels.TaskListResponse list(
            int page,
            int pageSize,
            List<Integer> statuses,
            List<String> snFilter
    ) {
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(100, Math.max(1, pageSize));
        FlightTaskModule module = taskModule();

        FlightTaskListParams params = new FlightTaskListParams();
        params.setPage(safePage);
        params.setPageSize(safePageSize);
        if (statuses != null && !statuses.isEmpty()) {
            params.setStatus(List.copyOf(statuses));
        }
        // 底座的任务列表接口在未指定 sn 时返回空列表，默认按当前拓扑中的设备查询。
        List<String> sns = snFilter == null || snFilter.isEmpty()
                ? resolveTaskDeviceSns()
                : snFilter.stream().map(TaskService::trimToNull).filter(sn -> sn != null).toList();
        if (!sns.isEmpty()) {
            params.setSn(sns);
        }

        CompletableFuture<FlightTaskListResult> future = new CompletableFuture<>();
        module.getFlightTaskList(params, (error, result) -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
                return;
            }
            if (result == null) {
                future.completeExceptionally(new IllegalStateException("SDK 返回空任务列表"));
                return;
            }
            future.complete(result);
        });

        FlightTaskListResult result = await(future, "查询任务列表");
        List<TaskDetail> details = result.getList() == null ? List.of() : result.getList();
        List<TaskModels.TaskView> items = new ArrayList<>();
        for (TaskDetail detail : details) {
            if (detail == null) {
                continue;
            }
            ensureEventSubscription(detail.getSn());
            items.add(toView(detail));
        }
        PaginationInfo pagination = result.getPagination();
        TaskModels.Pagination pageInfo = pagination == null
                ? new TaskModels.Pagination(safePage, safePageSize, items.size())
                : new TaskModels.Pagination(
                        pagination.getPage(),
                        pagination.getPageSize(),
                        pagination.getTotal()
                );
        return new TaskModels.TaskListResponse(
                Instant.now().toString(),
                true,
                "任务数据来自 FlightHub SDK",
                pageInfo,
                items
        );
    }

    public TaskModels.TaskDetailResponse detail(String taskId) {
        TaskDetail detail = fetchDetail(taskId);
        ensureEventSubscription(detail.getSn());
        return new TaskModels.TaskDetailResponse(
                Instant.now().toString(),
                true,
                "任务详情来自 FlightHub SDK",
                toView(detail)
        );
    }

    /**
     * 任务实时数据：合并后的进度、飞机当前位置、已飞轨迹与规划航点。
     */
    public TaskModels.TaskLiveResponse live(String taskId) {
        TaskDetail detail = fetchDetail(taskId);
        ensureEventSubscription(detail.getSn());
        // 阻塞拉取一次在飞快照（带 2 秒缓存），保证实时接口返回权威进度。
        runtimeTracker.activeSnapshot(detail.getSn());
        TaskModels.TaskView view = toView(detail);
        TaskRuntimeTracker.LiveProgress progress = runtimeTracker.liveProgress(detail);
        if (progress == null) {
            progress = runtimeTracker.estimateProgress(detail);
        }
        boolean realtime = progress != null && progress.source().startsWith("inflight");
        String liveSource = progress == null ? "task" : progress.source();
        if ("estimate".equals(liveSource) && runtimeTracker.estimateOverrun(detail)) {
            liveSource = "estimate-overrun";
        }

        TaskModels.LiveProgressView liveView;
        if (progress != null) {
            liveView = new TaskModels.LiveProgressView(
                    realtime,
                    liveSource,
                    (int) Math.round(view.progress() * 100),
                    view.currentWaypointIndex(),
                    view.totalWaypoints(),
                    detail.getStatus(),
                    statusLabel(detail.getStatus()),
                    detail.getWaylineDuration(),
                    progress.inFlightWaylineId(),
                    progress.taskName(),
                    view.liveUpdatedAt()
            );
        } else {
            liveView = new TaskModels.LiveProgressView(
                    false,
                    "task",
                    (int) Math.round(view.progress() * 100),
                    view.currentWaypointIndex(),
                    view.totalWaypoints(),
                    detail.getStatus(),
                    statusLabel(detail.getStatus()),
                    detail.getWaylineDuration(),
                    null,
                    detail.getName(),
                    detail.getUpdatedAt()
            );
        }

        DashboardService.LatestPosition position = runtimeTracker.position(detail.getSn());
        TaskModels.TaskPositionView positionView = position == null
                ? new TaskModels.TaskPositionView(false, 0, 0, null, null, null, null)
                : new TaskModels.TaskPositionView(
                        true,
                        position.latitude(),
                        position.longitude(),
                        position.height(),
                        position.heading(),
                        position.source(),
                        Instant.ofEpochMilli(position.updatedAt()).toString()
                );

        List<TaskModels.TrackPointView> track = runtimeTracker.track(taskId).stream()
                .map(point -> new TaskModels.TrackPointView(
                        point.timestamp(),
                        point.latitude(),
                        point.longitude(),
                        point.height()
                ))
                .toList();
        List<TaskModels.WaylinePointView> planned = runtimeTracker
                .waylinePoints(detail.getWaylineUuid())
                .stream()
                .map(point -> new TaskModels.WaylinePointView(
                        point.index(),
                        point.latitude(),
                        point.longitude(),
                        point.height()
                ))
                .toList();

        String message;
        if (progress == null) {
            message = "在飞航线暂无进度推送，展示任务详情中的进度";
        } else if ("estimate".equals(progress.source())) {
            message = "底座暂未上报执行进度，百分比按计划时长估算；飞机位置与航迹为实时 OSD 数据";
            if (runtimeTracker.estimateOverrun(detail)) {
                message += "。已超出计划时长，估算进度封顶在 99%，等待底座回传任务结束状态";
            }
        } else {
            message = "实时进度来自在飞航线模块";
        }
        if (!track.isEmpty()) {
            message += "；已飞轨迹 " + track.size() + " 个点";
        }
        if (!planned.isEmpty()) {
            message += "；规划航点 " + planned.size() + " 个";
        }
        return new TaskModels.TaskLiveResponse(
                Instant.now().toString(),
                taskId,
                true,
                message,
                view,
                liveView,
                positionView,
                track,
                planned
        );
    }

    public TaskModels.TaskActionResponse create(TaskModels.CreateTaskRequest request) {
        if (request == null || request.waylineId() == null || request.waylineId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择要执行的航线");
        }
        FlightTaskModule module = taskModule();

        String droneSn = trimToNull(request.droneSn());
        String dockSn = trimToNull(request.dockSn());
        if (dockSn == null) {
            dockSn = resolveDockSn(droneSn);
        }
        if (droneSn == null) {
            droneSn = resolveDroneSn(dockSn);
        }
        if (droneSn == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未找到可执行的飞机");
        }

        String name = trimToNull(request.name());
        if (name == null) {
            name = "立即任务-" + NAME_FORMAT.format(Instant.now());
        }

        CreateTaskReq req = new CreateTaskReq();
        req.setName(name);
        req.setSn(droneSn);
        req.setLandingDockSn(dockSn);
        req.setTaskType(request.taskType() == null ? 1 : request.taskType());
        req.setDeviceType(1);
        req.setWaylineUuid(request.waylineId().trim());
        req.setTimeZone("Asia/Shanghai");
        req.setOutOfControlActionInFlight(
                request.outOfControlAction() == null ? 1 : request.outOfControlAction());
        req.setRthAltitude(request.rthAltitude() == null ? 100 : request.rthAltitude());
        req.setMinBatteryCapacity(
                request.minBatteryCapacity() == null ? 20 : request.minBatteryCapacity());
        req.setRthMode(0);
        req.setWaylinePrecisionType(0);
        req.setBreakPointResume(false);

        CompletableFuture<CreateTaskResp> future = new CompletableFuture<>();
        module.createFlightTask(req, (error, result) -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
                return;
            }
            if (result == null || result.getUuid() == null || result.getUuid().isBlank()) {
                future.completeExceptionally(new IllegalStateException("SDK 未返回任务 ID"));
                return;
            }
            future.complete(result);
        });

        CreateTaskResp created = await(future, "创建航线任务");
        ensureEventSubscription(droneSn);
        String message = "立即任务已创建，底座将自动下发执行";
        if (created.getWaylineValidityCheckCodes() != null
                && !created.getWaylineValidityCheckCodes().isEmpty()) {
            message += "；航线校验码 " + created.getWaylineValidityCheckCodes();
        }

        TaskModels.TaskView view = new TaskModels.TaskView(
                created.getUuid(),
                name,
                req.getTaskType(),
                taskTypeLabel(req.getTaskType()),
                0,
                statusLabel(0),
                droneSn,
                dockSn,
                req.getWaylineUuid(),
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                0,
                0,
                0,
                req.getRthMode(),
                req.getRthAltitude(),
                req.getMinBatteryCapacity(),
                false,
                false,
                false,
                null,
                null
        );
        log.info("创建立即任务成功：task={}，drone={}，dock={}，wayline={}",
                created.getUuid(), droneSn, dockSn, req.getWaylineUuid());
        lastKnownStatus.put(created.getUuid(), 0);
        addEvent(created.getUuid(), droneSn, "create", 0, System.currentTimeMillis());
        return new TaskModels.TaskActionResponse(
                Instant.now().toString(),
                true,
                message,
                view
        );
    }

    public TaskModels.TaskActionResponse pause(String taskId) {
        TaskDetail detail = fetchDetail(taskId);
        String droneSn = detail.getSn();
        Drone drone = droneSn == null ? null : FlightHubSDK.getDroneInstance(droneSn);
        if (drone == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "未找到任务对应飞机 " + droneSn + "，无法暂停"
            );
        }
        FlightTaskControlModule control = drone.getFlightTaskControlModule();
        if (control == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前飞机不支持任务控制");
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        control.pause(error -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
            } else {
                future.complete(null);
            }
        });
        await(future, "暂停航线任务");
        ensureEventSubscription(droneSn);
        recordAction(detail, "pause");
        return actionResponse(taskId, "暂停指令已下发");
    }

    public TaskModels.TaskActionResponse resume(String taskId) {
        TaskDetail detail = fetchDetail(taskId);
        String droneSn = detail.getSn();
        Drone drone = droneSn == null ? null : FlightHubSDK.getDroneInstance(droneSn);
        if (drone == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "未找到任务对应飞机 " + droneSn + "，无法恢复"
            );
        }
        FlightTaskControlModule control = drone.getFlightTaskControlModule();
        if (control == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前飞机不支持任务控制");
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        control.resume(error -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
            } else {
                future.complete(null);
            }
        });
        await(future, "恢复航线任务");
        ensureEventSubscription(droneSn);
        recordAction(detail, "resume");
        return actionResponse(taskId, "恢复指令已下发");
    }

    public TaskModels.TaskEventsResponse events(String taskId) {
        Deque<TaskModels.TaskEventView> events = taskEvents.get(taskId);
        List<TaskModels.TaskEventView> snapshot;
        if (events == null) {
            snapshot = List.of();
        } else {
            synchronized (events) {
                snapshot = new ArrayList<>(events);
            }
        }
        return new TaskModels.TaskEventsResponse(
                Instant.now().toString(),
                taskId,
                snapshot
        );
    }

    private TaskModels.TaskActionResponse actionResponse(String taskId, String message) {
        TaskModels.TaskView view;
        try {
            view = toView(fetchDetail(taskId));
        } catch (RuntimeException error) {
            log.warn("{}后刷新任务详情失败：{}", message, error.getMessage());
            view = null;
        }
        return new TaskModels.TaskActionResponse(
                Instant.now().toString(),
                true,
                message,
                view
        );
    }

    private TaskDetail fetchDetail(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务 ID 不能为空");
        }
        FlightTaskModule module = taskModule();
        CompletableFuture<TaskDetail> future = new CompletableFuture<>();
        module.getFlightTaskDetail(taskId, (error, result) -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
                return;
            }
            if (result == null) {
                future.completeExceptionally(new IllegalStateException("SDK 返回空任务详情"));
                return;
            }
            future.complete(result);
        });
        return await(future, "查询任务详情");
    }

    private void ensureEventSubscription(String droneSn) {
        runtimeTracker.ensureSubscribed(droneSn);
        runtimeTracker.maybeRefreshActive(droneSn);
        if (droneSn == null || droneSn.isBlank() || eventListenIds.containsKey(droneSn)) {
            return;
        }
        Drone drone = FlightHubSDK.getDroneInstance(droneSn);
        if (drone == null) {
            return;
        }
        FlightTaskControlModule control = drone.getFlightTaskControlModule();
        if (control == null) {
            return;
        }
        int listenId = control.listenWaylineTaskEvent(this::onWaylineTaskEvent);
        if (listenId >= 0) {
            eventListenIds.put(droneSn, listenId);
            log.info("已订阅飞机 {} 的航线任务事件，listenId={}", droneSn, listenId);
        } else {
            log.warn("订阅飞机 {} 的航线任务事件失败，listenId={}", droneSn, listenId);
        }
    }

    private void onWaylineTaskEvent(WaylineTaskEvent event) {
        if (event == null || event.getUuid() == null) {
            return;
        }
        WaylineTaskData data = event.getTaskData();
        int status = data == null ? -1 : data.getStatus();
        TaskModels.TaskEventView view = new TaskModels.TaskEventView(
                event.getEventId(),
                event.getAction(),
                event.getUuid(),
                data == null ? null : data.getSn(),
                status,
                status < 0 ? "未知" : statusLabel(status),
                event.getTimestamp() > 0 ? event.getTimestamp() : System.currentTimeMillis()
        );
        Deque<TaskModels.TaskEventView> events =
                taskEvents.computeIfAbsent(event.getUuid(), key -> new ArrayDeque<>());
        synchronized (events) {
            events.addLast(view);
            while (events.size() > MAX_EVENTS_PER_TASK) {
                events.removeFirst();
            }
        }
        if (status >= 0) {
            // SDK 已推送该状态，轮询补记时不再重复写入。
            lastKnownStatus.put(event.getUuid(), status);
        }
        log.info("航线任务事件：task={}，action={}，status={}",
                event.getUuid(), event.getAction(), status);
    }

    private void recordAction(TaskDetail detail, String action) {
        if (detail == null || detail.getUuid() == null) {
            return;
        }
        addEvent(detail.getUuid(), detail.getSn(), action, detail.getStatus(),
                System.currentTimeMillis());
    }

    /**
     * 底座对立即任务不一定推送航线任务事件，详情/列表轮询时记录状态变化补齐轨迹。
     */
    private void trackStatus(TaskDetail detail) {
        String taskId = detail.getUuid();
        if (taskId == null) {
            return;
        }
        int status = detail.getStatus();
        Integer previous = lastKnownStatus.put(taskId, status);
        if (previous == null || previous != status) {
            addEvent(taskId, detail.getSn(), "status", status, System.currentTimeMillis());
        }
    }

    private void addEvent(String taskId, String deviceSn, String action, int status, long timestamp) {
        TaskModels.TaskEventView view = new TaskModels.TaskEventView(
                "local-" + localEventSeq.incrementAndGet(),
                action,
                taskId,
                deviceSn,
                status,
                statusLabel(status),
                timestamp
        );
        Deque<TaskModels.TaskEventView> events =
                taskEvents.computeIfAbsent(taskId, key -> new ArrayDeque<>());
        synchronized (events) {
            events.addLast(view);
            while (events.size() > MAX_EVENTS_PER_TASK) {
                events.removeFirst();
            }
        }
    }

    private String resolveDockSn(String droneSn) {
        if (droneSn != null) {
            String parent = findParentDockSn(droneSn);
            if (parent != null) {
                return parent;
            }
        }
        return DEFAULT_DOCK_SN;
    }

    private String resolveDroneSn(String dockSn) {
        if (dockSn != null) {
            String child = findDroneChildSn(dockSn);
            if (child != null) {
                return child;
            }
        }
        return DEFAULT_DRONE_SN;
    }

    private String findParentDockSn(String droneSn) {
        for (DeviceTopo topo : fetchTopologies()) {
            Device parent = topo.getDevice();
            if (topo.getSubDevices() == null || parent == null) {
                continue;
            }
            for (Device sub : topo.getSubDevices()) {
                if (sub != null && droneSn.equals(trimToNull(sub.getDeviceSn()))) {
                    return trimToNull(parent.getDeviceSn());
                }
            }
        }
        return null;
    }

    private String findDroneChildSn(String dockSn) {
        for (DeviceTopo topo : fetchTopologies()) {
            Device parent = topo.getDevice();
            if (parent == null || !dockSn.equals(trimToNull(parent.getDeviceSn()))
                    || topo.getSubDevices() == null) {
                continue;
            }
            for (Device sub : topo.getSubDevices()) {
                if (sub == null) {
                    continue;
                }
                String deviceClass = trimToNull(sub.getDeviceClass());
                if (deviceClass != null && deviceClass.toLowerCase().contains("drone")) {
                    return trimToNull(sub.getDeviceSn());
                }
            }
            if (!topo.getSubDevices().isEmpty() && topo.getSubDevices().get(0) != null) {
                return trimToNull(topo.getSubDevices().get(0).getDeviceSn());
            }
        }
        return null;
    }

    private List<DeviceTopo> fetchTopologies() {
        Workspace workspace = dashboardService.workspace();
        if (workspace == null) {
            return List.of();
        }
        DeviceManageModule module = workspace.getDeviceManageModule();
        if (module == null) {
            return List.of();
        }
        try {
            CompletableFuture<List<DeviceTopo>> future = new CompletableFuture<>();
            module.getDeviceList((devices, error) -> {
                if (error != null && !error.isSuccess()) {
                    future.completeExceptionally(new IllegalStateException(describe(error)));
                } else if (devices == null) {
                    future.complete(List.of());
                } else {
                    future.complete(devices);
                }
            });
            return future.get(8, TimeUnit.SECONDS);
        } catch (Exception error) {
            log.debug("读取设备拓扑失败：{}", error.getMessage());
            return List.of();
        }
    }

    private FlightTaskModule taskModule() {
        Workspace workspace = dashboardService.workspace();
        if (workspace == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "FlightHub SDK 尚未就绪：" + dashboardService.sdkMessage()
            );
        }
        FlightTaskModule module = workspace.getFlightTaskModule();
        if (module == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "当前底座未提供航线任务模块"
            );
        }
        return module;
    }

    private List<String> resolveTaskDeviceSns() {
        long now = System.currentTimeMillis();
        List<String> cached = cachedDeviceSns;
        if (!cached.isEmpty() && now - cachedDeviceSnsAt < DEVICE_SN_CACHE_MILLIS) {
            return cached;
        }
        Set<String> sns = new LinkedHashSet<>();
        for (DeviceTopo topo : fetchTopologies()) {
            if (topo == null) {
                continue;
            }
            Device parent = topo.getDevice();
            if (parent != null) {
                addSn(sns, parent.getDeviceSn());
            }
            if (topo.getSubDevices() != null) {
                for (Device sub : topo.getSubDevices()) {
                    if (sub != null) {
                        addSn(sns, sub.getDeviceSn());
                    }
                }
            }
        }
        List<String> resolved = new ArrayList<>(sns);
        if (resolved.isEmpty()) {
            resolved = List.of(DEFAULT_DOCK_SN, DEFAULT_DRONE_SN);
        }
        cachedDeviceSns = List.copyOf(resolved);
        cachedDeviceSnsAt = now;
        return cachedDeviceSns;
    }

    private static void addSn(Set<String> sns, String sn) {
        String value = trimToNull(sn);
        if (value != null) {
            sns.add(value);
        }
    }

    private TaskModels.TaskView toView(TaskDetail detail) {
        trackStatus(detail);
        int status = detail.getStatus();
        int total = detail.getTotalWaypoints();
        int current = detail.getCurrentWaypointIndex();
        // 立即任务的 TaskDetail 不返回进度，合并在飞模块推送的实时百分比与航点序号；
        // 底座完全不上报进度时退化为按计划时长估算。
        TaskRuntimeTracker.LiveProgress live = runtimeTracker.liveProgress(detail);
        if (live == null && status != 5) {
            live = runtimeTracker.estimateProgress(detail);
        }
        String liveAt = null;
        String progressSource = live == null ? null : live.source();
        if ("estimate".equals(progressSource) && runtimeTracker.estimateOverrun(detail)) {
            // 已超出计划时长仍未回传结束状态，列表徽标需要提示“估算·超时”。
            progressSource = "estimate-overrun";
        }
        double progress;
        if (status == 5) {
            progress = 1;
        } else if (live != null) {
            int liveWaypoint = Math.max(current, live.waypointIndex());
            double byPercent = Math.max(0, Math.min(100, live.percent())) / 100.0;
            double byWaypoint = total > 0 ? liveWaypoint / (double) total : 0;
            progress = Math.max(byPercent, byWaypoint);
            current = liveWaypoint;
            liveAt = Instant.ofEpochMilli(live.updatedAt()).toString();
        } else if (total > 0) {
            progress = Math.max(0, Math.min(1, current / (double) total));
        } else {
            progress = 0;
        }
        return new TaskModels.TaskView(
                detail.getUuid(),
                detail.getName(),
                detail.getTaskType(),
                taskTypeLabel(detail.getTaskType()),
                status,
                statusLabel(status),
                detail.getSn(),
                detail.getLandingDockSn(),
                detail.getWaylineUuid(),
                detail.getBeginAt(),
                detail.getEndAt(),
                detail.getRunAt(),
                detail.getCompletedAt(),
                detail.getCreatedAt(),
                detail.getUpdatedAt(),
                current,
                total,
                progress,
                detail.getWaylineDuration(),
                detail.getRthMode(),
                detail.getRthAltitude(),
                detail.getMinBatteryCapacity(),
                detail.isBreakPointResume(),
                // 底座在执行中就会生成飞行轨迹记录，不必等到终态才允许回放。
                status == 2 || status == 3 || status == 4 || status == 5
                        || status == 6 || status == 7 || status == 8,
                live != null,
                progressSource,
                liveAt
        );
    }

    private <T> T await(CompletableFuture<T> future, String action) {
        try {
            return future.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            log.warn("{}超时", action);
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, action + "超时");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, action + "被中断");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            log.warn("{}失败：{}", action, cause.getMessage());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    action + "失败：" + cause.getMessage()
            );
        }
    }

    private boolean isFailure(FlightHubError error) {
        return error != null && !error.isSuccess();
    }

    private String describe(FlightHubError error) {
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

    public static String statusLabel(int status) {
        return switch (status) {
            case 0 -> "待开始";
            case 1 -> "启动失败";
            case 2 -> "执行中";
            case 3 -> "已暂停";
            case 4 -> "已终止";
            case 5 -> "成功";
            case 6 -> "挂起";
            case 7 -> "超时";
            case 8 -> "部分执行";
            case 9 -> "准备中";
            case 10 -> "起飞排队中";
            default -> "状态 " + status;
        };
    }

    public static String taskTypeLabel(int taskType) {
        return switch (taskType) {
            case 0 -> "定时任务";
            case 1 -> "立即任务";
            default -> "任务类型 " + taskType;
        };
    }
}
