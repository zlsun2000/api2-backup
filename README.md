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
│   │   ├── api/                  # 后端接口封装（platform / dashboard / devices / waylines）
│   │   ├── components/           # 顶部导航、AI Copilot、设备地图、拓扑树、页面占位组件
│   │   ├── composables/          # 外部脚本 / 样式 / 全局对象加载工具
│   │   ├── config/fh2.ts         # FH2 地址、token 与航线 SDK 资源路径
│   │   ├── config/navigation.ts  # 顶部导航配置
│   │   ├── router/               # 7 个模块路由
│   │   ├── styles/main.css       # 全局样式、数据看板 / 设备 / 驾驶舱 / 航线样式
│   │   ├── types/fh2.d.ts        # FH2、Cockpit、WaylineEditor 全局类型声明
│   │   └── views/                # 页面，数据看板 / 设备 / 驾驶舱 / 航线已接入 SDK
│   └── vite.config.ts            # 9090 端口 + /api 代理
├── src/main/java/com/example/drone/
│   ├── Application.java          # Spring Boot 启动类
│   ├── config/WebConfig.java     # 接口跨域配置
│   ├── dashboard/                # FlightHub SDK 初始化、设备统计、定位订阅
│   ├── devices/                  # 设备拓扑、详情、状态快照、OSD 与变更事件
│   ├── waylines/                 # 航线库列表与详情查询
│   ├── platform/                 # 平台信息 / 登录账号 / 探活接口
│   └── flight/                   # 飞行领域模型占位
├── config/settings.yaml          # 机型与飞行参数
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

## 页面模块

| 路由 | 页面 | 状态 |
| --- | --- | --- |
| `/dashboard` | 数据看板 | 已接入真实 SDK 数据与地图 |
| `/devices` | 设备管理 | 已接入拓扑树、设备详情、状态快照、OSD 与变更事件 |
| `/cockpit` | 驾驶舱 | 已接入 FH2 实时画面、飞行状态与两处自定义按钮 |
| `/wayline-editor` | 航线管理 | 已接入航线库列表、新建与修改 |
| `/tasks` | 任务管理 | 框架占位 |
| `/sei-osd` | SEI 与 OSD | 框架占位 |
| `/media` | 媒体管理 | 框架占位 |
