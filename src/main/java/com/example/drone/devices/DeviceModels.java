package com.example.drone.devices;

import java.util.List;

/**
 * 设备管理接口的返回结构。
 *
 * <p>字段全部来自 FlightHub SDK 的设备拓扑、设备详情与状态快照，
 * 不做演示数据填充。前端按拓扑树、OSD 字段与变更记录直接渲染。</p>
 */
public final class DeviceModels {

    private DeviceModels() {
    }

    public record TopologyResponse(
            String generatedAt,
            boolean sdkReady,
            String message,
            SubscriptionInfo subscriptions,
            int totalDevices,
            List<TopologyNode> roots,
            List<DeviceSummary> devices
    ) {
    }

    public record SubscriptionInfo(
            Integer deviceChangeListenId,
            Integer topoChangeListenId,
            boolean subscribed,
            String message
    ) {
    }

    public record TopologyNode(
            String sn,
            String name,
            String nickname,
            String deviceClass,
            String category,
            String modelKey,
            boolean online,
            List<String> parentSns,
            List<TopologyNode> children
    ) {
    }

    public record DeviceSummary(
            String sn,
            String name,
            String nickname,
            String deviceClass,
            String category,
            String modelKey,
            boolean online,
            List<String> parentSns
    ) {
    }

    public record DeviceDetailResponse(
            String sn,
            String name,
            String nickname,
            String deviceClass,
            String category,
            String modelKey,
            boolean online,
            List<String> parentSns,
            String detailError,
            DeviceDetail detail
    ) {
    }

    public record DeviceDetail(
            String nickname,
            ModelView modelInfo,
            Integer addTime,
            String firmwareVersion,
            Integer firmwareStatus,
            Integer workingStatus,
            String completeMachineSn,
            List<SubDeviceView> subDevices
    ) {
    }

    public record ModelView(
            String key,
            String domain,
            String type,
            String subType,
            String name,
            String deviceClass,
            String developCode
    ) {
    }

    public record SubDeviceView(
            String sn,
            String nickname,
            ModelView modelInfo,
            boolean online,
            String firmwareVersion,
            Integer firmwareStatus,
            Integer workingStatus,
            String flysafeDatabaseVersion,
            List<String> parentSns
    ) {
    }

    public record SnapshotResponse(
            String sn,
            String name,
            String category,
            boolean online,
            long updatedTime,
            String modelName,
            String modelKey,
            long generatedAt,
            String message,
            List<KeyValue> fields
    ) {
    }

    public record KeyValue(
            String key,
            String label,
            String value
    ) {
    }

    public record OsdResponse(
            String sn,
            String name,
            String category,
            boolean online,
            long generatedAt,
            String message,
            List<OsdField> fields,
            List<OsdChange> changes
    ) {
    }

    public record OsdField(
            String key,
            String label,
            String value,
            long updatedAt
    ) {
    }

    public record OsdChange(
            long id,
            String sn,
            String field,
            String label,
            String oldValue,
            String newValue,
            long timestamp
    ) {
    }

    public record EventsResponse(
            long generatedAt,
            List<DeviceEvent> events
    ) {
    }

    public record RefreshResponse(
            boolean refreshed,
            String generatedAt,
            String message
    ) {
    }

    public record DeviceEvent(
            long id,
            String type,
            String sn,
            String title,
            String detail,
            long timestamp
    ) {
    }
}
