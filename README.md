# 苍穹星链无人机管理平台

无人机管理平台前后端框架。平台名称由「前缀 + 核心词」随机组合生成，当前品牌为 **苍穹·星链**。

数据看板已接入本机部署的 DJI FlightHub 底座：机场与飞机的在线/离线数量、设备位置均通过 FlightHub SDK 实时读取，不使用演示数据。设备管理模块进一步提供设备拓扑树、设备详情、机场/飞机状态快照、OSD 遥测与变更记录，并订阅设备与拓扑变更事件。

驾驶舱模块通过 `cloudapi2-frontend-component` 的 `FH2.loadCockpit` 接入实时画面、飞行状态与地图，并在 TopBar、主画面 leftToolbar 各注入一个自定义按钮，点击后打开自建遥测抽屉。航线管理模块通过后端 FlightHub SDK 查询航线库，通过前端 `WaylineEditor` 完成航线新建、编辑与保存。

## 技术栈

| 端 | 技术 |
| --- | --- |
| 前端 | Vue 3 + TypeScript + Vite + Vue Router + Leaflet |
| 后端 | Java 17 + Spring Boot 3.4 |
| 设备 SDK | DJI FlightHub SDK 3.3.5（本地 `libs/m2` 离线仓库） |
| 前端组件 | DJI Cloud API 2 `paas.js` / `WaylineEditor` |
| 地图 | Leaflet + 高德栅格瓦片；驾驶舱与航线的三维地图由 FH2 / Cesium 提供 |

## 目录结构

```text
.
├── frontend/                     # Vue 前端
│   ├── src/
│   │   ├── api/                  # 后端接口封装（platform / dashboard / devices / waylines / agent / media）
│   │   ├── components/           # 顶部导航、AI 飞行助手（AiCopilot）、设备地图、拓扑树
│   │   ├── composables/          # 外部脚本 / 样式 / 全局对象加载工具
│   │   ├── config/fh2.ts         # FH2 地址、token 与航线 SDK 资源路径
│   │   ├── config/navigation.ts  # 顶部导航配置
│   │   ├── router/               # 7 个模块路由
│   │   ├── styles/main.css       # 全局样式、数据看板 / 设备 / 驾驶舱 / 航线样式
│   │   ├── types/fh2.d.ts        # FH2、Cockpit、WaylineEditor 全局类型声明
│   │   └── views/                # 页面，媒体库 / AI Agent 已接入真实 SDK 与 MCP
│   └── vite.config.ts            # 9090 端口 + /api、/ws 代理
├── src/main/java/com/example/drone/
│   ├── Application.java          # Spring Boot 启动类
│   ├── agent/                    # AI Agent：MCP SSE 客户端、LLM 规划、白名单/Schema 校验、确认执行
│   ├── config/WebConfig.java     # 接口跨域配置
│   ├── dashboard/                # FlightHub SDK 初始化、设备统计、定位订阅
│   ├── devices/                  # 设备拓扑、详情、状态快照、OSD 与变更事件
│   ├── media/                    # 媒体库：SDK 列表 / 预签名下载 / 批量删除
│   ├── waylines/                 # 航线库列表与详情查询
│   ├── platform/                 # 平台信息 / 登录账号 / 探活接口
│   └── flight/                   # 飞行领域模型占位
├── config/settings.yaml          # 机型与飞行参数
├── config/mcp_sse_token.txt      # 本机 MCP SSE Token（已 gitignore）
├── config/agent_llm.yml          # 本机 LLM 凭据（已 gitignore）
├── libs/m2/                      # 离线 Maven 仓库（DJI SDK）
└── web/device-list/              # 上一版独立设备列表页面（历史参考）
```

## 端口约定

| 服务 | 端口 | 说明 |
| --- | --- | --- |
| 前端 Vite | **9090** | 对外访问入口 |
| 后端 Spring Boot | 8081 | 8080 已被环境占用，仅本机访问，由前端代理 `/api` |

## 启动

### 1. 启动后端

```bash
mvn clean package
java -jar target/drone-platform.jar
```

SDK 的 Linux native 库已打包在 jar 内，启动时由 `JniLibraryLoader` 自动加载，无需额外配置 `java.library.path`。

AI Agent 需要两份本机密钥，均已在 `.gitignore` 中排除：

| 文件 / 环境变量 | 用途 |
| --- | --- |
| `config/mcp_sse_token.txt` 或 `AGENT_MCP_TOKEN` | dji-cloud-api MCP SSE 的 Bearer Token |
| `config/agent_llm.yml` 或 `AGENT_LLM_API_KEY` / `AGENT_LLM_AUTH_TOKEN` | Anthropic 兼容 LLM（默认 `deepseek-flash`）凭据 |

MCP 地址默认是 K8s 稳定 Service `http://10.43.106.219:8080/pf-devkit/ai-plugin/mcp`，可用 `AGENT_MCP_BASE_URL` 覆盖；LLM 地址与模型可用 `AGENT_LLM_BASE_URL` / `AGENT_LLM_MODEL` 覆盖。

AI Copilot 默认开启（`agent.enabled=true`，页面右下角浮窗随之挂载）；设置 `AGENT_ENABLED=false` 启动可临时关闭，此时不读取 MCP 工具、不调用任何 LLM 接口。`/api/agent/health` 可查看 MCP 连接与工具加载时间。

### 2. 启动前端

```bash
npm install --prefix frontend
npm run dev --prefix frontend
```

浏览器访问：

- 本机：<http://127.0.0.1:9090/>
- ECS 公网：<http://47.119.187.177:9090/>

前端开发服务已配置 `host: 0.0.0.0`、`port: 9090`，并将 `/api` 代理到 `http://127.0.0.1:8081`。

生产构建：

```bash
npm run build --prefix frontend
npm run preview --prefix frontend
```

## 数据看板

### 数据来源

后端启动时完成 FlightHub SDK 初始化：

1. 加载 JNI；
2. 注入 HTTP / WebSocket 鉴权头；
3. 初始化 SDK 并获取 `Workspace`；
4. 通过 `DeviceManageModule.getDeviceList` 拉取真实设备拓扑；
5. 对每台机场 / 飞机订阅 OSD 定位推送，并在关闭时取消订阅。

默认连接本机已部署的底座网关：

| 配置 | 默认值 | 环境变量 |
| --- | --- | --- |
| 网关地址 | `http://47.119.187.177` | `FH_SDK_ADDRESS` |
| 网关端口 | `30812` | `FH_SDK_PORT` |
| 通知 WebSocket | `ws://47.119.187.177:30812/openapi/v0.9/notification/ws/v1/notifications` | `FH_SDK_NOTIFICATION` |
| 鉴权头 | `user_id: paas_test` | `FH_SDK_AUTH_HEADER_KEY` / `FH_SDK_AUTH_HEADER_VALUE` |
| 是否启用 | `true` | `FH_SDK_ENABLED` |

### 统计口径

- **机场**：`device_class` 为 `airport` 或 `dock` 的设备，包含机场及底座拓扑中的 Dock 类设备。
- **飞机**：`device_class` 为 `drone` 的设备。
- **不统计**：`base_station` 等其它设备。
- 在线/离线状态直接取 SDK 设备列表中的实时状态；每个请求都会重新拉取设备列表，前端每 10 秒自动刷新。
- 坐标来自机场 `DockOsdModule.listenDockLocation` 与飞机 `DroneOsdModule.listenAircraftLocation`。离线设备若没有历史定位，会在设备列表中显示“位置未知”，不会伪造坐标。
- 飞机与机场同址时，地图标记会轻微错开展示，避免完全重叠。

### 地图

前端使用 Leaflet 渲染地图，使用高德栅格瓦片。规则如下：

- 机场：方形标记；
- 飞机：圆形标记；
- 离线设备：灰色标记；
- 有定位的设备自动缩放至可视范围，点击标记可查看名称、SN、坐标和在线状态。

### 接口

| 接口 | 说明 |
| --- | --- |
| `GET /api/dashboard/overview` | 机场/飞机在线离线统计、设备列表、经纬度、SDK 状态 |
| `GET /api/devices/topology` | 设备拓扑树、设备列表、`listenId` 与 SDK 状态 |
| `POST /api/devices/refresh` | 立即重新拉取设备拓扑 |
| `GET /api/devices/{sn}` | 设备详情（`getDeviceDetailInfo`） |
| `GET /api/devices/{sn}/snapshot` | 机场/飞机状态快照（`getDockDeviceStatus` / `getDroneDeviceStatus`） |
| `GET /api/devices/{sn}/osd` | 实时 OSD 字段与 OSD 变更记录 |
| `GET /api/devices/events` | 设备、拓扑与在线状态事件（`limit`、`sn` 可选） |
| `GET /api/platform/info` | 平台名称、品牌、版本 |
| `GET /api/auth/me` | 当前登录账号（mock：`admin`） |
| `GET /api/health` | JSON 健康检查 |
| `GET /health` | 纯文本 `UP`，供部署探活 |

查看真实统计数据：

```bash
curl -s http://127.0.0.1:8081/api/dashboard/overview
curl -s http://47.119.187.177:9090/api/dashboard/overview
```

## 设备管理

### 拓扑与设备

设备管理页面使用 `DeviceManageModule.getDeviceList` 拉取真实拓扑，按 `parentSns` 构建树。当前底座返回 7 台设备，与模拟器一致：

| 类型 | SN | 说明 |
| --- | --- | --- |
| 机场 | `PFVL9YICNIJGOR` | Dock 3，在线，子设备 `PFHSQC5144CS57B1O4N7` |
| 机场 | `PF7W94LO325C3J` | Dock 3，离线，子设备 `PFF28DQ9CBCJK9N0YBOU` |
| 机场 | `PFSXYOHYAU48X8` | Dock 4，离线，父级 `PFWD1HNL9U8P0Q` |
| 飞机 | `PFHSQC5144CS57B1O4N7` | M4TD，在线 |
| 飞机 | `PFF28DQ9CBCJK9N0YBOU` | M4TD，离线 |
| 飞机 | `PFTO6PE33Q3R5MRVGFQ7` | M5TD，离线，父级 `PFWD1HNL9U8P0Q` |
| 基站 | `PFWD1HNL9U8P0Q` | O4 地面站，拓扑中作为网关节点展示 |

### 事件订阅

后端启动后订阅两个全局事件，并在日志打印 `listenId`：

```text
设备变更订阅成功：listenWorkspaceDeviceChanged listenId=0
拓扑变更订阅成功：listenDeviceTopoChanged listenId=0
```

页面左侧底部同样展示两个 `listenId`。设备上下线由 `listenDockOnlineStatus` / `listenDroneOnlineStatus` 记录，收到事件后会触发拓扑刷新。

### OSD 与变更记录

- 机场：位置、供电、气象、网络、存储、充电、舱盖、机场模式。
- 飞机：位置、电池、姿态、速度、飞行模式、风速。
- 后端对 OSD 字段保存最近值，值发生变化时写入有界变更队列；`GET /api/devices/{sn}/osd` 同时返回当前字段与最近变更。
- 页面每 3 秒刷新一次 OSD 与事件，每 10 秒刷新一次拓扑。

### 事件验收

在模拟器上停止并启动飞机（`PFHSQC5144CS57B1O4N7`）后，后端在 3 秒内收到并记录：

```text
ONLINE_CHANGE  PFHSQC5144CS57B1O4N7  设备离线
ONLINE_CHANGE  PFHSQC5144CS57B1O4N7  设备上线
```

可通过接口复查：

```bash
curl -s http://47.119.187.177:9090/api/devices/topology
curl -s http://47.119.187.177:9090/api/devices/PFHSQC5144CS57B1O4N7/osd
curl -s "http://47.119.187.177:9090/api/devices/events?limit=20"
```

## 驾驶舱

驾驶舱页面为 `/cockpit`，使用 `cloudapi2-frontend-component` 的 FH2 驾驶舱：

- 加载顺序：`paas.js` → `initConfig` → `initNotifyCenter` → `loadMap` → `loadCockpit`；
- 容器沿用官方要求的 DOM ID 与类名（`#cockpit-app-container`、`#map-app-global` 等），显式设置宽高；
- 离开路由时调用 `FH2.destroyCockpit()`，并取消 `cockpit:mounted` 订阅；
- 加载完成后不再保留透明遮罩，保证驾驶舱画面和工具栏可点击。

### FH2 地址与鉴权

配置集中在 `frontend/src/config/fh2.ts`：

| 配置 | 默认值 | 环境变量 |
| --- | --- | --- |
| 前端服务 | `http://47.119.187.177` | `VITE_FH2_FRONT_HOST` |
| 后端接口 | `http://47.119.187.177:30812` | `VITE_FH2_SERVER_HOST` |
| 通知 WebSocket | `ws://47.119.187.177:30812/openapi/v0.9/notification/ws/v1/notifications` | `VITE_FH2_WSS_URL` |
| 演示 JWT | 底座自带 demo token | `VITE_FH2_TOKEN` |
| 租户用户 | `paas_test` | `VITE_FH2_USER_ID` |

页面加载前会把 token 写入 `localStorage['x-user-token']`，SDK 请求同时携带 `X-User-Token` 与 `user_id`。生产环境请通过 `VITE_FH2_TOKEN` 注入正式登录 token。

### 自定义按钮

`loadCockpit` 的 `cockpitConfig` 中注入两处按钮：

| 位置 | 配置路径 | 按钮 | 自定义内容 |
| --- | --- | --- | --- |
| 顶栏 TopBar | `modules.topBar.features.customButtons` | 任务简报 | 打开自建抽屉，展示机场/飞机在线状态、实时 OSD 字段与最近 OSD 变更 |
| 主画面 leftToolbar | `modules.mainLive.features.footerItems.customButtons` | 飞行检查 | 打开同一抽屉，内容标注来源为 leftToolbar |

抽屉数据来自自建后端 `/api/devices/{sn}/snapshot` 与 `/api/devices/{sn}/osd`，每 3 秒刷新，不修改驾驶舱内部 DOM。顶栏“航线规划”入口通过 `waylinePlanUrl` 指向 `/wayline-editor`。

## 航线管理

航线管理页面为 `/wayline-editor`（别名 `/waylines`），左侧为航线库抽屉，右侧为 `WaylineEditor` 编辑器。

### 航线库列表

后端 `GET /api/waylines` 通过 FlightHub SDK 的 `WaylineManageModule.getWaylineList` 查询航线，返回分页、类型中文标签、机型和更新时间；`GET /api/waylines/{id}` 返回 KMZ 统计（航点数量、距离、时长、起飞点等）。

| 接口 | 说明 |
| --- | --- |
| `GET /api/waylines?page=1&pageSize=20` | 航线库分页列表 |
| `GET /api/waylines/{waylineId}` | 航线详情与 KMZ 统计 |

当前底座航线库已播种 3 条航点航线（苍穹星链演示航线、深圳湾海岸巡检航线、南山科技园航拍航线），页面上可直接看到列表并点击“修改”。

### 新建与修改

- 航线库抽屉点击“＋ 新建航线”：调用 `WaylineEditor.create({ centerPoint })` 进入规划；
- 点击列表卡片“修改 →”：调用 `WaylineEditor.render('edit', { waylineId })` 加载对应 KMZ；
- 保存事件 `wayline-save` / `wayline-creation-saved` 触发后自动刷新航线列表；
- `WaylineEditor` 为自包含 SDK：先同步加载 Cesium.js，再加载 `index.js`；`hostUrl`、`runtimeDepsBasePath`、`map.env.cesiumBaseUrl` 均已配置；
- 同一页面只保留一个编辑器实例，离开路由时调用 `destroy()`。

航线 SDK 资源来自底座：

```text
http://47.119.187.177/paasjs-demo/sdk-runtime/cesium/Cesium.js
http://47.119.187.177/paasjs-demo/sdk-runtime/cesium/Widgets/widgets.css
http://47.119.187.177/paasjs-demo/wayline-edit-sdk/index.js
http://47.119.187.177/paasjs-demo/wayline-edit-sdk/index.css
```

验收接口：

```bash
curl -s http://47.119.187.177:9090/api/waylines
curl -s http://47.119.187.177:9090/api/waylines/3bf0db37-0a95-46c4-85a9-0f91f7f478d2
```

## 任务管理

任务管理页面为 `/tasks`，对应后端 `/api/tasks`。数据来自 FlightHub SDK 的航线任务与任务事件推送，支持列表、状态筛选、创建立即任务、查看详情与状态轨迹、暂停/恢复，以及飞行记录回放。

### 接口

| 接口 | 说明 |
| --- | --- |
| `GET /api/tasks?page=1&pageSize=10&status=2&status=3` | 分页任务列表，`status` 可重复；未传 `sn` 时后端自动按当前设备拓扑补齐 |
| `POST /api/tasks` | 创建任务，立即任务传 `taskType: 1`，创建后由底座自动下发执行 |
| `GET /api/tasks/{taskId}` | 任务详情 |
| `GET /api/tasks/{taskId}/events` | 任务状态事件轨迹 |
| `POST /api/tasks/{taskId}/pause` | 暂停任务 |
| `POST /api/tasks/{taskId}/resume` | 恢复任务 |

创建请求示例：

```bash
curl -s -X POST http://47.119.187.177:9090/api/tasks \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "演示立即任务",
    "waylineId": "3bf0db37-0a95-46c4-85a9-0f91f7f478d2",
    "dockSn": "PFVL9YICNIJGOR",
    "droneSn": "PFHSQC5144CS57B1O4N7",
    "taskType": 1,
    "rthAltitude": 100,
    "minBatteryCapacity": 20
  }'
```

任务状态：`0 待开始 → 2 执行中 → 3 已暂停 → 2 执行中`，以及 `4 已终止`、`5 成功`、`8 部分执行`、`9 准备中`、`10 起飞排队中`。

### 前端行为

- 列表按“全部 / 待开始 / 执行中 / 已暂停 / 已结束”筛选，每 4 秒静默刷新；
- 暂停/恢复按钮使用 `actionLocks` + `busyTaskId` 双重锁定，每个操作只发一次请求；请求成功后轮询任务详情，直到进入预期状态（暂停 `3`、恢复 `2`）或超时；
- 详情面板展示航点进度、RTH 高度、电量阈值、断点续飞与任务事件时间线；
- 每个任务卡片上的“暂停 / 恢复 / 飞行记录”按钮仅在对应状态可用，避免误操作；
- 立即任务不一定推送 `WaylineTaskEvent`，后端在详情/列表轮询与暂停/恢复操作时对比状态并补记 `status` / `pause` / `resume` 事件，保证状态轨迹可用。

### 飞行记录回放

飞行记录使用自包含组件 `FlyDataReplay`：先同步加载 Cesium.js，再加载 `fly-data-sdk/index.js`，`taskId` 传任务 UUID，`hostUrl` 为底座前端地址，`api` 使用 `X-User-Token` + `user_id` 鉴权。

```text
http://47.119.187.177/paasjs-demo/fly-data-sdk/index.js
http://47.119.187.177/paasjs-demo/fly-data-sdk/index.css
http://47.119.187.177/paasjs-demo/sdk-runtime/cesium/Cesium.js
```

回放层使用固定 DOM 骨架（`#wayline-header`、`.project-details`、`.right-micro-app`、`.maps-micro-app`、`#map-app-global`、`#fly-data-app-container`），关闭回放或离开路由时调用 `destroy()`。

底座在任务进入执行态时就生成轨迹记录（`/atc/api/v1/flight-tasks/records/track2`），因此 `recordAvailable` 在 `2/3/4/5/6/7/8` 状态下为 `true`，“飞行记录”按钮不再强制等待终态。

## SEI 与 OSD

页面为 `/sei-osd`，对应后端 `/api/sei` 与 WebSocket `/ws/sei`。后端通过 FlightHub SDK 拉取 WHEP 直播流，订阅 `ArSeiInfo` / `FovSeiInfo`，同时订阅 OSD（位置、姿态、云台、电量、速度、倍率），合并后推送到前端。

### 接口与推送

| 接口 / 地址 | 说明 |
| --- | --- |
| `POST /api/sei/start` | 启动直播并订阅 SEI / OSD，可传 `droneSn`、`dockSn`、`payloadIndex`；传 `demo:true` 改为内置录制航线演示回放 |
| `POST /api/sei/stop` | 停止订阅并释放全部 listenId |
| `GET /api/sei/status` | 会话状态、回调计数、码流帧数与 SEI NAL 计数、FOV / 倍率 |
| `GET /api/sei/demo/frame/{index}` | 演示回放逐帧卫星画面（JPEG）：按该帧 SEI 位姿从真实 Bing 瓦片重采样成像 |
| `ws://<host>:9090/ws/sei` | 前端 WebSocket，消息类型 `sei` / `osd` / `status` |

WebSocket 消息：

- `sei`：相机位姿（`poseYaw/posePitch/poseRoll`）、来源（`poseSource=sei|osd|demo`）、FOV（`hFovDeg/vFovDeg`）、来源（`fovSource=sei|osd-zoom|default|demo`）、飞机/相机坐标；`fallback=true` 表示码流暂无 SEI，本条由 OSD 推算；`demo=true` 表示本条来自内置录制航线，并附带 `demoFrameIndex` / `demoFrameUrl`（与当前 SEI 对应的卫星画面帧，480×270）；
- `osd`：飞机位置与姿态、云台、模式、电量、速度、机场坐标，`intervalMs` 用于频率对照；
- `status`：会话状态与回调计数；演示回放时另带 `demo`、`demoProgress`（本轮 0–1）、`demoLoop`（已循环轮次）。

### 直播协议桥

底座当前返回 `url_type:"srs"` 的 WHEP 地址，SDK 会把它映射为 SRS provider 导致 `AddChannel` 失败。后端启动本地协议桥（默认 `127.0.0.1:18080`），仅改写 `pf-live` 的 start / update-token 响应为 `agora`，使 SDK 走 WHEP 通道，其余请求透传：

```yaml
live-stream-bridge-enabled: ${FH_SDK_LIVE_BRIDGE_ENABLED:true}
live-stream-bridge-port: ${FH_SDK_LIVE_BRIDGE_PORT:18080}
live-stream-bridge-url-type: ${FH_SDK_LIVE_BRIDGE_URL_TYPE:agora}
```

### 前端可视化

- Cesium `Viewer` 默认关闭内置底图，卫星瓦片统一经**后端同源代理** `/api/imagery/{bing|esri|gaode}/{z}/{x}/{y}` 加载（`ImageryProxyController`，服务器出口拉取 + 24 小时浏览器缓存 + 进程内 LRU），避免浏览器直连外网瓦片时的 CORS / 网络受限导致深色地球；
- 底图优先级：先 Bing Aerial（WGS84 / Web 墨卡托，后端把 `z/x/y` 换算成 quadkey，与 SEI 经纬度严格对齐），连续 6 次瓦片请求失败或 provider 构造异常时自动回退 Esri World Imagery，再回退高德卫星（GCJ-02，存在偏移但可用），全部失败保留深色地球；卫星层通过 `UrlTemplateImageryProvider` + `WebMercatorTilingScheme` 加载，`baseLayer:false` 避免叠加低分辨率离线地图；
- 程序化绘制机身、四臂与旋翼；
- 相机三轴：前向红、右向绿、上向蓝，长度 9 m；
- 视锥：由 `poseYaw/posePitch/poseRoll` 与 `hFovDeg/vFovDeg` 计算 NED→ENU 方向，4 条棱边 + 远平面闭环，长度可在 20–220 m 调整；
- 贴地四边形：以相机**相对高度**（离地高度，不叠加机场海拔）对四条视锥射线与椭球面求交，4 个交点齐全时绘制；场景没有地形、卫星影像贴在椭球面高度 0 上，因此飞机、相机、四边形与底图同处一个基准面，四边形真正贴地而不会整体悬空约 106 m（机场海拔）；四边形抬高 0.6 m 避免与影像 z-fighting；
- 飞行轨迹：飞机移动超过 1.5 m 时追加轨迹点，最多保留 500 点；
- WebSocket 断线自动重连；面板同时展示 SEI / OSD 推送频率、间隔与最后更新时间，OSD 间隔在 1.5–3 秒时标记“符合约 2 秒一更”。

### 降级与数据来源

飞机停靠机场时码流可能不带 SEI NAL，此时 `seiCount=0`，后端按 OSD 频率推送合成本位姿帧：优先使用“飞机航向 + 云台姿态”，云台未推送时使用飞机姿态；FOV 优先 `FovSeiInfo`，缺失时按 M4TD 广角 84°×50° 与相机倍率缩放。前端明确标注“OSD 合成 / OSD 降级 / 默认广角”，不冒充真实 SEI。飞行中码流携带 SEI 后自动切回 `poseSource=sei`。

为便于定位“回调为 0”的原因，后端通过 `subscribeLiveStream` 统计原始码流帧数与 NAL 类型：`frameCount` 为收到的帧数，`seiNalCount` 为检测到的 H.264 SEI NAL（类型 6）数量，`seiNalPreview` 保留首个 SEI NAL 的十六进制前缀。当前模拟器（模拟O4N7 / 模拟JGOR）的 WHEP 码流实测持续收到帧（约 20 fps），但 NAL 类型只有 5/7/8（IDR/SPS/PPS），`seiNalCount=0`，因此 `ArSeiInfo` / `FovSeiInfo` 不会回调；此时 SEI 降级数据中的位姿、FOV 仍为非零，界面和诊断字段会明确标注来源。

### 演示回放（录制航线）

模拟器码流不含 SEI NAL，真实订阅无法产生 `ArSeiInfo` / `FovSeiInfo` 回调。为完整演示“卫星底图 + SEI 位姿 + 视锥”，后端内置一条**确定性录制航线**（`SeiDemoTrack`），不依赖任何码流：

- 轨迹：围绕机场基准点（默认取 `DashboardService` 最近一次机场 OSD 坐标，缺失时依次回退无人机坐标、深圳兜底）的椭圆巡线，东西半径 320 m、南北半径 220 m、相对机场高 100 m 上下摆动 ±12 m，机头沿切线、云台相对机头前视 12°、俯仰 −42°±8°，100 ms 采样，共 1200 帧 / 120 秒循环；
- 推送：`SeiOsdService` 每 100 ms 包装一帧 `sei`（约 10 Hz），每 2 秒包装一帧 `osd`（模式 `DEMO_REPLAY`，电量/速度/机场坐标齐全），每秒刷新一次 `status`；
- 逐帧卫星画面：`SatelliteFrameRenderer` 按每帧 SEI 的相机位姿（位置 + 云台 yaw/pitch/roll + 84°×50° FOV），把真实 **Bing** 卫星瓦片（与前端底图同一瓦片源，`SOURCE="bing"`）按“视线与地平面求交 → Web 墨卡托反查 → 双线性采样”重采样成 480×270 的相机画面，帧号与 SEI 样本一一对应；录制按**最高画质**（JPEG quality 1.0，单帧约 100–125 KB）编码，演示启动时后台 8 线程预取航线覆盖的 196 片 z=18 瓦片，帧结果 LRU 缓存 1200 帧（整轮），单帧渲染约 70–150 ms；
- 兼容：演示会话走独立计时器，不触碰真实 SDK 订阅；`POST /api/sei/stop` 可立即退出演示并恢复真实链路；
- 前端：`/sei-osd` 打开即自动启动演示，banner 显示“第 N 轮 X%”，右侧新增「模拟相机画面 · 卫星图逐帧」面板，与 SEI 同步逐帧播放卫星画面（上一帧加载完成后再切帧，避免请求堆积）；同时把当前帧作为纹理实时贴到地图上的**贴地四边形**内（工具面板「相机画面」可关）。贴图**不用** Entity 多边形（`ImageMaterialProperty` 只能按包围盒做仿射/旋转映射，而相机画面到地面是透视投影，近处压缩、远处拉伸，必然与底图地物错位）；改为自建 `Primitive` + 24×14 细分网格：每个网格顶点按画面归一化坐标 `(u,v)` 求出对应的地面交点并写入对应的 ST，三角面片足够密时透视畸变可忽略，贴图里的地物与 Bing 底图逐点对应；边缘 ST 收到 0.9999，规避 Cesium 图片材质 `fract(repeat*st)` 在 ST=1 处折回造成的 1 像素接缝。纹理使用**常驻的 `Cesium.Texture`**：每帧把解码完成的 `Image` 通过 `copyFrom` 拷入同一 GPU 纹理，网格每帧重建但复用该纹理，不经过 1×1 白色占位纹理，逐帧更新不闪白；黄色边框改用独立 Polyline 常驻绘制；无纹理时回退黄色半透明多边形填充；卫星底图默认开启（Bing Aerial，工具面板「卫星底图」可关），便于观察黄框相机画面与卫星底图的叠加效果。Cesium 同时在全景卫星底图上回放飞机、三轴、视锥与轨迹。

### 验收

```bash
# 真实订阅（模拟器无 SEI 时为 OSD 降级合成）
curl -s -X POST http://47.119.187.177:9090/api/sei/start
curl -s http://47.119.187.177:9090/api/sei/status
# 演示回放
curl -s -X POST http://47.119.187.177:9090/api/sei/start -H 'Content-Type: application/json' -d '{"demo":true}'
curl -s http://47.119.187.177:9090/api/sei/status   # demo=true, demoProgress, demoLoop
# 逐帧卫星画面（index 0–1199，与 SEI 的 demoFrameIndex 对应）
curl -s -o frame.jpg http://47.119.187.177:9090/api/sei/demo/frame/128
# 观察 sei / osd 消息类型、intervalMs、poseSource / fovSource 与 demoFrameUrl
```

## AI Agent

页面右下角的「AI Copilot」浮窗即 AI 飞行助手。数据链路：

```text
自然语言 → LLM（Anthropic 兼容 deepseek-flash）→ 结构化计划
        → 工具白名单 + 参数 Schema 校验 → 对话框展示计划
        → 人工确认整份计划 → 按依赖顺序 tools/call
        → 每步状态经 /ws/agent 实时回传 → 失败即停
```

### 安全与执行约束

- **规划阶段不调用业务工具**：`POST /api/agent/chat` 只读取 MCP `tools/list`，不会触发任何 `tools/call`；
- 计划采用 LLM 返回的严格 JSON，后端用 `AgentToolPolicy` 做白名单、action 白名单与 JSON Schema 参数校验，校验失败会重试一次并降级为安全的基础查询计划；
- 白名单共 30 个 `fh_*` 工具，删除、起飞、返航、急停、指点飞行等标记为 **HIGH** 风险；
- 计划状态为 `PENDING_CONFIRM` 时前端只展示“确认并执行 / 取消计划”，确认接口才会启动执行线程；
- 高风险步骤执行前进入 `WAITING_CONFIRM`，必须再调用单步确认接口，15 分钟未确认视为失败；
- 工具调用按 `dependsOn` 拓扑排序执行，任一步失败即把剩余步骤标记为未执行并停止；
- 执行结果含 `success=false` 时同样视为失败，避免把 MCP 业务错误当成成功。

### 执行结果汇报

- 计划结束（成功 / 失败 / 取消）前，后端会把各步骤的真实结果交给 LLM 生成一段中文汇报，写入 `PlanView.report`，并以 `done` 事件消息推送；
- LLM 汇报失败时自动回退为确定性结构化摘要（整体状态 + 每步工具、成功/失败、结果或错误摘要），取消的执行则不调用 LLM；
- 前端收到终态后会在对话里补一条 AI 汇报气泡（每份计划只播报一次）；失败时后端先广播的 `step` 短错误事件不会抢先播报，等带 `report` 的 `done` 事件到达后只展示完整汇报；计划执行期间还会每 2 秒轮询 `GET /api/agent/plans/{planId}` 兜底，WebSocket 断线也能拿到终态与汇报；
- 每一步的完整结果仍保留在计划卡片的「执行结果」折叠区，可展开查看原始 JSON。

### 接口与推送

| 接口 / 地址 | 说明 |
| --- | --- |
| `POST /api/agent/chat` | 生成计划，只读 MCP 工具元数据 |
| `GET /api/agent/plans/{planId}` | 查询计划与全部步骤状态 |
| `POST /api/agent/plans/{planId}/confirm` | 人工确认整份计划并开始执行 |
| `POST /api/agent/plans/{planId}/steps/{stepId}/confirm` | 高风险步骤单独确认 |
| `POST /api/agent/plans/{planId}/cancel` | 取消计划 |
| `GET /api/agent/tools` | 白名单工具与 Schema 摘要 |
| `GET /api/agent/health` | MCP 连接状态 |
| `ws://<host>:9090/ws/agent` | 计划与步骤进度事件（`plan` / `step` / `awaiting_confirm` / `done`） |

### 验收

```bash
# 1. 生成计划（此步不会调用任何业务工具）
curl -s -X POST http://47.119.187.177:9090/api/agent/chat \
  -H 'Content-Type: application/json' \
  -d '{"message":"先列出当前设备，再查询在线机场的实时状态"}'

# 2. 在页面确认计划，或调用 confirm 接口
curl -s -X POST http://47.119.187.177:9090/api/agent/plans/<planId>/confirm

# 3. 轮询计划：步骤按依赖顺序从 PENDING → RUNNING → SUCCESS
curl -s http://47.119.187.177:9090/api/agent/plans/<planId>
```

页面验收路径：打开右下角 AI Copilot → 输入“列出媒体库中的照片” → 检查计划卡片包含工具名、参数、风险等级和依赖 → 点击“确认并执行” → 观察每步状态与执行结果。高风险计划在 `WAITING_CONFIRM` 时只显示“确认执行此步骤”，不点击则不会调用工具。

## 媒体库

媒体库页面路由 `/media`，后端直接使用 FlightHub SDK 的 `workspace.getMediaServiceModule()`：

| 接口 | 说明 |
| --- | --- |
| `GET /api/media?deviceSn=&fileType=all\|photo\|video&startIndex=&pageSize=` | 媒体列表，游标为 `startIndex` / `nextIndex` |
| `GET /api/media/devices` | 筛选用设备选项（来自 SDK 设备拓扑） |
| `GET /api/media/{fileId}/download` | SDK 预签名下载地址 |
| `POST /api/media/delete` | 批量删除，body `{"fileIds":[1,2]}`，单次最多 100 个 |

- 列表先由 SDK 分页拉取再按图片/视频本地过滤，设备筛选下推到 SDK，保证“图片 / 视频”与“设备”筛选叠加仍准确；
- 预览使用 SDK 返回的预签名 URL，图片与视频均直接播放；
- 下载通过预签名 URL 打开，文件名由存储侧 `response-content-disposition` 决定；
- 批量删除调用 SDK `deleteMediaFiles`，删除前前端二次确认，删除后清空 SDK 列表缓存并刷新。

验收步骤：

1. 打开 <http://47.119.187.177:9090/media>，确认列表出现 2 条媒体（1 张图片、1 个视频）；
2. 切换“图片 / 视频”与设备下拉，列表与总数随之变化；
3. 点击任一卡片预览图片或视频；
4. 点击“下载”保存文件；
5. 勾选 1–2 个文件 → “批量删除” → 确认后列表刷新。删除不可恢复，演示环境请保留示例媒体。

## 页面模块

| 路由 | 页面 | 状态 |
| --- | --- | --- |
| `/dashboard` | 数据看板 | 已接入真实 SDK 数据与地图 |
| `/devices` | 设备管理 | 已接入拓扑树、设备详情、状态快照、OSD 与变更事件 |
| `/cockpit` | 驾驶舱 | 已接入 FH2 实时画面、飞行状态与两处自定义按钮 |
| `/wayline-editor` | 航线管理 | 已接入航线库列表、新建与修改 |
| `/tasks` | 任务管理 | 已接入任务列表、创建、详情、暂停/恢复与飞行记录回放 |
| `/sei-osd` | SEI 与 OSD | 已接入直播订阅、WebSocket 推送与 Cesium 视锥可视化 |
| `/media` | 媒体库 | 已接入 SDK 列表筛选、游标翻页、图片/视频预览、下载与批量删除 |
