package com.example.drone.tasks;

import com.dji.flighthubsdk.FlightHubSDK;
import com.dji.flighthubsdk.bean.ActiveInFlightWaylineTaskInfo;
import com.dji.flighthubsdk.bean.FlightHubError;
import com.dji.flighthubsdk.bean.FlightTrackInfo;
import com.dji.flighthubsdk.bean.FlightTrackPoint;
import com.dji.flighthubsdk.bean.GetFlightTaskTrackParams;
import com.dji.flighthubsdk.bean.GetFlightTaskTrackResults;
import com.dji.flighthubsdk.bean.GetWaylineDetailResult;
import com.dji.flighthubsdk.bean.InFlightWaylineProgress;
import com.dji.flighthubsdk.bean.InFlightWaylineTaskDetail;
import com.dji.flighthubsdk.bean.TaskDetail;
import com.dji.flighthubsdk.core.Drone;
import com.dji.flighthubsdk.core.FlightTaskModule;
import com.dji.flighthubsdk.core.InFlightWaylineModule;
import com.dji.flighthubsdk.core.WaylineManageModule;
import com.dji.flighthubsdk.core.Workspace;
import com.example.drone.dashboard.DashboardService;
import jakarta.annotation.PreDestroy;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

/**
 * 任务运行时数据：在飞进度、飞机位置、已飞轨迹与规划航点。
 *
 * <p>任务列表/详情接口的 {@code TaskDetail} 对立即任务只返回 0/0 的航点进度，
 * 因此这里额外订阅 {@link InFlightWaylineModule#listenInFlightWaylineProgress}，
 * 并节流调用 {@link InFlightWaylineModule#getActiveInFlightWaylineTask} 获取权威快照。
 * 所有缓存都对调用方只读，避免每次轮询都打满 SDK。</p>
 */
@Service
@DependsOn("dashboardService")
public class TaskRuntimeTracker {

    private static final Logger log = LoggerFactory.getLogger(TaskRuntimeTracker.class);

    private static final long ACTIVE_TTL_MILLIS = 2_000;
    private static final long PROGRESS_FRESH_MILLIS = 10 * 60_000;
    private static final long TRACK_TTL_MILLIS = 3_000;
    private static final long WAYLINE_TTL_MILLIS = 10 * 60_000;
    private static final long WAYLINE_FAILURE_TTL_MILLIS = 30_000;
    private static final long QUERY_TIMEOUT_SECONDS = 8;
    private static final int MAX_TRACK_POINTS = 600;
    private static final int MAX_WAYLINE_POINTS = 500;
    private static final Pattern COORDINATE_BLOCK =
            Pattern.compile("<coordinates>\\s*(.*?)\\s*</coordinates>", Pattern.DOTALL);

    private final DashboardService dashboardService;
    private final ExecutorService activeExecutor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "task-active-refresh");
        thread.setDaemon(true);
        return thread;
    });
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final Map<String, Integer> progressListenIds = new ConcurrentHashMap<>();
    private final Map<String, LiveProgress> progressByWaylineId = new ConcurrentHashMap<>();
    private final Map<String, LiveProgress> progressByDrone = new ConcurrentHashMap<>();
    private final Map<String, ActiveSnapshot> activeByDrone = new ConcurrentHashMap<>();
    private final Map<String, Long> activeAttemptAt = new ConcurrentHashMap<>();
    private final Set<String> activeFetching = ConcurrentHashMap.newKeySet();
    private final Set<String> loggedFlights = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> estimateAnchors = new ConcurrentHashMap<>();
    private final Map<String, TrackSnapshot> trackCache = new ConcurrentHashMap<>();
    private final Map<String, WaylineSnapshot> waylineCache = new ConcurrentHashMap<>();
    private final Map<String, Object> waylineLocks = new ConcurrentHashMap<>();

    public TaskRuntimeTracker(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @PreDestroy
    void shutdown() {
        activeExecutor.shutdownNow();
        for (Map.Entry<String, Integer> entry : progressListenIds.entrySet()) {
            Drone drone = FlightHubSDK.getDroneInstance(entry.getKey());
            if (drone == null) {
                continue;
            }
            InFlightWaylineModule module = drone.getInFlightWaylineModule();
            if (module != null && entry.getValue() >= 0) {
                try {
                    module.cancelListenInFlightWaylineProgress(entry.getValue());
                } catch (Exception ignored) {
                    // 关闭阶段尽力释放
                }
            }
        }
        progressListenIds.clear();
    }

    /** 订阅飞机在飞航线的实时进度，重复调用安全。 */
    public void ensureSubscribed(String droneSn) {
        if (droneSn == null || droneSn.isBlank() || progressListenIds.containsKey(droneSn)) {
            return;
        }
        Drone drone = FlightHubSDK.getDroneInstance(droneSn);
        if (drone == null) {
            return;
        }
        InFlightWaylineModule module = drone.getInFlightWaylineModule();
        if (module == null) {
            log.warn("飞机 {} 不支持在飞航线模块，无法订阅实时进度", droneSn);
            return;
        }
        int listenId = module.listenInFlightWaylineProgress(this::onProgress);
        if (listenId >= 0) {
            progressListenIds.put(droneSn, listenId);
            log.info("已订阅飞机 {} 的在飞航点进度，listenId={}", droneSn, listenId);
        } else {
            log.warn("订阅飞机 {} 的在飞航点进度失败，listenId={}", droneSn, listenId);
        }
    }

    /**
     * 后台刷新飞机的在飞任务快照（节流 2 秒），供任务列表轮询时调用，不阻塞请求线程。
     */
    public void maybeRefreshActive(String droneSn) {
        if (droneSn == null || droneSn.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        Long last = activeAttemptAt.get(droneSn);
        if (last != null && now - last < ACTIVE_TTL_MILLIS) {
            return;
        }
        if (!activeFetching.add(droneSn)) {
            return;
        }
        activeAttemptAt.put(droneSn, now);
        activeExecutor.execute(() -> {
            try {
                fetchActive(droneSn);
            } finally {
                activeFetching.remove(droneSn);
            }
        });
    }

    /**
     * 阻塞获取在飞任务快照（带 2 秒缓存），仅用于实时接口，避免 4 秒轮询打满 SDK。
     */
    public ActiveSnapshot activeSnapshot(String droneSn) {
        if (droneSn == null || droneSn.isBlank()) {
            return null;
        }
        ActiveSnapshot cached = activeByDrone.get(droneSn);
        long now = System.currentTimeMillis();
        if (cached != null && now - cached.fetchedAt() < ACTIVE_TTL_MILLIS) {
            return cached;
        }
        Long last = activeAttemptAt.get(droneSn);
        if (last == null || now - last >= ACTIVE_TTL_MILLIS) {
            activeAttemptAt.put(droneSn, now);
            ActiveSnapshot fetched = fetchActive(droneSn);
            if (fetched != null) {
                return fetched;
            }
        }
        return cached;
    }

    /**
     * 匹配任务对应的在飞进度。只读缓存，不做网络请求，可安全用于列表映射。
     */
    public LiveProgress liveProgress(TaskDetail detail) {
        if (detail == null || !isLiveStatus(detail.getStatus())) {
            return null;
        }
        LiveProgress exact = progressByWaylineId.get(detail.getUuid());
        if (isFresh(exact)) {
            return exact;
        }

        ActiveSnapshot active = activeByDrone.get(detail.getSn());
        if (active != null && isFresh(active.fetchedAt()) && matches(active, detail)) {
            return active.toProgress();
        }

        LiveProgress byDrone = progressByDrone.get(detail.getSn());
        if (isFresh(byDrone) && sameText(byDrone.taskName(), detail.getName())) {
            return byDrone;
        }
        return null;
    }

    /**
     * 底座未上报执行进度时的估算：按任务计划时长与开始时间推进，最高 99%。
     *
     * <p>部分演示底座只更新任务状态，不返回 {@code currentWaypointIndex} / 在飞进度，
     * 此时仍需要让任务页展示随执行时间推进的进度。该进度会以 {@code estimate}
     * 来源标记，前端展示为“估算”，与真实在飞进度区分。</p>
     */
    public LiveProgress estimateProgress(TaskDetail detail) {
        if (detail == null) {
            return null;
        }
        int status = detail.getStatus();
        if (status != 2 && status != 9 && status != 10) {
            return null;
        }
        double duration = detail.getWaylineDuration();
        if (duration <= 0) {
            duration = windowSeconds(detail);
        }
        if (duration <= 0) {
            return null;
        }
        long now = System.currentTimeMillis();
        long start = parseEpoch(detail.getRunAt());
        if (start <= 0) {
            start = parseEpoch(detail.getBeginAt());
        }
        if (start <= 0) {
            start = estimateAnchors.computeIfAbsent(detail.getUuid(), key -> now);
        }
        double elapsed = Math.max(0, (now - start) / 1000.0);
        double fraction = Math.min(0.99, elapsed / duration);
        int total = detail.getTotalWaypoints();
        int waypoint = total > 0
                ? Math.min(total - 1, (int) Math.floor(fraction * total))
                : 0;
        return new LiveProgress(
                "estimate",
                null,
                detail.getName(),
                detail.getSn(),
                (int) Math.round(fraction * 100),
                Math.max(0, waypoint),
                status,
                duration,
                0,
                now
        );
    }

    /**
     * 估算进度是否已超出任务计划时长。演示底座可能一直停留在执行中而不回传结束
     * 状态，此时前端需要明确提示“进度已封顶，等待底座结束任务”。
     */
    public boolean estimateOverrun(TaskDetail detail) {
        if (detail == null) {
            return false;
        }
        double duration = detail.getWaylineDuration();
        if (duration <= 0) {
            duration = windowSeconds(detail);
        }
        if (duration <= 0) {
            return false;
        }
        long start = parseEpoch(detail.getRunAt());
        if (start <= 0) {
            start = parseEpoch(detail.getBeginAt());
        }
        if (start <= 0) {
            return false;
        }
        return (System.currentTimeMillis() - start) / 1000.0 > duration;
    }

    public DashboardService.LatestPosition position(String droneSn) {
        return dashboardService.latestPosition(droneSn);
    }

    /** 任务已飞轨迹（按时间升序、降采样），3 秒缓存。 */
    public List<TrackPoint> track(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        TrackSnapshot cached = trackCache.get(taskId);
        if (cached != null && now - cached.fetchedAt() < TRACK_TTL_MILLIS) {
            return cached.points();
        }

        List<TrackPoint> points = List.of();
        FlightTaskModule module = taskModule();
        if (module != null) {
            CompletableFuture<GetFlightTaskTrackResults> future = new CompletableFuture<>();
            GetFlightTaskTrackParams params = new GetFlightTaskTrackParams();
            params.setTaskUuid(taskId);
            module.getFlightTaskTrack(params, (error, result) -> {
                if (error != null && !error.isSuccess()) {
                    future.completeExceptionally(new IllegalStateException(describe(error)));
                } else {
                    future.complete(result);
                }
            });
            try {
                GetFlightTaskTrackResults result =
                        future.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                points = toTrackPoints(result == null ? null : result.getTrack());
            } catch (Exception error) {
                log.debug("读取任务 {} 飞行轨迹失败：{}", taskId, shortMessage(error));
            }
        }
        trackCache.put(taskId, new TrackSnapshot(points, now));
        return points;
    }

    /** 航线规划航点（解析 KMZ 中的 waylines.wpml），10 分钟缓存。 */
    public List<WaylinePoint> waylinePoints(String waylineId) {
        if (waylineId == null || waylineId.isBlank()) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        WaylineSnapshot cached = waylineCache.get(waylineId);
        if (cached != null && now - cached.fetchedAt() < cached.ttlMillis()) {
            return cached.points();
        }
        Object lock = waylineLocks.computeIfAbsent(waylineId, key -> new Object());
        synchronized (lock) {
            cached = waylineCache.get(waylineId);
            now = System.currentTimeMillis();
            if (cached != null && now - cached.fetchedAt() < cached.ttlMillis()) {
                return cached.points();
            }
            List<WaylinePoint> points = fetchWaylinePoints(waylineId);
            long ttl = points.isEmpty() ? WAYLINE_FAILURE_TTL_MILLIS : WAYLINE_TTL_MILLIS;
            waylineCache.put(waylineId, new WaylineSnapshot(points, now, ttl));
            return points;
        }
    }

    private void onProgress(InFlightWaylineProgress progress) {
        if (progress == null) {
            return;
        }
        LiveProgress live = new LiveProgress(
                "inflight-progress",
                progress.getInFlightWaylineId(),
                progress.getTaskName(),
                progress.getGatewaySn(),
                progress.getPercent(),
                progress.getWayPointIndex(),
                progress.getStatus(),
                progress.getWaylineDuration(),
                progress.getWaylineLength(),
                progress.getTimestamp() > 0 ? progress.getTimestamp() : System.currentTimeMillis()
        );
        if (live.inFlightWaylineId() != null) {
            progressByWaylineId.put(live.inFlightWaylineId(), live);
        }
        if (live.droneSn() != null) {
            progressByDrone.merge(live.droneSn(), live,
                    (left, right) -> right.updatedAt() >= left.updatedAt() ? right : left);
        }
        log.debug("在飞进度推送：id={}，percent={}，waypoint={}，name={}",
                live.inFlightWaylineId(), live.percent(), live.waypointIndex(), live.taskName());
    }

    private ActiveSnapshot fetchActive(String droneSn) {
        Drone drone = FlightHubSDK.getDroneInstance(droneSn);
        if (drone == null) {
            return null;
        }
        InFlightWaylineModule module = drone.getInFlightWaylineModule();
        if (module == null) {
            return null;
        }
        CompletableFuture<ActiveInFlightWaylineTaskInfo> future = new CompletableFuture<>();
        try {
            module.getActiveInFlightWaylineTask((info, error) -> {
                if (error != null && !error.isSuccess()) {
                    future.completeExceptionally(new IllegalStateException(describe(error)));
                } else {
                    future.complete(info);
                }
            });
        } catch (RuntimeException error) {
            log.debug("查询飞机 {} 在飞任务异常：{}", droneSn, shortMessage(error));
            return null;
        }

        ActiveInFlightWaylineTaskInfo info;
        try {
            info = future.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception error) {
            log.debug("查询飞机 {} 在飞任务失败：{}", droneSn, shortMessage(error));
            return null;
        }
        if (info == null || info.getInFlightTask() == null) {
            activeByDrone.remove(droneSn);
            return null;
        }
        InFlightWaylineTaskDetail task = info.getInFlightTask();
        ActiveSnapshot snapshot = new ActiveSnapshot(
                info.getFlightId(),
                info.getFlightType(),
                droneSn,
                task.getUuid(),
                task.getWaylineId(),
                task.getStatus(),
                task.getWayPointIndex(),
                task.getProgressPercent(),
                task.getTaskName(),
                task.getWaylineDuration(),
                task.getWaylineLength(),
                System.currentTimeMillis()
        );
        activeByDrone.put(droneSn, snapshot);
        if (loggedFlights.add(info.getFlightId() + "|" + task.getUuid())) {
            log.info("在飞任务快照：drone={}，flightId={}，inFlightId={}，waylineId={}，name={}，"
                            + "status={}，percent={}，waypoint={}",
                    droneSn, info.getFlightId(), task.getUuid(), task.getWaylineId(),
                    task.getTaskName(), task.getStatus(), task.getProgressPercent(),
                    task.getWayPointIndex());
        }
        return snapshot;
    }

    private FlightTaskModule taskModule() {
        Workspace workspace = dashboardService.workspace();
        return workspace == null ? null : workspace.getFlightTaskModule();
    }

    private List<TrackPoint> toTrackPoints(FlightTrackInfo track) {
        if (track == null || track.getPoints() == null || track.getPoints().isEmpty()) {
            return List.of();
        }
        List<FlightTrackPoint> raw = new ArrayList<>(track.getPoints());
        raw.sort(Comparator.comparingLong(FlightTrackPoint::getTimestamp));
        int step = Math.max(1, (int) Math.ceil(raw.size() / (double) MAX_TRACK_POINTS));
        List<TrackPoint> points = new ArrayList<>();
        for (int i = 0; i < raw.size(); i += step) {
            FlightTrackPoint point = raw.get(i);
            if (point == null || !isValidCoordinate(point.getLatitude(), point.getLongitude())) {
                continue;
            }
            points.add(new TrackPoint(
                    point.getTimestamp(),
                    point.getLatitude(),
                    point.getLongitude(),
                    point.getHeight()
            ));
        }
        return List.copyOf(points);
    }

    private List<WaylinePoint> fetchWaylinePoints(String waylineId) {
        Workspace workspace = dashboardService.workspace();
        WaylineManageModule module = workspace == null ? null : workspace.getWaylineManageModule();
        if (module == null) {
            return List.of();
        }
        CompletableFuture<GetWaylineDetailResult> future = new CompletableFuture<>();
        module.getWaylineDetail(waylineId, (error, result) -> {
            if (error != null && !error.isSuccess()) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
            } else {
                future.complete(result);
            }
        });
        GetWaylineDetailResult detail;
        try {
            detail = future.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception error) {
            log.debug("查询航线 {} 详情失败：{}", waylineId, shortMessage(error));
            return List.of();
        }
        String url = detail == null ? null : detail.getUrl();
        if (url == null || url.isBlank()) {
            return List.of();
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<InputStream> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                log.debug("下载航线 {} KMZ 失败：HTTP {}", waylineId, response.statusCode());
                return List.of();
            }
            try (InputStream body = response.body()) {
                return parseKmz(body);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception error) {
            log.debug("解析航线 {} KMZ 失败：{}", waylineId, shortMessage(error));
            return List.of();
        }
    }

    private List<WaylinePoint> parseKmz(InputStream input) throws Exception {
        String wpml = null;
        String template = null;
        try (ZipInputStream zip = new ZipInputStream(input, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.endsWith("waylines.wpml")) {
                    wpml = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                } else if (name.endsWith("template.kml")) {
                    template = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        List<WaylinePoint> points = extractCoordinates(wpml);
        if (points.isEmpty()) {
            points = extractCoordinates(template);
        }
        return points;
    }

    private List<WaylinePoint> extractCoordinates(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        Matcher matcher = COORDINATE_BLOCK.matcher(content);
        List<WaylinePoint> points = new ArrayList<>();
        while (matcher.find() && points.size() < MAX_WAYLINE_POINTS) {
            String[] tokens = matcher.group(1).trim().split("\\s+");
            for (String token : tokens) {
                String[] parts = token.split(",");
                if (parts.length < 2) {
                    continue;
                }
                double longitude;
                double latitude;
                double height = 0;
                try {
                    longitude = Double.parseDouble(parts[0].trim());
                    latitude = Double.parseDouble(parts[1].trim());
                    if (parts.length > 2) {
                        height = Double.parseDouble(parts[2].trim());
                    }
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (!isValidCoordinate(latitude, longitude)) {
                    continue;
                }
                points.add(new WaylinePoint(points.size() + 1, latitude, longitude, height));
                if (points.size() >= MAX_WAYLINE_POINTS) {
                    break;
                }
            }
        }
        return List.copyOf(points);
    }

    private boolean matches(ActiveSnapshot active, TaskDetail detail) {
        if (sameText(active.flightId(), detail.getUuid())
                || sameText(active.inFlightWaylineId(), detail.getUuid())) {
            return true;
        }
        if (sameText(active.waylineId(), detail.getWaylineUuid())) {
            return true;
        }
        if (sameText(active.taskName(), detail.getName())) {
            return true;
        }
        // 同一架飞机同一时刻只会有一个在飞航线；状态为执行中时按飞机兜底。
        return detail.getStatus() == 2 && active.status() >= 0;
    }

    private boolean isLiveStatus(int status) {
        return status == 2 || status == 3 || status == 6 || status == 9 || status == 10;
    }

    private boolean isFresh(LiveProgress progress) {
        return progress != null
                && progress.updatedAt() > 0
                && System.currentTimeMillis() - progress.updatedAt() < PROGRESS_FRESH_MILLIS;
    }

    private boolean isFresh(long timestamp) {
        return timestamp > 0
                && System.currentTimeMillis() - timestamp < PROGRESS_FRESH_MILLIS;
    }

    private static double windowSeconds(TaskDetail detail) {
        long begin = parseEpoch(detail.getBeginAt());
        long end = parseEpoch(detail.getEndAt());
        return end > begin ? (end - begin) / 1000.0 : 0;
    }

    private static long parseEpoch(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (RuntimeException ignored) {
            // 部分底座返回带时区偏移的时间字符串
        }
        try {
            return OffsetDateTime.parse(value).toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static boolean sameText(String left, String right) {
        return left != null && right != null && !left.isBlank() && left.equals(right);
    }

    private static boolean isValidCoordinate(double latitude, double longitude) {
        return Math.abs(latitude) <= 90
                && Math.abs(longitude) <= 180
                && (latitude != 0 || longitude != 0);
    }

    private static String describe(FlightHubError error) {
        return "sdk=" + error.getErrorCode()
                + ", http=" + error.getHttpCode()
                + ", server=" + error.getServerCode()
                + ", device=" + error.getDeviceCode()
                + ", message=" + error.getServerMessage();
    }

    private static String shortMessage(Throwable error) {
        Throwable cause = error.getCause() == null ? error : error.getCause();
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    public record LiveProgress(
            String source,
            String inFlightWaylineId,
            String taskName,
            String droneSn,
            int percent,
            int waypointIndex,
            int status,
            double waylineDuration,
            double waylineLength,
            long updatedAt
    ) {
    }

    public record ActiveSnapshot(
            String flightId,
            int flightType,
            String droneSn,
            String inFlightWaylineId,
            String waylineId,
            int status,
            int waypointIndex,
            int progressPercent,
            String taskName,
            double waylineDuration,
            double waylineLength,
            long fetchedAt
    ) {
        LiveProgress toProgress() {
            return new LiveProgress(
                    "inflight-active",
                    inFlightWaylineId,
                    taskName,
                    droneSn,
                    progressPercent,
                    waypointIndex,
                    status,
                    waylineDuration,
                    waylineLength,
                    fetchedAt
            );
        }
    }

    public record TrackPoint(long timestamp, double latitude, double longitude, double height) {
    }

    public record WaylinePoint(int index, double latitude, double longitude, double height) {
    }

    private record TrackSnapshot(List<TrackPoint> points, long fetchedAt) {
    }

    private record WaylineSnapshot(List<WaylinePoint> points, long fetchedAt, long ttlMillis) {
    }
}
