package com.example.drone.waylines;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/waylines")
public class WaylineController {

    private final WaylineService waylineService;

    public WaylineController(WaylineService waylineService) {
        this.waylineService = waylineService;
    }

    @GetMapping
    public WaylineModels.WaylineListResponse list(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize
    ) {
        return waylineService.list(page, pageSize);
    }

    @GetMapping("/{waylineId}")
    public WaylineModels.WaylineDetailResponse detail(@PathVariable String waylineId) {
        return waylineService.detail(waylineId);
    }
}
