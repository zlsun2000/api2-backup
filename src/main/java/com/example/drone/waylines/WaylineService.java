package com.example.drone.waylines;

import com.dji.flighthubsdk.bean.FlightHubError;
import com.dji.flighthubsdk.bean.GetWaylineDetailResult;
import com.dji.flighthubsdk.bean.GetWaylineListParam;
import com.dji.flighthubsdk.bean.GetWaylineListResult;
import com.dji.flighthubsdk.bean.WaylineDetailKmzData;
import com.dji.flighthubsdk.bean.WaylineListItemResult;
import com.dji.flighthubsdk.bean.WaylineListPaginationResult;
import com.dji.flighthubsdk.core.WaylineManageModule;
import com.dji.flighthubsdk.core.Workspace;
import com.example.drone.dashboard.DashboardService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 通过 FlightHub SDK 读取航线库。
 *
 * <p>航线的新建与修改由前端 WaylineEditor SDK 直接提交到底座，本服务只负责列表和详情查询，
 * 供自建航线库页面展示。</p>
 */
@Service
@DependsOn("dashboardService")
public class WaylineService {

    private static final Logger log = LoggerFactory.getLogger(WaylineService.class);
    private static final long QUERY_TIMEOUT_SECONDS = 20;

    private final DashboardService dashboardService;

    public WaylineService(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    public WaylineModels.WaylineListResponse list(int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(100, Math.max(1, pageSize));
        WaylineManageModule module = waylineModule();

        GetWaylineListParam param = new GetWaylineListParam();
        param.setPage(safePage);
        param.setPageSize(safePageSize);

        CompletableFuture<GetWaylineListResult> future = new CompletableFuture<>();
        module.getWaylineList(param, (error, result) -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
                return;
            }
            if (result == null) {
                future.completeExceptionally(new IllegalStateException("SDK 返回空航线列表"));
                return;
            }
            future.complete(result);
        });

        GetWaylineListResult result = await(future, "查询航线列表");
        WaylineListPaginationResult pagination = result.getPagination();
        List<WaylineListItemResult> items = result.getItems() == null ? List.of() : result.getItems();

        List<WaylineModels.WaylineSummary> summaries = new ArrayList<>();
        for (WaylineListItemResult item : items) {
            if (item == null) {
                continue;
            }
            List<Integer> types = item.getWaylineTypes() == null
                    ? List.of()
                    : List.copyOf(item.getWaylineTypes());
            summaries.add(new WaylineModels.WaylineSummary(
                    item.getWaylineUuid(),
                    item.getWaylineName(),
                    types,
                    typeLabel(types),
                    item.getSize(),
                    item.getDroneType(),
                    safeList(item.getPayloadTypes()),
                    item.getUpdatedAt(),
                    item.isAiWayline(),
                    item.isWithMegaphone(),
                    item.isWithSearchLight()
            ));
        }

        WaylineModels.Pagination pageInfo = pagination == null
                ? new WaylineModels.Pagination(safePage, safePageSize, summaries.size())
                : new WaylineModels.Pagination(
                        pagination.getPage(),
                        pagination.getPageSize(),
                        pagination.getTotal()
                );

        return new WaylineModels.WaylineListResponse(
                Instant.now().toString(),
                true,
                "航线库数据来自 FlightHub SDK",
                pageInfo,
                summaries
        );
    }

    public WaylineModels.WaylineDetailResponse detail(String waylineId) {
        if (waylineId == null || waylineId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "航线 ID 不能为空");
        }
        WaylineManageModule module = waylineModule();
        CompletableFuture<GetWaylineDetailResult> future = new CompletableFuture<>();
        module.getWaylineDetail(waylineId, (error, result) -> {
            if (isFailure(error)) {
                future.completeExceptionally(new IllegalStateException(describe(error)));
                return;
            }
            if (result == null) {
                future.completeExceptionally(new IllegalStateException("SDK 返回空航线详情"));
                return;
            }
            future.complete(result);
        });

        GetWaylineDetailResult result = await(future, "查询航线详情");
        WaylineDetailKmzData kmz = result.getKmzData();

        WaylineModels.WaylineStats stats = new WaylineModels.WaylineStats(
                kmz == null ? -1 : kmz.getWaylineType(),
                kmz == null ? "未知" : typeLabel(List.of(kmz.getWaylineType())),
                kmz == null ? 0 : kmz.getWaylinePointCount(),
                kmz == null ? null : kmz.getDroneType(),
                kmz == null ? List.of() : safeList(kmz.getPayloadTypes()),
                kmz == null ? 0 : kmz.getDuration(),
                kmz == null ? 0 : kmz.getDistance(),
                kmz == null ? 0 : kmz.getSurveyArea(),
                kmz == null ? 0 : kmz.getStartLatitude(),
                kmz == null ? 0 : kmz.getStartLongitude(),
                kmz == null ? 0 : kmz.getStartAltitude(),
                kmz != null && kmz.isAiWayline(),
                kmz != null && kmz.isWithMegaphone(),
                kmz != null && kmz.isWithSearchLight()
        );

        WaylineModels.WaylineDetail detail = new WaylineModels.WaylineDetail(
                result.getWaylineUuid(),
                result.getWaylineName(),
                result.getMd5(),
                result.getUrl(),
                result.getSuffix(),
                result.getUpdatedAt(),
                stats,
                safeMap(result.getEditorWarnings()),
                safeMap(result.getExecuteWarnings())
        );

        return new WaylineModels.WaylineDetailResponse(
                Instant.now().toString(),
                true,
                "航线详情来自 FlightHub SDK",
                detail
        );
    }

    private WaylineManageModule waylineModule() {
        Workspace workspace = dashboardService.workspace();
        if (workspace == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "FlightHub SDK 尚未就绪：" + dashboardService.sdkMessage()
            );
        }
        WaylineManageModule module = workspace.getWaylineManageModule();
        if (module == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "当前底座未提供航线管理模块"
            );
        }
        return module;
    }

    private <T> T await(CompletableFuture<T> future, String action) {
        try {
            return future.get(QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            log.warn("{}超时", action);
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, action + "超时");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, action + "被中断");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            log.warn("{}失败：{}", action, cause.getMessage());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    action + "失败：" + cause.getMessage()
            );
        }
    }

    private boolean isFailure(FlightHubError error) {
        return error != null && !error.isSuccess();
    }

    private String describe(FlightHubError error) {
        return "sdk=" + error.getErrorCode()
                + ", http=" + error.getHttpCode()
                + ", server=" + error.getServerCode()
                + ", device=" + error.getDeviceCode()
                + ", message=" + error.getServerMessage();
    }

    private List<String> safeList(List<String> values) {
        return values == null ? List.of() : List.copyOf(values);
    }

    private Map<String, String> safeMap(Map<String, String> values) {
        return values == null ? Map.of() : new LinkedHashMap<>(values);
    }

    public static String typeLabel(List<Integer> types) {
        if (types == null || types.isEmpty()) {
            return "未知类型";
        }
        List<String> labels = new ArrayList<>();
        for (Integer type : types) {
            if (type == null) {
                continue;
            }
            labels.add(switch (type) {
                // 65535 是底座对未显式声明 waylineType 的航点航线的占位值。
                case 0, 65535 -> "航点航线";
                case 1 -> "面状航线";
                case 2 -> "斜面航线";
                case 3 -> "几何体航线";
                case 4 -> "带状航线";
                case 7 -> "贴近摄影航线";
                case 8 -> "AI 巡逻航线";
                default -> "类型 " + type;
            });
        }
        return labels.isEmpty() ? "未知类型" : String.join(" / ", labels);
    }
}
