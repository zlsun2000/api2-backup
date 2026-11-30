package com.example.drone.platform;

import org.springframework.stereotype.Service;

/**
 * 平台基础信息。平台名称由「前缀 + 核心词」随机组合生成后固化为品牌配置，
 * 避免每次启动名称变化；当前随机结果为「苍穹星链无人机管理平台」。
 */
@Service
public class PlatformInfoService {

    private static final PlatformInfo PLATFORM = new PlatformInfo(
            "苍穹星链无人机管理平台",
            "苍穹·星链",
            "UAV OPERATIONS CENTER",
            "0.1.0"
    );

    private static final CurrentUser CURRENT_USER = new CurrentUser(
            "admin",
            "平台管理员",
            "ADMIN",
            "管"
    );

    public PlatformInfo platformInfo() {
        return PLATFORM;
    }

    public CurrentUser currentUser() {
        return CURRENT_USER;
    }
}
