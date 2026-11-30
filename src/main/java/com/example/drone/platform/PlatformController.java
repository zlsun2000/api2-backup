package com.example.drone.platform;

import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PlatformController {

    private final PlatformInfoService platformInfoService;

    public PlatformController(PlatformInfoService platformInfoService) {
        this.platformInfoService = platformInfoService;
    }

    @GetMapping("/api/platform/info")
    public PlatformInfo platformInfo() {
        return platformInfoService.platformInfo();
    }

    @GetMapping("/api/auth/me")
    public CurrentUser currentUser() {
        return platformInfoService.currentUser();
    }

    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }

    /** 平台探活沿用纯文本 UP，方便部署脚本判定就绪。 */
    @GetMapping(value = "/health", produces = MediaType.TEXT_PLAIN_VALUE)
    public String healthProbe() {
        return "UP";
    }
}
