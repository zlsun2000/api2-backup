package com.example.drone.dashboard;

import java.util.List;

/**
 * 数据看板接口返回结构。
 *
 * <p>所有数量、在线状态和坐标都来自 FlightHub SDK 的真实设备数据，不提供演示值。</p>
 */
public record DashboardOverview(
        String generatedAt,
        boolean sdkConnected,
        boolean live,
        String status,
        String message,
        DeviceStats airports,
        DeviceStats aircraft,
        List<DashboardDevice> devices
) {

    public record DeviceStats(int online, int offline, int total) {
    }

    public record DashboardDevice(
            String sn,
            String name,
            String nickname,
            String deviceClass,
            String category,
            String modelKey,
            boolean online,
            List<String> parentSns,
            Double latitude,
            Double longitude,
            Double height,
            Double heading,
            String locationSource,
            Long locationUpdatedAt
    ) {
    }
}
