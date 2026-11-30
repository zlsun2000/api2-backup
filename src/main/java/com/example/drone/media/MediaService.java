package com.example.drone.media;

import com.dji.flighthubsdk.FlightHubSDK;
import com.dji.flighthubsdk.bean.GetMediaFilesDownloadUrlResults;
import com.dji.flighthubsdk.bean.GetMediaFilesListParams;
import com.dji.flighthubsdk.bean.GetMediaFilesListResults;
import com.dji.flighthubsdk.bean.MediaFilesListItemExtData;
import com.dji.flighthubsdk.bean.MediaFilesListItemInfoData;
import com.dji.flighthubsdk.core.MediaServiceModule;
import com.dji.flighthubsdk.core.Workspace;
import com.dji.flighthubsdk.generated.FlightHubSdkErrorCode;
import com.example.drone.dashboard.DashboardService;
import com.example.drone.devices.DeviceManagementService;
import com.example.drone.devices.DeviceModels;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 媒体库服务：直接使用 FlightHub SDK 的 {@link MediaServiceModule}。
 *
 * <p>列表按需拉取 SDK 分页数据后在本机按类型过滤，保证“图片/视频”筛选与游标分页
 * 在服务端过滤语义不一致时仍然准确；设备筛选下推到 SDK。下载与删除均为 SDK 原生能力。</p>
 */
@Service
public class MediaService {

    private static final Logger log = LoggerFactory.getLogger(MediaService.class);
    private static final int SDK_PAGE_SIZE = 200;
    private static final int MAX_FILES = 2000;
    private static final long CALLBACK_TIMEOUT_SECONDS = 15;
    private static final long CACHE_TTL_MILLIS = 20_000;

    private static final Set<String> IMAGE_SUFFIXES = Set.of(
            "jpg", "jpeg", "png", "tif", "tiff", "dng", "raw", "heic", "bmp", "gif");
    private static final Set<String> VIDEO_SUFFIXES = Set.of(
            "mp4", "mov", "ts", "avi", "mkv", "m4v", "mpeg", "mpg");

    private final DashboardService dashboardService;
    private final DeviceManagementService deviceService;

    private final Map<String, CachedFiles> cache = new LinkedHashMap<>();

    private record CachedFiles(List<MediaFilesListItemInfoData> files, long fetchedAt) {
    }

    public MediaService(DashboardService dashboardService, DeviceManagementService deviceService) {
        this.dashboardService = dashboardService;
        this.deviceService = deviceService;
    }

    public MediaModels.MediaListResponse list(
            String deviceSn,
            String fileType,
            int startIndex,
            int pageSize
    ) {
        int page = Math.max(1, Math.min(pageSize, 100));
        int cursor = Math.max(0, startIndex);
        String type = normalizeType(fileType);
        if (!dashboardService.isSdkReady()) {
            return emptyList(deviceSn, type, cursor, page,
                    dashboardService.sdkMessage(), false);
        }
        try {
            List<MediaFilesListItemInfoData> all = fetchAll(trimToNull(deviceSn));
            List<MediaModels.MediaItem> filtered = new ArrayList<>();
            for (MediaFilesListItemInfoData item : all) {
                MediaModels.MediaItem view = toItem(item);
                if (matchesType(view, type)) {
                    filtered.add(view);
                }
            }
            int total = filtered.size();
            int from = Math.min(cursor, total);
            int to = Math.min(from + page, total);
            List<MediaModels.MediaItem> items = filtered.subList(from, to);
            int nextIndex = to;
            return new MediaModels.MediaListResponse(
                    Instant.now().toString(),
                    true,
                    "媒体列表由 FlightHub SDK 提供",
                    deviceSn,
                    type,
                    cursor,
                    page,
                    nextIndex,
                    total,
                    to < total,
                    new ArrayList<>(items)
            );
        } catch (Exception error) {
            log.warn("获取媒体列表失败：{}", shortMessage(error));
            return emptyList(deviceSn, type, cursor, page,
                    "获取媒体列表失败：" + shortMessage(error), true);
        }
    }

    public MediaModels.DownloadResponse download(long fileId) throws Exception {
        MediaServiceModule module = requireModule();
        CompletableFuture<GetMediaFilesDownloadUrlResults> future = new CompletableFuture<>();
        module.getMediaFilesDownloadURL(fileId, (error, result) -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("下载地址获取失败：" + describeError(error)));
            } else if (result == null || result.getUrl() == null || result.getUrl().isBlank()) {
                future.completeExceptionally(new IllegalStateException("SDK 未返回下载地址"));
            } else {
                future.complete(result);
            }
        });
        GetMediaFilesDownloadUrlResults result = future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        String fileName = findFileName(fileId);
        return new MediaModels.DownloadResponse(
                Instant.now().toString(), fileId, fileName, result.getUrl());
    }

    public MediaModels.DeleteResponse delete(List<Long> fileIds) throws Exception {
        if (fileIds == null || fileIds.isEmpty()) {
            throw new IllegalArgumentException("请选择要删除的媒体文件");
        }
        if (fileIds.size() > 100) {
            throw new IllegalArgumentException("单次最多删除 100 个媒体文件");
        }
        MediaServiceModule module = requireModule();
        CompletableFuture<Void> future = new CompletableFuture<>();
        module.deleteMediaFiles(new ArrayList<>(fileIds), error -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("删除失败：" + describeError(error)));
            } else {
                future.complete(null);
            }
        });
        future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        invalidateCache();
        return new MediaModels.DeleteResponse(
                Instant.now().toString(), true, fileIds.size(),
                "已删除 " + fileIds.size() + " 个媒体文件");
    }

    public MediaModels.MediaOverview overview() {
        List<MediaModels.DeviceOption> devices = new ArrayList<>();
        try {
            DeviceModels.TopologyResponse topology = deviceService.topology(false);
            if (topology != null && topology.devices() != null) {
                for (DeviceModels.DeviceSummary device : topology.devices()) {
                    devices.add(new MediaModels.DeviceOption(
                            device.sn(),
                            device.nickname() != null ? device.nickname() : device.name(),
                            device.category(),
                            device.deviceClass(),
                            device.online()
                    ));
                }
            }
        } catch (RuntimeException error) {
            log.debug("读取媒体库设备选项失败：{}", shortMessage(error));
        }
        return new MediaModels.MediaOverview(
                Instant.now().toString(),
                dashboardService.isSdkReady(),
                dashboardService.isSdkReady() ? "媒体库已连接 FlightHub SDK" : dashboardService.sdkMessage(),
                devices
        );
    }

    private List<MediaFilesListItemInfoData> fetchAll(String deviceSn) throws Exception {
        String key = deviceSn == null ? "" : deviceSn;
        synchronized (cache) {
            CachedFiles cached = cache.get(key);
            if (cached != null && System.currentTimeMillis() - cached.fetchedAt() < CACHE_TTL_MILLIS) {
                return cached.files();
            }
        }
        MediaServiceModule module = requireModule();
        List<MediaFilesListItemInfoData> all = new ArrayList<>();
        int start = 0;
        while (all.size() < MAX_FILES) {
            GetMediaFilesListParams params = new GetMediaFilesListParams();
            params.setStartIndex(start);
            params.setPageSize(SDK_PAGE_SIZE);
            if (deviceSn != null) {
                params.setDeviceSn(deviceSn);
            }
            GetMediaFilesListResults results = fetchPage(module, params);
            if (results.getList() != null) {
                for (MediaFilesListItemInfoData item : results.getList()) {
                    if (item != null) {
                        all.add(item);
                    }
                }
            }
            int next = results.getNextIndex();
            boolean exhausted = results.getList() == null || results.getList().isEmpty()
                    || next <= start || all.size() >= results.getTotal();
            if (exhausted) {
                break;
            }
            start = next;
        }
        List<MediaFilesListItemInfoData> snapshot = List.copyOf(all);
        synchronized (cache) {
            cache.put(key, new CachedFiles(snapshot, System.currentTimeMillis()));
        }
        return snapshot;
    }

    private GetMediaFilesListResults fetchPage(
            MediaServiceModule module,
            GetMediaFilesListParams params
    ) throws Exception {
        CompletableFuture<GetMediaFilesListResults> future = new CompletableFuture<>();
        module.getMediaFilesList(params, (error, result) -> {
            if (error != null && error.getErrorCode() != FlightHubSdkErrorCode.SUCCESS) {
                future.completeExceptionally(
                        new IllegalStateException("媒体列表获取失败：" + describeError(error)));
            } else if (result == null) {
                future.completeExceptionally(new IllegalStateException("SDK 返回空媒体列表"));
            } else {
                future.complete(result);
            }
        });
        return future.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private MediaServiceModule requireModule() {
        if (!dashboardService.isSdkReady()) {
            throw new IllegalStateException(dashboardService.sdkMessage());
        }
        Workspace workspace = FlightHubSDK.getWorkspaceInstance();
        if (workspace == null) {
            throw new IllegalStateException("FlightHub SDK Workspace 不可用");
        }
        MediaServiceModule module = workspace.getMediaServiceModule();
        if (module == null) {
            throw new IllegalStateException("FlightHub SDK 未提供 MediaServiceModule");
        }
        return module;
    }

    private MediaModels.MediaItem toItem(MediaFilesListItemInfoData item) {
        String suffix = normalizeSuffix(item.getSuffix(), item.getFileName(), item.getObjectKey());
        String type = mediaType(item.getType(), suffix);
        MediaFilesListItemExtData ext = item.getExt();
        return new MediaModels.MediaItem(
                item.getFileId(),
                item.getFileName(),
                suffix,
                type,
                item.getDeviceSn(),
                item.getFlightId(),
                item.getCreatedAt(),
                item.getSize(),
                sizeLabel(item.getSize()),
                item.getObjectKey(),
                item.getFilePath(),
                ext == null ? null : ext.getWidth(),
                ext == null ? null : ext.getHeight(),
                null,
                item.getPayloadType()
        );
    }

    private boolean matchesType(MediaModels.MediaItem item, String type) {
        if ("all".equals(type)) {
            return true;
        }
        return type.equals(item.fileType());
    }

    private static String mediaType(int type, String suffix) {
        if (type == 3 || VIDEO_SUFFIXES.contains(suffix)) {
            return "video";
        }
        if (type == 2 || IMAGE_SUFFIXES.contains(suffix)) {
            return "photo";
        }
        return "other";
    }

    private static String normalizeType(String fileType) {
        if (fileType == null) {
            return "all";
        }
        String value = fileType.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "photo", "image", "picture" -> "photo";
            case "video" -> "video";
            default -> "all";
        };
    }

    private static String normalizeSuffix(String suffix, String fileName, String objectKey) {
        String value = suffix;
        if (value == null || value.isBlank()) {
            String source = fileName != null && !fileName.isBlank() ? fileName : objectKey;
            if (source != null) {
                int dot = source.lastIndexOf('.');
                if (dot >= 0 && dot < source.length() - 1) {
                    value = source.substring(dot + 1);
                }
            }
        }
        if (value == null) {
            return "";
        }
        value = value.toLowerCase(Locale.ROOT);
        return value.startsWith(".") ? value.substring(1) : value;
    }

    private String findFileName(long fileId) {
        synchronized (cache) {
            for (CachedFiles cached : cache.values()) {
                for (MediaFilesListItemInfoData item : cached.files()) {
                    if (item.getFileId() == fileId) {
                        return item.getFileName();
                    }
                }
            }
        }
        return "media-" + fileId;
    }

    private void invalidateCache() {
        synchronized (cache) {
            cache.clear();
        }
    }

    private MediaModels.MediaListResponse emptyList(
            String deviceSn,
            String fileType,
            int startIndex,
            int pageSize,
            String message,
            boolean sdkReady
    ) {
        return new MediaModels.MediaListResponse(
                Instant.now().toString(),
                sdkReady,
                message,
                deviceSn,
                fileType,
                startIndex,
                pageSize,
                startIndex,
                0,
                false,
                List.of()
        );
    }

    private static String sizeLabel(long size) {
        if (size < 1024) {
            return size + " B";
        }
        double kb = size / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(Locale.ROOT, "%.1f MB", mb);
        }
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String describeError(com.dji.flighthubsdk.bean.FlightHubError error) {
        if (error == null) {
            return "未知错误";
        }
        StringBuilder text = new StringBuilder();
        text.append(error.getErrorCode());
        if (error.getServerCode() != 0) {
            text.append("，serverCode=").append(error.getServerCode());
        }
        if (error.getServerMessage() != null && !error.getServerMessage().isBlank()) {
            text.append("，").append(error.getServerMessage());
        }
        return text.toString();
    }

    private static String shortMessage(Throwable error) {
        if (error == null) {
            return "";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
