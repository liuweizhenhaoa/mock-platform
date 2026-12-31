# mock-frontend-sdk

让业务前端「按平台配置」决定哪些接口走 mock：浏览器 SDK（`installMockClient`）+ Vite 插件（`mockPlatformPlugin`）+ 一份 `mock.config.json`。
零运行时依赖，纯 ESM，Node ≥ 18。1.2.0 起包内自带 `npx mock-frontend-sdk` 接入脚手架（`init` / `check`）与版本升级提示。

安全前提（v1.1 起）：**默认不拦截**。只有同时满足「显式 `enabled: true` + 开发许可 + 平台没有下发 `enabled: false`」才会改写请求；生产构建默认把 SDK 整段剔除。

## 一键接入（npx 脚手架，1.2.0+）

```bash
# 在业务前端项目根目录：生成 mock.config.json + 对应框架代理模板
npx mock-frontend-sdk init --project PAY --env dev --framework vite --route sdk
#   Next.js： --framework next    生成 mock.proxy.mjs + mock.next.config.mjs
#   Webpack： --framework webpack 生成 mock.webpack.proxy.cjs

# 校验配置，并对比平台 GET /api/mock-client/sdk 声明的最新版本给出升级命令
npx mock-frontend-sdk check
npx mock-frontend-sdk check --strict   # SDK 过期或低于最低支持版本时退出码 1（适合 CI）
```

- `init` 平台可达时按 `/api/mock-client/config` 的真实路径清单生成（只读 token 用 `--token` 传入并写入 `configToken`）；平台不可达或 `enabled=false` 时回退 `--paths`（缺省 `/api/**`）或 `--offline` 完全离线。已有同名且内容不同的文件默认跳过，`--force` 覆盖；`--json` 输出机器可读结果。
- `check` 读取 `mock.config.json` 并按 SDK 自身 `validateConfig` 校验；已装版本从 `node_modules/mock-frontend-sdk/package.json` 读取（或 `--sdk-version`），与平台声明比较输出 `up-to-date` / `outdated` / `unsupported` / `missing` / `unknown`；平台不可达时不会误报「已是最新」。
- 未发布公共 npm 时：已通过 `file:` / 内部私服安装后直接 `npx mock-frontend-sdk ...`；未安装时用 `node <repo>/mock-platform/mock-frontend-sdk/bin/cli.mjs init ...`。平台端对应的浏览器入口在管理台「前端接入」页「一键接入与 SDK 版本」卡片。
- 退出码：`0` 成功；`1` `check` 校验失败（或 `--strict` 下过期/低于最低版本）；`2` 用法、目录、平台鉴权（401/403）或读写错误。

## 5 步接入（手工接入 / 需要定制时）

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
   window.__mock.case();                  // 当前 Case 选择（source: session / config / none）
   ```

   浏览器 Network 里被 mock 的请求路径是 `/mock/<projectCode>/...`，响应头带 `X-Mock-Result: HIT`；
   选中 Case 时请求头带 `X-Mock-Case`，业务代码不需要知道它。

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
| `enabled` | `false` | 总开关，必须显式 `true` 才包装 `fetch`/XHR。`false` 或未写时其余字段只做校验，原生 `fetch`/XHR 保持原样、不注入任何 mock 头。 |
| `projectCode` | `''` | 平台项目 code，决定改写后的 `/mock/{code}/...` 前缀。 |
| `envCode` | `''` | 环境 code，随请求带 `X-Mock-Env`；`handle.setEnv()` 可热切。 |
| `caseName` | `''` | 本地选中的 Case，随请求带 `X-Mock-Case`；留空即平台默认兜底。每人改自己这一行。 |
| `cases` | `{}` | 按接口指定 Case：`{"POST /api/pay": "card-declined"}`，优先于 `caseName`。 |
| `paths` | `[]` | 精确路径与通配（`/api/pay/**`、`/api/orders/{id}`）混写即可，SDK 会分组。 |
| `excludePaths` | `[]` | 优先级最高，命中即透传真实后端。 |
| `platformBase` | `''`（同源） | 留空即同源；配 Vite 插件时同源最省事（浏览器不跨域）。 |
| `refreshIntervalMs` | `30000` | 拉平台配置的间隔；`0` 表示只用本地 `paths`。 |
| `fallbackOn404` | `true` | mock MISS（404 或 `X-Mock-Result: MISS`）自动回退真实后端。 |
| `devGuards` | `true` | 开发许可校验总开关；关掉等于放弃生产保护。 |
| `allowedHosts` | `[]` | 除 loopback 外允许拦截的 host（联调域名/局域网 IP，精确匹配，不支持通配；`mock.corp.test` 不会放行 `evil-mock.corp.test`）。 |
| `allowedOrigins` | `[]` | 允许按 pathname 改写的跨域 origin（默认跨域绝对 URL 一律不动）。 |
| `forwardSensitiveHeaders` | `false` | `false` 时 `Authorization`/`Cookie`/`X-API-Key` 等不发往平台。 |
| `configToken` | `''` | 平台 `MOCK_CLIENT_CONFIG_TOKEN` 的只读 token，走 `X-Mock-Client-Token`。 |
| `waitForPlatform` | `true` | 首屏等平台答案，避免 ready 之前的请求绕过 mock。 |
| `readyTimeoutMs` | `1500` | 上者的等待上限（硬顶 10000ms），超时后按本地 `paths` 起。 |

## 接口多 Case（切 Case 不改业务代码）

同一个接口（method + path）在平台上配多条规则 = 多个 Case：一条**默认兜底**（无额外条件），若干条**条件 Case**
（优先按 Query/Body 里的业务字段，也可按来源 IP）。业务代码永远只调真实接口，一个 header 都不写——
切 Case 是「调试环境」的事，不该进代码。

SDK 只负责把「你选了哪个 Case」变成内部请求头 `X-Mock-Case`，平台用现有的 header 条件 + priority 认领它
（约定：带 Case 条件的规则 `priority` 高于兜底，默认兜底 `priority: 0`、Case 规则 `10`）。因此阶段 1
**后端零改动**，`mockctl` 与后台的规则模型照旧。

三种切法，按「影响半径」从小到大：

```jsonc
// 1) 只影响你自己：mock.config.json 改一行，同事的文件不动
{ "projectCode": "PAY", "envCode": "dev", "caseName": "card-declined", "paths": ["/api/pay/**"] }
```

```js
// 2) 只影响当前浏览器标签页：控制台点一下，写 sessionStorage，刷新仍在
window.__mock.case('card-declined');                 // 全局切
window.__mock.case('POST /api/pay', 'risk-hold');    // 只钉这一个接口
window.__mock.case();                                // 看当前选择（global / byEndpoint / file / source）
window.__mock.clear();                               // 回到 mock.config.json 的取值
handle.setCase('timeout-500');                       // 同一个 API 的编程入口（别名）
handle.getStatus().caseSelection;                    // source: 'session' | 'config' | 'none'
```

```text
3) 顺序场景（一次调用依次返回不同响应）继续用平台的 responseSequence，不需要 Case。
```

优先级：**本标签页的接口级覆盖 > 本标签页的全局覆盖 > `mock.config.json` 的 `cases` > `caseName` > 平台兜底**。
接口键写 `METHOD PATH`（`POST /api/pay`）或只写路径（`/api/pay/**`，任意方法），路径支持 `*`、`**`、`{id}`，
与平台规则同一套语法；显式方法的键比 `ANY`/纯路径键优先，长的比短的优先。

硬约束（都有单测和 `scripts/verify-frontend-cases.sh` 兜底）：

- 两条路线都带得上：SDK 路线由浏览器加头；插件路线由 dev server 代理按请求实时加头，
  所以改 `mock.config.json` 的 `caseName` / `cases` **不用重启**，下一条请求就生效（`/mock/**` 入口不会被
  代理覆写，浏览器里的 `window.__mock.case()` 优先）。
- Case 名必须是 ASCII 的 `[A-Za-z0-9][A-Za-z0-9._:-]{0,63}`，因为它要作为 HTTP 头值发送；写 `超时` 会在
  加载配置时就报可操作的错误，而不是在 `fetch()` 里抛 `Invalid header value`。含换行的值直接拒绝（防头注入）。
- 选择只存 `sessionStorage`（`mock-frontend-sdk:case`），**不进 localStorage**：新标签页、同事的机器、
  CI 都拿不到你的覆盖，`mock.config.json` 才是团队共享的那份。
- 没选中 Case 就完全不发 `X-Mock-Case`，平台按兜底规则回答；开发许可不通过时既不改写也不发头，
  `setCase()` 无法绕过守卫；`vite build` 默认剔除后产物里既没有 `X-Mock-Case` 也没有 `window.__mock`。

### 调试浮窗（不写代码、不开控制台也能切）

SDK 真正拦截时会懒加载 `src/panel.js`，在页面右下角挂一个 `Mock 开 · declined` 的小浮钮。点开就是
这个环境真实的 Case 目录（来自平台下发的 `interfaces[].cases[]`，不是本地猜的）：

- **环境切换**：下拉换 `envCode`，换完立刻重拉配置，不用重启 dev server。
- **接口搜索 + 每个接口的 Case 下拉**：只有平台标了 `switchable` 的 Case 可点；按 Query/Body 业务字段
  命中的 Case 会写成「按 query 命中 · 点不了」并置灰，避免承诺一个点不动的 Case。
  只读 `X-Mock-Case` 却没命名 Case 的规则（条件写成 `*`、或 `exists` / `contains` / `regex`）同样置灰，
  并按它真实的读法写成「按 X-Mock-Case 任意值 命中，点不了」——它既不是一个可点的 Case，也**不是**
  「没选 Case 时就是它」的默认兜底（不带 Case 头的请求根本到不了它）。判定与平台运行时回显 `X-Mock-Case`
  用的是同一处实现，所以 `*` 不会作为 Case 名下发；旧平台仍下发 `name:"*"` 时这里也会被当作不可点处理。
  读法按匹配器的说法写成中文：`任意值`（存了 `*`）、`只要头存在`、`包含 del`、`完全相等 declined`、
  `正则匹配 ^dec`——**包含与完全相等不是一回事**，legacy 头条件是包含，所以一个更长的标记值也算同一个
  Case 命中，结构化 `equals` 则必须整值相等。
- **这套中文词表只有一个来源**：`src/marker-labels.js`（`mock-frontend-sdk/marker-labels`）。浮窗只消费
  `markerReadingText()`，管理台 Case 行的条件 chip 用一张同名镜像表，`frontend/src/utils/endpointCases.test.js`
  逐键比对并在两侧各渲染一遍算子矩阵——在这里改一个词，管理台的构建会红，两个界面不会各说各话。
- **复制按钮**：把 `window.__mock.case("POST /api/pay", "declined")` 粘进同事控制台，复现你现在的选择。
- **最近命中**：读平台回的证据头（`X-Mock-Result` / `X-Mock-Rule-Id` / `X-Mock-Case` /
  `X-Mock-Match-Mode` / `X-Mock-Trace-Id`），显示「谁答的」。你选了 `declined` 而平台按兜底回答时，
  这里会写「你选了 declined（没生效）」——切没切过去，不用靠肉眼看 body。反过来，legacy 头规则是按
  「包含」匹配的：你选 `my-declined-2`、平台回显 `declined`，那是同一个 Case 在答，这里写
  「case declined · 你选的 my-declined-2 按包含命中」，不会当成切换失败。

浮窗只在「SDK 实际拦截」时出现：`productionStrategy: 'strip'`（默认）的产物里没有这段代码，
`guard` 保留代码但运行时不挂载，非本机 host 也不会挂（`scripts/verify-frontend-sdk-build.sh` 有断言）。
想临时收起来：`window.__mock.panel(false)`（只影响当前标签页，刷新后回到你上次展开的状态）。

## 为什么会 / 不会拦截

只有这三条同时成立才改写：`enabled: true` → 通过开发许可 → 平台没有说 `enabled: false`。

开发许可（`resolveDevPermission`）按顺序判定，任一命中即放行，否则关闭并给出 `blockedReason`：

1. 打包标记 `__MOCK_FE_SDK_DEV__ === true`（Vite 插件在 dev 注入，`vite build` 注入 `false`）；
2. 页面 host 是 loopback（`localhost` / `127.x` / `::1` / `*.localhost`）；
3. 页面 host 在 `allowedHosts` 里；
4. 都不满足 → 不拦截（`devGuards: false` 才跳过本节）。

生产误发的三道防线，任意一道生效都不会劫持线上流量：`vite build` 默认把 `mock-frontend-sdk`
alias 到 no-op 模块（`productionStrategy: 'strip'`，no-op 入口是第一层防线）；即使 SDK 仍在包里，
`__MOCK_FE_SDK_DEV__=false` 让它空转（`productionStrategy: 'guard'`）；即使有人手工改成 `allow`，
也不会注入 `__MOCK_FE_SDK_DEV__=true`，非 loopback 域名仍被开发许可拦下，只有 loopback 或
`allowedHosts` 精确命中才可能生效。

运行期环境守卫的接入契约：

- **未显式 `enabled: true` 不包装**：`installMockClient` 不改 `window.fetch` / `XMLHttpRequest`，
  业务请求与代码里自己写的 `fetch` 原样发出；`updateConfig({ enabled: false })` 会立刻恢复原生实现。
- **非 mock 域 / 跨域请求 no-op 放行**：未命中 `paths`/平台路径、origin 不在 `allowedOrigins`、或已是
  `/mock/...` 的请求不重写 URL、不注入 `X-Mock-Env` / `X-Mock-Case`，原 method/headers/body 发往真实后端
  或第三方，只累计 `stats.crossOriginSkipped`。
- **实测门禁**：`scripts/verify-frontend-sdk-prod-guard.sh` 按文档从零建最小工程，分别跑 dev 命中、
  生产构建不拦截抓包、运行期守卫（关闭 enabled / 跨域放行）。

### 拦截矩阵

| 通道 | SDK 拦截 | Vite 插件代理 | 说明 |
| --- | --- | --- | --- |
| `fetch` / `XMLHttpRequest`（含 axios、superagent、axios-retry） | ✅ | ✅ | 改写为 `/mock/{code}{path}` 并带 `X-Mock-Env`；选中 Case 时再带 `X-Mock-Case`。 |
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
paths / patterns / platformDisabled / pendingFirstRefresh / lastError / lastRefreshAt / caseSelection / stats`。
`stats` 里是 `rewritten`、`fallbacks`、`crossOriginSkipped`、`sensitiveHeadersStripped`、`caseHeaders`。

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
