package com.example.drone.sei;

import java.util.List;

/**
 * SEI / OSD 接口出参。
 */
public final class SeiModels {

    private SeiModels() {
    }

    public record StartRequest(String droneSn, String dockSn, String payloadIndex) {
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
            long lastFrameAt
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
