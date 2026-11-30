# 苍穹星链无人机管理平台

无人机管理平台前后端框架。平台名称由「前缀 + 核心词」随机组合生成，当前品牌为 **苍穹·星链**。

数据看板已接入本机部署的 DJI FlightHub 底座：机场与飞机的在线/离线数量、设备位置均通过 FlightHub SDK 实时读取，不使用演示数据。

## 技术栈

| 端 | 技术 |
| --- | --- |
| 前端 | Vue 3 + TypeScript + Vite + Vue Router + Leaflet |
| 后端 | Java 17 + Spring Boot 3.4 |
| 设备 SDK | DJI FlightHub SDK 3.3.5（本地 `libs/m2` 离线仓库） |
| 地图 | Leaflet + 高德栅格瓦片 |

## 目录结构

```text
.
├── frontend/                     # Vue 前端
│   ├── src/
│   │   ├── api/                  # 后端接口封装（platform / dashboard）
│   │   ├── components/           # 顶部导航、AI Copilot、设备地图、页面占位组件
│   │   ├── config/navigation.ts  # 顶部导航配置
│   │   ├── router/               # 7 个模块路由
│   │   ├── styles/main.css       # 全局样式与数据看板样式
│   │   └── views/                # 页面，数据看板已接入 SDK
│   └── vite.config.ts            # 9090 端口 + /api 代理
├── src/main/java/com/example/drone/
│   ├── Application.java          # Spring Boot 启动类
│   ├── config/WebConfig.java     # 接口跨域配置
│   ├── dashboard/                # FlightHub SDK 初始化、设备统计、定位订阅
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
| `GET /api/platform/info` | 平台名称、品牌、版本 |
| `GET /api/auth/me` | 当前登录账号（mock：`admin`） |
| `GET /api/health` | JSON 健康检查 |
| `GET /health` | 纯文本 `UP`，供部署探活 |

查看真实统计数据：

```bash
curl -s http://127.0.0.1:8081/api/dashboard/overview
curl -s http://47.119.187.177:9090/api/dashboard/overview
```

## 页面模块

| 路由 | 页面 | 状态 |
| --- | --- | --- |
| `/dashboard` | 数据看板 | 已接入真实 SDK 数据与地图 |
| `/devices` | 设备管理 | 框架占位 |
| `/cockpit` | 驾驶舱 | 框架占位 |
| `/wayline-editor` | 航线编辑器 | 框架占位 |
| `/tasks` | 任务管理 | 框架占位 |
| `/sei-osd` | SEI 与 OSD | 框架占位 |
| `/media` | 媒体管理 | 框架占位 |
