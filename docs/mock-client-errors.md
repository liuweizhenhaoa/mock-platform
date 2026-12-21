# 前端接入错误码索引（mock-frontend-sdk / 平台配置接口）

接入 mock 前端时，异常只有三种来源：**平台答了但说了不要 mock**、**请求根本没到平台**、**SDK 自己拒绝干活**。
本页按「响应里能看到的 code / missReason / blockedReason」索引，每条给出：现象 → 原因 → 处置 → 验证。
所有 code 都在服务端或 SDK 源码里定义，改动时会同步本页（`backend/src/main/java/.../security`、
`backend/src/main/java/.../service/HttpMockService.java`、`mock-frontend-sdk/src/`）。

## 0. 30 秒自查顺序

```bash
# 1) 平台活着吗
curl -s http://127.0.0.1:8081/api/health          # 期望 {"status":"UP",...}

# 2) 平台对这个 项目/环境 到底怎么说（这一步的答案决定 SDK 行为）
bin/mockctl frontend check <projectCode> --env <envCode>

# 3) 浏览器里 SDK 实际状态
#    console: window.__mockHandle?.getStatus()  → enabled / blockedReason / lastError / stats
#    当前选了哪个 Case：window.__mock?.case()

# 4) 直接打 mock 入口，看命中与原因
bin/mockctl probe <projectCode> --env <envCode> --path /api/pay/orders --method POST
```

`mockctl status` 一次给出健康、就绪与鉴权模式；管理台左侧「前端接入」页可以直接复制出与本页
判定一致的 `mock.config.json`（路径来自平台真实规则，不用手写）。

---

## A. `401 MOCK_CLIENT_TOKEN_INVALID`

**现象**：`GET /api/mock-client/config` 返回 401，响应体
`{"code":"MOCK_CLIENT_TOKEN_INVALID","message":"前端配置接口的只读 token 缺失或不匹配","hint":"…configToken…"}`。

**原因**：平台设置了 `MOCK_CLIENT_CONFIG_TOKEN`（认证部署的推荐做法），但请求没带
`X-Mock-Client-Token` 或值不一致。浏览器侧**永远不应该**自己带这个头——token 只写在
`mock.config.json` 的 `configToken`，由 Vite 插件在服务端代理时补上。

**处置**：

1. 接了 Vite 插件（推荐）：确认 `mock.config.json` 的 `configToken` 与平台环境变量一致，并重启 dev server。
   插件会同源代理 `/api/mock-client/config`，浏览器看不到 token。
2. SDK 直连平台（`platformBase` 指向跨域地址）：把 `platformBase` 留空改走同源，或改用插件代理。
   不要把 token 写进前端代码或 `.env`——那等于把只读 token 发布到浏览器。
3. 已登录的人（管理台、`mockctl`）不需要 token：带会话 Cookie 即可读，见 `6c02737`。

**验证**：`curl -s -H "X-Mock-Client-Token: $TOKEN" 'http://127.0.0.1:8081/api/mock-client/config?projectCode=X&envCode=dev'` 返回 200；
不带 token 的浏览器请求经插件代理后也返回 200。

## B. `403 MOCK_CLIENT_TOKEN_NOT_CONFIGURED`

**现象**：认证模式（`MOCK_AUTH_ENABLED=true`）下匿名读配置接口返回 403，
`code=MOCK_CLIENT_TOKEN_NOT_CONFIGURED`。

**原因**：平台开了登录，但没有配置只读 token，同时 `MOCK_CLIENT_CONFIG_REQUIRE_TOKEN` 保持默认 `true`。
匿名读取被拒绝，避免把项目 code 与规则路径公开。

**处置**：二选一。

- 设 token（推荐）：`MOCK_CLIENT_CONFIG_TOKEN=<随机串>` 重启后端，并把同一个值写进 `mock.config.json` 的 `configToken`。
- 明确接受公开：`MOCK_CLIENT_CONFIG_REQUIRE_TOKEN=false`。代价是任何能访问平台的人都能枚举「哪些项目接了 mock、mock 哪些路径」。

**验证**：`scripts/verify-frontend-onboarding.sh` 的 auth 模式段落断言了 401/403/会话三种走向。

## C. `403 CORS_ORIGIN_NOT_ALLOWED`

**现象**：浏览器 Network 里预检或实际请求 403，响应体（`application/json;charset=UTF-8`）：

```json
{
  "status": 403,
  "code": "CORS_ORIGIN_NOT_ALLOWED",
  "message": "浏览器 Origin 不在跨域允许列表内，请求已被 CORS 拦截（…）",
  "rejectedOrigin": "http://dev.example.com:8080",
  "configKey": "MOCK_CORS_ALLOWED_ORIGINS",
  "allowedOrigins": ["http://localhost:5173"],
  "loopbackOriginsAllowed": true,
  "remediation": ["…首选：Vite 插件同源代理…", "…确需跨域：把 origin 追加进 MOCK_CORS_ALLOWED_ORIGINS 并重启后端…"],
  "hint": "…",
  "docs": "docs/mock-client-errors.md#c"
}
```

**原因**：页面 origin 不在允许列表内。判定规则（`MockCorsConfigurationSource`）：

| 部署模式 | 允许谁 | 说明 |
| --- | --- | --- |
| 本机免登录模式（`MOCK_AUTH_ENABLED=false`） | `MOCK_CORS_ALLOWED_ORIGINS` + **任意 loopback 端口**（`localhost`、`*.localhost`、`127.x.x.x`、`::1`，端口不限） | 业务前端 dev server 起在 3000/5174/8080 都能直连，不需要改平台配置 |
| 认证模式（`MOCK_AUTH_ENABLED=true`） | 仅 `MOCK_CORS_ALLOWED_ORIGINS` 精确列出的 origin | 生产/共享部署不放开 loopback，避免任何本机页面都能读 |

永不发布 `Access-Control-Allow-Origin: *`：平台响应带 Cookie，凭据模式下通配会被浏览器拒掉，
所以 403 载荷里也**不建议**使用 `*`。

**处置**（按优先级）：

1. **改走同源代理，最省事**：接 Vite 插件 `mockPlatformPlugin()`，它把 `/api/mock-client/config`
   与命中路径代理到平台，浏览器根本不发跨域请求，CORS 白名单不用动。
2. **确实要跨域直连**：把 403 里 `rejectedOrigin` 原样追加进环境变量（含 scheme 与端口，逗号分隔），
   然后**重启后端**——该变量只在启动时读取：

   ```bash
   MOCK_CORS_ALLOWED_ORIGINS=http://localhost:5173,http://dev.example.com:8080 ./start.sh
   ```
3. 只加页面实际用到的 origin；不要写 `*`，也不要放整段网段。

**验证**：

```bash
curl -s -D - -o /dev/null -H 'Origin: http://localhost:3000' \
  'http://127.0.0.1:8081/api/mock-client/config?projectCode=DEMO&envCode=dev' \
  | grep -i access-control-allow-origin        # 期望精确回显 http://localhost:3000，不是 *
```

## D. 配置接口返回 `200 + enabled=false`（最常见的「没生效」）

**现象**：状态码 200，但 `{"enabled":false,"paths":[],"patterns":[],"message":"…"}`。

**原因与处置**：`message` 已说明是哪一类。两类失败**共用同一条文案**，所以这个可读接口不能被用来
探测某个 projectCode 是否存在（认证模式下还要先过 A/B 的门禁）：

| `message` | 含义 | 处置 |
| --- | --- | --- |
| `项目或环境不存在：请核对 projectCode 与 envCode（两者任一不存在都是这个答案）` | projectCode 写错、环境 code 写错，或该项目当前环境没有可下发的规则 | 在管理台确认项目 code 与环境 code（注意大小写）；`mockctl rules <project> --env <env>` 看有没有启用且未过期的规则 |
| `该环境标记为生产环境，平台不会下发 mock 路径` | 环境被标记为生产（`production`），平台按护栏拒绝下发 | 换 dev/test 环境；生产环境不允许接 mock，这是设计而不是故障 |

拿到 `enabled=false` 后 SDK 会**锁存关闭**（`lastSource: platform-disabled`），后续即使网络失败也
不会回退本地 `paths`——见 K。

**验证**：`bin/mockctl frontend check <project> --env <env>` 打印平台原始答案；浏览器里
`getStatus().platformDisabled === true` 即锁存生效。

## E. `400 MISSING_ENV`（请求打到了 `/mock/...`，但没带环境）

**现象**：`{"matched":false,"missReason":"MISSING_ENV","code":"MISSING_ENV"}`，消息说明
「Mock 不会自动使用默认环境，请显式传入」。

**原因**：`X-Mock-Env` 缺失。SDK 的每条改写请求都会带上当前的 `envCode`（`handle.setEnv()` 后即时生效）；
手工 `curl`、代理路线或未接 SDK 的调用方需要自己带。

**处置**：请求头加 `X-Mock-Env: <envCode>`；接了 SDK 就检查 `envCode` 是否为空。

## F. `404 ENV_NOT_FOUND`

**现象**：`missReason=ENV_NOT_FOUND`。

**原因**：`X-Mock-Env` 指定的环境在该项目下不存在。平台**不会静默回落到默认环境**，避免在错误环境上取数。

**处置**：核对环境 code；管理台「项目与成员 → 环境」可查。改环境后 SDK 侧用 `handle.setEnv('…')`，
不需要重启 dev server。

## G. `404 NO_RULE` 与条件不满足（`QUERY_MISMATCH` / `HEADERS_MISMATCH` / `BODY_MISMATCH`）

**现象**：`matched=false`、`X-Mock-Result: MISS`，`missReason` 为 `NO_RULE` 或某个条件不匹配。

**原因**：平台按 **path + method** 命中规则，命中后再比 headers/query/body 条件；条件不满足算这条规则
`MISS`，**不等于**「这个 path 不该 mock」。同一条 path 上并存条件规则时最容易踩。

**处置**：

1. 保持 `fallbackOn404: true`（SDK 默认）：MISS 自动把原始请求交给真实后端，不会把普通请求打成 404。
2. 用 `mockctl rules <project> --env <env>` / 管理台「生效中的 Mock」看规则优先级与条件；
   `mockctl probe` 直接验证某次请求的命中结果与 `missReason`。
3. 需要「这条 path 永远走真实后端」时，把它写进 `excludePaths`（优先级最高），而不是删规则。

## H. `403 PRODUCTION_ENVIRONMENT`

**现象**：生产环境的 `/mock/**` 请求被拒，`reason/code=PRODUCTION_ENVIRONMENT`；写路径同样拒绝
（不能在环境上创建/启用 mock）。

**原因**：`ProductionGuard` 统一护栏，环境标记为生产后既不下发配置也不服务 mock 请求。

**处置**：不要为了绕过而取消生产标记。需要复现线上行为时，用 dev/test 环境 + 与线上一致的规则。

## I. `403 LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED`

**现象**：非本机地址访问免登录模式的平台，返回
`{"code":"LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED","message":"请开启认证后从外部访问"}`。

**原因**：`LocalModeGuardFilter` 只允许 loopback `Host` 且无 `X-Forwarded-For` 的调用访问免登录实例
（这也是本机模式敢于放行任意 loopback 端口、并把配置接口对本地开放的前提）。

**处置**：需要团队共享就开认证（`MOCK_AUTH_ENABLED=true`）并配好账号、`MOCK_CORS_ALLOWED_ORIGINS`
与只读 token；或继续用 SSH 端口转发把平台映射到本机。

## J. `400` 缺少 `projectCode`

**现象**：`{"status":400,"message":"Missing project code"}`。

**原因**：`/api/mock-client/config` 必须带 `projectCode`（`envCode` 可省略，省略即默认环境）。

**处置**：检查 `mock.config.json` 的 `projectCode` 是否为空——SDK 的 `validateConfig` 也会在
`enabled=true` 且缺 `projectCode`/`envCode` 时直接抛错（见 M）。

## K. SDK 自己拒绝拦截（`getStatus().blockedReason`）

这些情况**没有任何网络请求发出**，所以 Network 里看不到失败，只能在 `getStatus()` 里看到：

| `devPermission.reason` / `blockedReason` | 含义 | 处置 |
| --- | --- | --- |
| `生产构建（__MOCK_FE_SDK_DEV__=false）：SDK 不在构建产物里拦截请求。确实需要时设 devGuards:false 显式覆盖` | 打包产物里跑起来了（`vite build` 注入 `false`） | 正常现象：生产不该拦截。调试线上问题请用 dev 环境 |
| `bundler 开发模式标记 __MOCK_FE_SDK_DEV__=true` | 插件注入的开发标记，允许拦截 | 无需处理 |
| `本机 loopback 开发页面` | 页面在 `localhost`/`127.x`/`::1` | 无需处理 |
| `allowedHosts 命中 <host>` | 显式白名单放行 | 无需处理 |
| `页面 host=<host> 不是本机开发地址：SDK 不拦截，避免误上线劫持线上流量。 团队共享/真机调试请把该地址写进 allowedHosts` | 用 LAN IP 或域名访问页面 | 把该 host 写进 `mock.config.json` 的 `allowedHosts`（精确匹配，非通配） |
| `devGuards=false：显式关闭开发守卫` | 放弃了生产保护，任意 origin 都会拦截 | 只在临时排障时用，别提交进仓库 |

其它状态字段：`platformDisabled`（收到过 `enabled:false`，锁存关闭）、`lastError`、`lastRefreshAt`、
`pendingFirstRefresh`、`stats`。控制台提示走 `warnOnce`，同一原因只刷一次。

解除锁存只有两条路：平台重新答 `enabled:true`，或显式 `handle.clearPlatformLock()`（平台长时间不可用、
又确实想用本地 `paths` 时）。`setEnv()` / `setProject()` / `updateConfig()` 都不会解除它。

## L. SDK 观测到但没报错的行为

| 现象 | 计数字段 | 说明 |
| --- | --- | --- |
| 跨域绝对 URL 未被改写 | `stats.crossOriginSkipped` | 默认只改同源请求；确需改写把 origin 加进 `allowedOrigins` |
| `Authorization` / `Cookie` / `X-API-Key` 等未发往平台 | `stats.sensitiveHeadersStripped` | `forwardSensitiveHeaders:false`（默认）时剥掉；需要透传就显式开启，注意规则会读到真实凭据 |
| 首屏等待平台答案 | `pendingFirstRefresh` | `waitForPlatform:true` + `readyTimeoutMs:1500`（硬顶 10000ms）；`await handle.ready` 后必有结论 |
| 路径未命中 | 请求直接走真实后端 | `paths`/`patterns` 与 `excludePaths` 判定；根级通配被拒（见 M） |
| 切了 Case 但响应没变 | `getStatus().caseSelection` | 先看 `source`：`none` 说明选择没落地（`setCase` 抛错或 sessionStorage 不可写）；`session`/`file` 说明头已注入，那就是平台侧问题——Case 规则的 `priority` 没压过兜底，或 `matchHeaders` 拼错了 Case 名（见 N） |
| 给命中请求加了标记头 | `stats.caseHeaders` | 只统计实际注入 `X-Mock-Case` 的次数；一直是 0 说明没选 Case，或请求没进 mock 白名单 |

## M. Vite 插件 / 配置文件层面的错误

| 现象 | 原因 | 处置 |
| --- | --- | --- |
| `mock.config.json: enabled=true 时必须填写 projectCode 和 envCode` | 配置不完整 | 用 `mockctl frontend init <project> --env dev --out .` 生成 |
| `mock.config.json: paths 不支持根级通配 /**…` | `/**`、`/*`、`/{env}/**` 会连 `/@vite`、`/src`、`/node_modules` 一起拦截 | 写具体前缀，如 `/api/pay/**` |
| `mock.config.json: enabled=true 时要么填 paths，要么设置 refreshIntervalMs>0 由平台下发路径` | 没有任何路径来源 | 填 `paths` 或让平台下发 |
| `ESM file cannot be loaded by require` | SDK 是 ESM-only，项目 `package.json` 无 `"type":"module"` | 配置文件改名 `vite.config.mjs`（`mockctl frontend init` 会提醒） |
| 改了 `mock.config.json` 但页面行为没变 | 插件按文件生成虚拟模块并 watch；dev server 不是插件启动的那份 | 看插件启动日志里的「配置来源/路线」，或重启 dev server；`getStatus().source` 会说明当前来源 |
| MISS 后又被代理回平台（等于没回退） | 插件路线与 SDK 路线叠用 | 二选一：SDK 路线传 `mockPlatformPlugin({ proxyRulePaths: false })` |
| TypeScript 提示找不到 `virtual:mock-platform/config` | 未引入类型声明 | `tsconfig.json` 的 `include` 加 `"node_modules/mock-frontend-sdk/types/virtual-config.d.ts"` |

## N. 接口多 Case（`X-Mock-Case`）

Case 不是新的后端实体：它就是一条带 `matchHeaders {"X-Mock-Case": "<name>"}` 且 `priority` 更高的普通规则。
所以「切了没反应」基本都是这两种情况之一。

| 现象 | 原因 | 处置 |
| --- | --- | --- |
| `installMockClient()` 直接抛 `不是合法的 Case 名` | Case 名要作为 HTTP 头值发送，只能 ASCII（`[A-Za-z0-9][A-Za-z0-9._:-]`，≤64），含中文/换行/空格都会让头非法 | 改成 ASCII 名；报错发生在加载配置时而不是某个 `fetch()` 里，就是为了避免 `Invalid header value` 这种无法定位的运行时异常 |
| 带了 `X-Mock-Case` 但响应仍是默认兜底（`X-Mock-Rule-Id` 没变） | 平台侧 Case 规则的 `priority` 低于/等于兜底规则，先命中的还是兜底 | 把 Case 规则的 priority 抬到兜底之上（例：兜底 10 → Case 20）。管理台 HTTP Mock 页同一张接口卡片下就是这两条规则 |
| 平台没配这个 Case 名 → 拿到默认兜底响应（不是 404） | 条件不匹配的规则不会占用该 path，无条件兜底规则仍然 HIT | 这是预期行为：别人的请求不受你本地选择影响。真要区分「没配 Case」和「配了但没命中」，看 `X-Mock-Result`（两者都是 HIT）+ `X-Mock-Rule-Id` |
| `handle.setCase()` 之后刷新页面选择没了 | 选择写在 `sessionStorage`（按标签页隔离），不是 `localStorage` | 想固定自己的默认值就改 `mock.config.json` 的 `caseName`/`cases`；要团队共享同样改文件（插件 watch 该文件，dev server 不用重启） |
| 非开发域名上 `setCase()` 无效 | 开发许可没通过时 SDK 一个头都不注入，`setCase` 也不能绕过这道闸门 | 属生产护栏，不是故障；见 K 的 `blockedReason` |
| curl 手工带 `X-Mock-Case` 命中了 Case，页面却没命中 | 页面没选 Case（`caseSelection.source=none`），或插件路线下 dev server 早于配置改动启动且没开 watch | 控制台 `window.__mock.case('declined')` 试一次；再看插件日志里的 `case=` 行 |

验证：`scripts/verify-frontend-cases.sh`（对本机平台建两条临时规则做「默认/指定/未知 Case」三向断言 +
真实 SDK 注入 + 生产构建剔除，跑完自动删规则）。

## O. 相关实现与验证入口

- 平台判定：`MockCorsConfigurationSource`、`JsonCorsProcessor`、`LocalModeGuardFilter`、
  `MockClientConfigController.checkAccess`、`MockClientConfigService`、`ProductionGuard`、`HttpMockService`。
- SDK 判定：`mock-frontend-sdk/src/config.js`（`validateConfig`、`resolveDevPermission`）、
  `src/index.js`（锁存、跨域、敏感头、Case 注入、`getStatus`）、`src/vite-plugin.js`（代理与虚拟模块）。
- Case 判定：`mock-frontend-sdk/src/config.js`（`normalizeCaseName` / `normalizeCaseMap` / `pickCaseForRequest`）、
  `src/index.js`（`caseNameFor`、`setCase`、`window.__mock`）、`src/no-op.js`（构建剔除后的空实现）。
- 回归脚本：`scripts/verify-frontend-sdk-build.sh`（生产构建剔除）、
  `scripts/verify-frontend-cases.sh`（多 Case 切换 + 生产剔除）、
  `scripts/verify-frontend-onboarding.sh`（本地/认证两种模式、CORS、token、会话、锁存、真实 vite 链路）。
- 示例工程：`mock-frontend-sdk/examples/basic-vite/`（最小可跑，`npm run dev` 即接上平台）。
