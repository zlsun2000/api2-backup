package com.example.drone.media;

import java.util.List;

/** 媒体库接口的返回结构，字段来自 FlightHub SDK MediaServiceModule。 */
public final class MediaModels {

    private MediaModels() {
    }

    public record MediaListResponse(
            String generatedAt,
            boolean sdkReady,
            String message,
            String deviceSn,
            String fileType,
            int startIndex,
            int pageSize,
            int nextIndex,
            int total,
            boolean hasMore,
            List<MediaItem> items
    ) {
    }

    public record MediaItem(
            long fileId,
            String fileName,
            String suffix,
            String fileType,
            String deviceSn,
            String flightId,
            String createdAt,
            long size,
            String sizeLabel,
            String objectKey,
            String filePath,
            Integer width,
            Integer height,
            Double durationSeconds,
            String payloadType
    ) {
    }

    public record DownloadResponse(
            String generatedAt,
            long fileId,
            String fileName,
            String url
    ) {
    }

    public record DeleteRequest(List<Long> fileIds) {
    }

    public record DeleteResponse(
            String generatedAt,
            boolean success,
            int deleted,
            String message
    ) {
    }

    public record DeviceOption(
            String sn,
            String name,
            String category,
            String deviceClass,
            boolean online
    ) {
    }

    public record MediaOverview(
            String generatedAt,
            boolean sdkReady,
            String message,
            List<DeviceOption> devices
    ) {
    }
}
