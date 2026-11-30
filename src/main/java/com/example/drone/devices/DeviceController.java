package com.example.drone.devices;

import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设备管理接口：拓扑树、设备详情、机场状态快照、OSD 字段与变更记录、设备/拓扑事件。
 */
@RestController
@RequestMapping("/api/devices")
public class DeviceController {

    private final DeviceManagementService deviceManagementService;

    public DeviceController(DeviceManagementService deviceManagementService) {
        this.deviceManagementService = deviceManagementService;
    }

    @GetMapping("/topology")
    public DeviceModels.TopologyResponse topology(
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        return deviceManagementService.topology(refresh);
    }

    @PostMapping("/refresh")
    public DeviceModels.RefreshResponse refresh() {
        boolean refreshed = deviceManagementService.refreshNow();
        return new DeviceModels.RefreshResponse(
                refreshed,
                Instant.now().toString(),
                refreshed ? "已重新拉取设备拓扑" : "拓扑刷新未完成，请查看后端日志"
        );
    }

    @GetMapping("/events")
    public DeviceModels.EventsResponse events(
            @RequestParam(name = "limit", defaultValue = "50") int limit,
            @RequestParam(name = "sn", required = false) String sn) {
        return deviceManagementService.events(limit, sn);
    }

    @GetMapping("/{sn}")
    public ResponseEntity<DeviceModels.DeviceDetailResponse> detail(@PathVariable String sn) {
        DeviceModels.DeviceDetailResponse response = deviceManagementService.detail(sn);
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    @GetMapping("/{sn}/snapshot")
    public ResponseEntity<DeviceModels.SnapshotResponse> snapshot(@PathVariable String sn) {
        DeviceModels.SnapshotResponse response = deviceManagementService.snapshot(sn);
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }

    @GetMapping("/{sn}/osd")
    public ResponseEntity<DeviceModels.OsdResponse> osd(
            @PathVariable String sn,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        DeviceModels.OsdResponse response = deviceManagementService.osd(sn, limit);
        return response == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(response);
    }
}
