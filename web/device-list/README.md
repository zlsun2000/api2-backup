# 设备列表页面（旧版独立页面）

> 新版平台已迁移到 `frontend/` 下的 Vue 3 框架，本目录仅保留早期的独立静态页面作为参考，
> 不再由 Spring Boot 服务提供访问。

零依赖的设备列表页面，使用本地示例数据展示无人机与机场设备。

## 功能

- 本地示例数据（8 台设备，含无人机与机场）
- 按在线状态筛选：全部 / 在线 / 离线，并显示各状态数量
- 关键字搜索：名称、型号、SN、所属区域
- 筛选结果为空时展示空状态，可一键清除筛选

## 独立运行

```bash
python3 -m http.server 8000 --directory web/device-list
```

浏览器访问 <http://localhost:8000>。也可以直接双击 `web/device-list/index.html` 打开。

## 文件说明

| 文件 | 说明 |
| --- | --- |
| `index.html` | 页面结构 |
| `styles.css` | 页面样式与响应式布局 |
| `data.js` | 本地示例设备数据 |
| `filters.js` | 状态 + 关键字筛选逻辑（浏览器 / Node 通用） |
| `app.js` | 渲染、筛选交互、空状态切换 |

## 校验筛选逻辑

```bash
node -e "
const { DEVICES } = require('./web/device-list/data.js');
const { filterDevices, getStatusCounts } = require('./web/device-list/filters.js');
console.log(getStatusCounts(DEVICES));
console.log(filterDevices(DEVICES, { status: 'offline' }).length);
"
```
