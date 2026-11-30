# 苍穹星链无人机管理平台

无人机管理平台前后端框架。平台名称由「前缀 + 核心词」随机组合生成，当前品牌为 **苍穹·星链**。

本阶段只搭建整体页面框架：顶部导航、登录账号、AI Copilot 悬浮入口与 7 个空白业务页面，页面数据后续逐步填充。

## 技术栈

| 端 | 技术 |
| --- | --- |
| 前端 | Vue 3 + TypeScript + Vite + Vue Router |
| 后端 | Java 17 + Spring Boot 3.4 |
| 设备 SDK | DJI FlightHub SDK 3.3.5（本地 `libs/m2` 离线仓库） |

## 目录结构

```text
.
├── frontend/                     # Vue 前端
│   ├── src/
│   │   ├── api/                  # 后端接口封装
│   │   ├── components/           # 顶部导航、AI Copilot、页面占位组件
│   │   ├── config/navigation.ts  # 顶部导航配置
│   │   ├── router/               # 7 个模块路由
│   │   ├── styles/main.css       # 全局样式
│   │   └── views/                # 7 个空白业务页面
│   └── vite.config.ts            # 9090 端口 + /api 代理
├── src/main/java/com/example/drone/
│   ├── Application.java          # Spring Boot 启动类
│   ├── config/WebConfig.java     # 接口跨域配置
│   ├── platform/                 # 平台信息 / 登录账号 / 探活接口
│   └── flight/                   # 飞行领域模型占位
├── config/settings.yaml          # 机型与飞行参数
├── libs/m2/                      # 离线 Maven 仓库（DJI SDK）
└── web/device-list/              # 上一版独立设备列表页面（暂未接入新框架）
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

## 页面模块

| 路由 | 页面 |
| --- | --- |
| `/dashboard` | 数据看板 |
| `/devices` | 设备管理 |
| `/cockpit` | 驾驶舱 |
| `/wayline-editor` | 航线编辑器 |
| `/tasks` | 任务管理 |
| `/sei-osd` | SEI 与 OSD |
| `/media` | 媒体管理 |

## 后端接口

| 接口 | 说明 |
| --- | --- |
| `GET /api/platform/info` | 平台名称、品牌、版本 |
| `GET /api/auth/me` | 当前登录账号（mock：`admin`） |
| `GET /api/health` | JSON 健康检查 |
| `GET /health` | 纯文本 `UP`，供部署探活 |
