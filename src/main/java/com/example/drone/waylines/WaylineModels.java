package com.example.drone.waylines;

import java.util.List;
import java.util.Map;

/**
 * 航线库接口出参。字段取自 FlightHub SDK 的 WaylineListItemResult / GetWaylineDetailResult。
 */
public final class WaylineModels {

    private WaylineModels() {
    }

    public record Pagination(int page, int pageSize, int total) {
    }

    public record WaylineSummary(
            String id,
            String name,
            List<Integer> types,
            String typeLabel,
            int size,
            String droneType,
            List<String> payloadTypes,
            long updatedAt,
            boolean aiWayline,
            boolean withMegaphone,
            boolean withSearchLight
    ) {
    }

    public record WaylineListResponse(
            String generatedAt,
            boolean sdkReady,
            String message,
            Pagination pagination,
            List<WaylineSummary> items
    ) {
    }

    public record WaylineStats(
            int waylineType,
            String waylineTypeLabel,
            int pointCount,
            String droneType,
            List<String> payloadTypes,
            double durationSeconds,
            double distanceMeters,
            double surveyAreaSquareMeters,
            double startLatitude,
            double startLongitude,
            double startAltitude,
            boolean aiWayline,
            boolean withMegaphone,
            boolean withSearchLight
    ) {
    }

    public record WaylineDetail(
            String id,
            String name,
            String md5,
            String url,
            String suffix,
            long updatedAt,
            WaylineStats stats,
            Map<String, String> editorWarnings,
            Map<String, String> executeWarnings
    ) {
    }

    public record WaylineDetailResponse(
            String generatedAt,
            boolean sdkReady,
            String message,
            WaylineDetail wayline
    ) {
    }
}
