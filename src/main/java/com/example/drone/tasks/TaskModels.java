package com.example.drone.tasks;

import java.util.List;

/**
 * 航线任务接口出参。字段取自 FlightHub SDK 的 TaskDetail / CreateTaskResp。
 */
public final class TaskModels {

    private TaskModels() {
    }

    public record Pagination(int page, int pageSize, int total) {
    }

    public record TaskView(
            String uuid,
            String name,
            int taskType,
            String taskTypeLabel,
            int status,
            String statusLabel,
            String deviceSn,
            String dockSn,
            String waylineId,
            String beginAt,
            String endAt,
            String runAt,
            String completedAt,
            String createdAt,
            String updatedAt,
            int currentWaypointIndex,
            int totalWaypoints,
            double progress,
            double waylineDuration,
            int rthMode,
            double rthAltitude,
            int minBatteryCapacity,
            boolean breakPointResume,
            boolean recordAvailable,
            boolean liveProgress,
            String progressSource,
            String liveUpdatedAt
    ) {
    }

    public record TaskListResponse(
            String generatedAt,
            boolean sdkReady,
            String message,
            Pagination pagination,
            List<TaskView> items
    ) {
    }

    public record TaskDetailResponse(
            String generatedAt,
            boolean sdkReady,
            String message,
            TaskView task
    ) {
    }

    public record CreateTaskRequest(
            String name,
            String waylineId,
            String dockSn,
            String droneSn,
            Integer taskType,
            Double rthAltitude,
            Integer outOfControlAction,
            Integer minBatteryCapacity
    ) {
    }

    public record TaskActionResponse(
            String generatedAt,
            boolean success,
            String message,
            TaskView task
    ) {
    }

    public record TaskEventsResponse(
            String generatedAt,
            String taskId,
            List<TaskEventView> events
    ) {
    }

    public record TaskLiveResponse(
            String generatedAt,
            String taskId,
            boolean sdkReady,
            String message,
            TaskView task,
            LiveProgressView live,
            TaskPositionView position,
            List<TrackPointView> track,
            List<WaylinePointView> plannedWaypoints
    ) {
    }

    /**
     * 任务实时进度。{@code source} 为 {@code inflight-progress} / {@code inflight-active}
     * 时表示来自在飞模块的实时推送或快照，{@code estimate} 表示底座未上报进度时
     * 按计划时长估算，{@code task} 表示任务详情自带的兜底进度。
     */
    public record LiveProgressView(
            boolean live,
            String source,
            int percent,
            int waypointIndex,
            int totalWaypoints,
            int status,
            String statusLabel,
            double waylineDuration,
            String inFlightWaylineId,
            String taskName,
            String updatedAt
    ) {
    }

    public record TaskPositionView(
            boolean available,
            double latitude,
            double longitude,
            Double height,
            Double heading,
            String source,
            String updatedAt
    ) {
    }

    public record TrackPointView(long timestamp, double latitude, double longitude, double height) {
    }

    public record WaylinePointView(int index, double latitude, double longitude, double height) {
    }

    public record TaskEventView(
            String eventId,
            String action,
            String taskId,
            String deviceSn,
            int status,
            String statusLabel,
            long timestamp
    ) {
    }
}
