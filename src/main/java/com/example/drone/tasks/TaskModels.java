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
            boolean recordAvailable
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
