# mock-frontend-sdk

让业务前端「按平台配置」决定哪些接口走 mock：浏览器 SDK（`installMockClient`）+ Vite 插件（`mockPlatformPlugin`）+ 一份 `mock.config.json`。
零运行时依赖，纯 ESM，Node ≥ 18。

安全前提（v1.1 起）：**默认不拦截**。只有同时满足「显式 `enabled: true` + 开发许可 + 平台没有下发 `enabled: false`」才会改写请求；生产构建默认把 SDK 整段剔除。

## 5 步接入

```bash
# 0) 平台侧先有规则：mockctl rules <project> --env dev
```

1. **生成配置（推荐）**——在项目根目录跑，路径清单直接来自平台真实规则：

   ```bash
   <repo>/mock-platform/bin/mockctl frontend init <projectCode> --env dev --out .
   ```

   生成 `mock.config.json` 并打印下面 2/3 步的可复制片段。手写也行，但字段名要对得上（见下表）。

2. **安装 SDK**（未发布 npm，走本地 `file:` 路径）：

   ```bash
   npm i -D file:/path/to/mock-platform/mock-frontend-sdk
   ```

3. **接 Vite 插件**（dev 代理 + 生产剔除，替掉手写 `server.proxy`）：

   ```js
   // vite.config.js
   import { defineConfig } from 'vite';
   import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';

   export default defineConfig({
     plugins: [mockPlatformPlugin({ proxyRulePaths: false })],   // SDK 路线，见「两条路线」
     server: { proxy: { '/api': { target: 'http://你的真实后端', changeOrigin: true } } }
   });
   ```

4. **接入口 SDK**——必须在首个业务请求之前，且只调一次：

   ```js
   // src/main.js
   import { installMockClient } from 'mock-frontend-sdk';
   import mockConfig from 'virtual:mock-platform/config';   // 与代理读同一份 mock.config.json

   const handle = installMockClient(mockConfig);
   ```

   不想用虚拟模块就 `import mockConfig from './mock.config.json'`（需 `resolveJsonModule`）。TypeScript 项目在
   `tsconfig.json` 的 `include` 里加 `"node_modules/mock-frontend-sdk/types/virtual-config.d.ts"`。

5. **自检**（30 秒内确认接上了）：

   ```js
   console.table(handle.getStatus());
   await handle.ready;                    // 平台首屏答案到齐（超时后按本地 paths 继续）
   handle.getStatus().enabled === true;   // false 时看 blockedReason / lastError
   ```

   浏览器 Network 里被 mock 的请求路径是 `/mock/<projectCode>/...`，响应头带 `X-Mock-Result: HIT`。

## 两条路线（选一，别叠）

| | 插件路线（`mockPlatformPlugin()` 默认） | SDK 路线（`mockPlatformPlugin({ proxyRulePaths: false })` + `installMockClient`） |
| --- | --- | --- |
| 谁改写请求 | Vite dev server 按 `paths` 代理 | 浏览器按平台实时下发的路径改写 |
| 覆盖通道 | 同源全部通道（含 SSE / sendBeacon / worker） | 仅 `fetch` / `XHR`；其它通道继续打真实后端 |
| 路径来源 | 本地 `mock.config.json`（新增规则要改文件或重启） | 平台实时下发（后台加规则即生效） |
| mock MISS | 仍是平台 404，回不到真实后端 | 自动回退真实后端（`fallbackOn404` 默认开） |

两边同时开会让 SDK 的回退请求又被插件代理回平台，等于没有回退。因此按上表二选一：
需要「按平台实时路径 + MISS 回退」走 SDK 路线；需要「零代码、覆盖所有通道」走插件路线并把路径写进文件。

## 配置字段

| 字段 | 默认 | 作用 |
| --- | --- | --- |
| `enabled` | `false` | 总开关。`false` 时其余字段只做校验，不安装任何拦截。 |
| `projectCode` | `''` | 平台项目 code，决定改写后的 `/mock/{code}/...` 前缀。 |
| `envCode` | `''` | 环境 code，随请求带 `X-Mock-Env`；`handle.setEnv()` 可热切。 |
| `paths` | `[]` | 精确路径与通配（`/api/pay/**`、`/api/orders/{id}`）混写即可，SDK 会分组。 |
| `excludePaths` | `[]` | 优先级最高，命中即透传真实后端。 |
| `platformBase` | `''`（同源） | 留空即同源；配 Vite 插件时同源最省事（浏览器不跨域）。 |
| `refreshIntervalMs` | `30000` | 拉平台配置的间隔；`0` 表示只用本地 `paths`。 |
| `fallbackOn404` | `true` | mock MISS（404 或 `X-Mock-Result: MISS`）自动回退真实后端。 |
| `devGuards` | `true` | 开发许可校验总开关；关掉等于放弃生产保护。 |
| `allowedHosts` | `[]` | 除 loopback 外允许拦截的 host（联调域名/局域网 IP，精确匹配）。 |
| `allowedOrigins` | `[]` | 允许按 pathname 改写的跨域 origin（默认跨域绝对 URL 一律不动）。 |
| `forwardSensitiveHeaders` | `false` | `false` 时 `Authorization`/`Cookie`/`X-API-Key` 等不发往平台。 |
| `configToken` | `''` | 平台 `MOCK_CLIENT_CONFIG_TOKEN` 的只读 token，走 `X-Mock-Client-Token`。 |
| `waitForPlatform` | `true` | 首屏等平台答案，避免 ready 之前的请求绕过 mock。 |
| `readyTimeoutMs` | `1500` | 上者的等待上限（硬顶 10000ms），超时后按本地 `paths` 起。 |

## 为什么会 / 不会拦截

只有这三条同时成立才改写：`enabled: true` → 通过开发许可 → 平台没有说 `enabled: false`。

开发许可（`resolveDevPermission`）按顺序判定，任一命中即放行，否则关闭并给出 `blockedReason`：

1. 打包标记 `__MOCK_FE_SDK_DEV__ === true`（Vite 插件在 dev 注入，`vite build` 注入 `false`）；
2. 页面 host 是 loopback（`localhost` / `127.x` / `::1` / `*.localhost`）；
3. 页面 host 在 `allowedHosts` 里；
4. 都不满足 → 不拦截（`devGuards: false` 才跳过本节）。

生产误发的三道防线，任意一道生效都不会劫持线上流量：`vite build` 默认把 `mock-frontend-sdk`
alias 到 no-op 模块（`productionStrategy: 'strip'`）；即使 SDK 仍在包里，`__MOCK_FE_SDK_DEV__=false`
让它空转；即使有人手工开启，非 loopback 域名也会被开发许可拦下。

### 拦截矩阵

| 通道 | SDK 拦截 | Vite 插件代理 | 说明 |
| --- | --- | --- | --- |
| `fetch` / `XMLHttpRequest`（含 axios、superagent、axios-retry） | ✅ | ✅ | 改写为 `/mock/{code}{path}` 并带 `X-Mock-Env`。 |
| `sendBeacon`、`<img>`/`<script>`、表单提交 | ❌ | ✅（同源且命中 `paths`） | SDK 不接管这些入口，需要时走代理。 |
| SSE / `EventSource` | ❌ | ✅（同源命中 `paths`） | 长连接请确认代理未缓冲响应。 |
| `WebSocket`、`ws://` | ❌ | 需 `server.proxy` 加 `ws: true` | 平台侧当前也没有 WS mock。 |
| Web Worker / Service Worker 内的请求 | ❌ | ✅（同源命中 `paths`） | worker 作用域拿不到主线程的 wrapper。 |
| 跨域绝对 URL（如 `https://api.other.com/x`） | ❌（除非写进 `allowedOrigins`） | ❌ | 只按 pathname 判定会误劫持第三方，故默认不动。 |

## 观测与排障

完整错误码索引（`CORS_ORIGIN_NOT_ALLOWED` / `MOCK_CLIENT_TOKEN_*` / `MISSING_ENV` / `ENV_NOT_FOUND` /
`NO_RULE`+条件 miss / `PRODUCTION_ENVIRONMENT` / `LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED` 以及 SDK 的
`blockedReason`）见 [`../docs/mock-client-errors.md`](../docs/mock-client-errors.md)：每条含现象、原因、可复制的处置与验证命令。
403 响应体里的 `remediation` 数组是同一份结论的摘要。最小可跑示例见 [`examples/basic-vite/`](examples/basic-vite/)。

`handle.getStatus()` 返回 `enabled / requestedEnabled / blockedReason / devReason / source /
paths / patterns / platformDisabled / pendingFirstRefresh / lastError / lastRefreshAt / stats`。
`stats` 里是 `rewritten`、`fallbacks`、`crossOriginSkipped`、`sensitiveHeadersStripped`。

- 控制台只有一批 `warnOnce` 提示，不刷屏：平台关闭、拉取失败回退、跨域跳过、host 被拦。
- 拉配置失败：本地 `paths` 继续可用并记 `lastError`；但若此前已收到 `enabled: false`，SDK 会**保持关闭**，
  不会拿本地 `paths` 兜底。这个锁是粘性的：`setEnv()` / `setProject()` / `updateConfig()` 都不会解除它，
  只有平台重新答 `enabled: true`，或你显式调用 `handle.clearPlatformLock()`（平台长时间不可用、又确实想用
  本地 `paths` 时）才会回到本地白名单；下一次平台应答会重新接管。
- `403 CORS_ORIGIN_NOT_ALLOWED`：响应体已给出 `allowedOrigins` 与 `hint`。本地模式下任意 loopback
  端口都被放行；非 loopback 域名要把 origin 加进平台 `MOCK_CORS_ALLOWED_ORIGINS`（不要用 `*`，
  带 cookie 的跨域 `*` 浏览器本来就拒）。
- `401 MOCK_CLIENT_TOKEN_INVALID` / `403 MOCK_CLIENT_TOKEN_NOT_CONFIGURED`：平台开了只读 token。
  接了 Vite 插件时把 token 放 `mock.config.json` 的 `configToken`，由插件在服务端补
  `X-Mock-Client-Token`，浏览器侧不需要知道它。
- 报 `ESM file cannot be loaded by require`：本包是 ESM-only。项目 `package.json` 没有
  `"type": "module"` 时把配置文件改名为 `vite.config.mjs`（`mockctl frontend init` 会自动提醒这一条）。
- 规则不命中：`bin/mockctl frontend check <project> --env <env>` 打印 SDK 会看到的原始答案；
  `bin/mockctl probe` 直接打 `/mock` 看 `X-Mock-Result` 与 `missReason`。

## 匹配粒度（条件规则最容易踩）

平台按 **path + method** 命中规则；命中后再比 headers/query/body 条件。条件不满足是 `MISS`
（`missReason: QUERY_MISMATCH`），不是「这条 path 不该 mock」。因此同一条 path 上并存条件规则时，
请把 `fallbackOn404` 留成 `true`（默认）——SDK 会在 MISS 时把原始请求交给真实后端，避免把普通请求打成 404。
路径粒度见上表 `paths`：`/api/pay` 只匹配该 path，`/api/pay/*` 匹配下一段，`/api/pay/**` 匹配任意深度；
根级通配（`/**`、`/*`、`/{env}/**`）无论 SDK 还是插件都直接拒绝。

## 测试

```bash
cd mock-frontend-sdk && npm test        # node --test，无第三方依赖
```
