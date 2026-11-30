package com.example.drone.tasks;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/tasks")
public class TaskController {

    private final TaskService taskService;

    public TaskController(TaskService taskService) {
        this.taskService = taskService;
    }

    @GetMapping
    public TaskModels.TaskListResponse list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) List<Integer> status,
            @RequestParam(required = false) List<String> sn
    ) {
        return taskService.list(page, pageSize, status, sn);
    }

    @PostMapping
    public TaskModels.TaskActionResponse create(@RequestBody TaskModels.CreateTaskRequest request) {
        return taskService.create(request);
    }

    @GetMapping("/{taskId}")
    public TaskModels.TaskDetailResponse detail(@PathVariable String taskId) {
        return taskService.detail(taskId);
    }

    @PostMapping("/{taskId}/pause")
    public TaskModels.TaskActionResponse pause(@PathVariable String taskId) {
        return taskService.pause(taskId);
    }

    @PostMapping("/{taskId}/resume")
    public TaskModels.TaskActionResponse resume(@PathVariable String taskId) {
        return taskService.resume(taskId);
    }

    @GetMapping("/{taskId}/live")
    public TaskModels.TaskLiveResponse live(@PathVariable String taskId) {
        return taskService.live(taskId);
    }

    @GetMapping("/{taskId}/events")
    public TaskModels.TaskEventsResponse events(@PathVariable String taskId) {
        return taskService.events(taskId);
    }
}
