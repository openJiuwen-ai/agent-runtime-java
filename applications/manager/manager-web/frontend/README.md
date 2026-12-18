# JiuwenClaw Manager Web

Claw Manager 管理面 Web 前端。技术栈与 `jiuwenclaw/web` 完全对齐：

- React 18 + TypeScript + Vite
- Tailwind CSS（基于 CSS 变量的 JiuwenClaw 设计系统，dark/light 双主题）
- Zustand（轻量状态管理）
- react-i18next（zh / en）
- 极简自研 hash 路由（避免引入 react-router 额外体量，保持与已有项目一致的零依赖风格）

## 功能

1. **总览**：Manager / Manager-WS 健康状态、实例数、在线服务数（来自 `/api/health`、`/api/manager-ws/status`、`/api/v1/instances`）。
2. **服务组网**：分组卡片展示每个组网实例的 Gateway 在线状态，经 Manager WebSocket 心跳刷新（`/api/v1/instances`）。
3. **模型模板**：`/api/v1/model-templates` 的全量 CRUD（含 model_type、tags、参数 JSON 编辑）。
4. **扩展配置模板**：`/api/v1/extension-config-templates` 的全量 CRUD（钩子配置 JSON 编辑）。
5. **实例策略**：进入某个实例后，对默认模板映射 / 全局 / 服务 / Agent 四级策略做 CRUD。

## 统一入口启动

```bash
cd applications/manager/manager_web
npm install
npm run build
cd ../../..
.venv/bin/manager-web \
  --host 127.0.0.1 --port 5273 \
  --dist applications/manager/manager_web/dist \
  --user-web-target http://127.0.0.1:5173 \
  --gateway-ws-target http://127.0.0.1:19000 \
  --gateway-http-target http://127.0.0.1:19002
```

5273 是唯一外部入口：`/auth`、`/user`、`/manager` 由 Manager SPA 提供。
普通用户登录后由 `/user` 先调用 `POST /api/v1/user-console/active-cluster` 写入 Cookie `cluster_id`，再跳转 `/chat/`。
生产 nginx 按该 Cookie 动态反代到实例 `gateway_host`（空则回退 `MANAGER_WEB_*_TARGET`）；用户面为独立全局入口。
`/api` 转发 Manager Server，`/idp` 转发 Identity Center；`/ws`、`/gateway-api`、`/file-api`、`/share-api` 同理动态选 Gateway。
独立的 `/gateway-api` 前缀用于避免与 Manager `/api/v1/*` 冲突。Vite 本地仍为静态 `MANAGER_WEB_*_TARGET` 代理。

`npm run dev` 仍可用于单独调试 Manager 前端；集成验证应使用上面的统一入口。

可通过 `.env.local` 覆盖：

```
VITE_API_BASE=/api
```

## 构建

```bash
npm run build
```

生成的静态产物在 `dist/`，可直接由 Claw Manager 反向代理或 Nginx 托管。
