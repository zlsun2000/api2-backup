package com.example.drone.sei;

import java.util.List;

/**
 * SEI / OSD 接口出参。
 */
public final class SeiModels {

    private SeiModels() {
    }

    public record StartRequest(String droneSn, String dockSn, String payloadIndex, Boolean demo) {
    }

    public record SessionStatus(
            boolean active,
            boolean liveStarted,
            String message,
            String error,
            String droneSn,
            String dockSn,
            String payloadIndex,
            List<String> availablePayloads,
            int rangeListenId,
            int arListenId,
            int fovListenId,
            int liveStreamListenId,
            long seiCount,
            long fovCount,
            long osdCount,
            long lastSeiAt,
            long lastOsdAt,
            long startedAt,
            Double hFovDeg,
            Double vFovDeg,
            Double focalLengthMm,
            boolean seiNonZero,
            long frameCount,
            long seiNalCount,
            String seiNalPreview,
            long lastFrameAt,
            /** true 表示当前会话由内置录制航线模拟 SEI / OSD，不依赖真实码流。 */
            boolean demo,
            /** 录制航线当前轮的播放进度 0–1。 */
            double demoProgress,
            /** 录制航线已循环轮次（从 0 开始）。 */
            long demoLoop
    ) {
    }

    public record StartResponse(
            String generatedAt,
            boolean success,
            String message,
            SessionStatus session
    ) {
    }

    public record StatusResponse(
            String generatedAt,
            SessionStatus session
    ) {
    }
}
