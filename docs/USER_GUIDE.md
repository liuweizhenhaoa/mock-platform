# Mock Platform 用户使用指南

这份文档面向第一次接触 Mock Platform 的使用者，按“先跑通、再选接入方式、最后查能力与限制”的顺序组织。命令默认在本机执行，平台后端在 `http://localhost:8081`，管理台在 `http://localhost:5173`。

本文只描述当前代码实际支持的能力；更完整的接口清单、实现细节和验收说明见仓库 [README](../README.md)。

---

## 1. 这是什么 / 核心概念

| 概念 | 一句话说明 |
| --- | --- |
| **项目** | 一组 Mock 规则和环境，有唯一编码 `projectCode`；Mock 请求路径以 `/mock/{projectCode}` 开头。 |
| **环境** | 项目下的隔离空间，有唯一编码（如 `default`、`dev`）；每个请求必须用 `X-Mock-Env` 明确指定环境。生产环境禁止 Mock。 |
| **Case** | 同一接口（method + path）下的多个响应。默认兜底 Case 无条件命中，条件 Case 按 Query/Body 业务字段（或 Header、来源 IP）分流；前端切 Case 由 SDK 注入 `X-Mock-Case`，业务代码不写任何 header（见 [3.2 的 4）](#4接口多-case同一接口配多个响应业务代码零-header)）。 |
| **HTTP 规则** | 按方法、路径、Header、Query、JSON Body 条件匹配请求，返回指定状态码、响应体、响应头或延迟；可配置多步响应序列，也可注入慢响应 / 超时 / 断连（见 [4.4](#44-延迟超时与断连故障注入)）。 |
| **方法规则** | 让业务 JVM 里的探针拦截指定 Java 类/方法，直接返回配置好的 JSON；不需要改业务代码。 |
| **探针** | 挂在业务应用启动命令上的 `mock-agent.jar`（`-javaagent`）：负责方法 Mock、出站 HTTP 拦截、在线心跳和流量录制。 |
| **调试台** | 管理台里的请求发送工具：手工填请求或选一条 HTTP 规则回填，发到 `/mock/...` 并展示命中规则、状态码、响应头与未命中原因。 |
| **调用日志** | 记录 HTTP 调用（命中/未命中）、方法 Mock 命中、MQ/缓存等事件，可按环境、规则、Trace、Header 等筛选并导出 CSV。 |

补充两点：

- 每个新项目自动创建默认环境 `default`。首次启动平台且不存在 `DEMO` 项目时，会初始化一个带演示规则的 `DEMO` 项目（环境 `default` 和 `dev`）。
- 平台另有消息 Mock、缓存 Mock、规则模板等能力，本文重点讲 HTTP 接入与方法 Mock；其余见 README。

---

## 2. 5 分钟跑通

### 2.1 启动并打开管理台

在仓库根目录执行（已启动可跳过）：

```bash
./start.sh
```

默认地址：

- 管理台：`http://localhost:5173`
- 后端健康检查：`http://127.0.0.1:8081/api/health`
- Swagger UI：`http://localhost:8081/swagger-ui.html`

确认后端已就绪：

```bash
curl -sS 'http://127.0.0.1:8081/api/health'
```

浏览器打开 `http://localhost:5173`，页面会进入当前项目/环境的概览。右上角可切换项目和同环境。第一次使用可选 `DEMO` 项目与 `default` 环境。

> 想用自己的项目：左侧菜单进入「项目与成员」新建项目（编码创建后不可修改），系统会自动创建 `default` 环境；需要隔离联调时再新建 `dev` 等环境。环境编码创建后同样不可修改。新建或编辑环境时可以标记“生产环境”；编码为 `prod` / `production` 时默认自动标记为生产。

### 2.2 先直接验证平台自带的演示规则

新初始化的 `DEMO` 项目在 `default` 环境自带 `GET /api/users/1` 演示规则：

```bash
curl -i -X GET 'http://localhost:8081/mock/DEMO/api/users/1' \
  -H 'X-Mock-Env: default'
```

预期返回 `200`，响应体包含 `"name":"Mocked Alice"` 和 `"source":"http-mock"`，响应头包含 `X-Mock-Result: HIT`、`X-Mock-Rule-Id` 和 `X-Mock-Trace-Id`。

### 2.3 新建一条自己的 HTTP 规则并命中

1. 左侧菜单点击「HTTP Mock」，点击「新建规则」。
2. 方法选 `GET`，路径填 `/api/hello`（这是相对 `/mock/{projectCode}` 的路径，不要带 `/mock/DEMO`）。
3. 状态码 `200`，`Content-Type` 用 `application/json`，响应体填例如：

   ```json
   {"ok":true,"from":"mock"}
   ```

4. 匹配条件先留空；页面新建规则默认有效期“永久”，保持启用，保存。
5. 在规则列表选中这条规则，点击「复制 curl」，或在保存成功面板点击「复制 curl」。等价请求如下：

```bash
curl -i -X GET 'http://localhost:8081/mock/DEMO/api/hello' \
  -H 'X-Mock-Env: default'
```

预期返回 `200` 和 `{"ok":true,"from":"mock"}`，响应头带 `X-Mock-Result: HIT`；在「调用日志」中能看到这次命中记录。

如果规则带路径变量，例如规则路径是 `/api/users/{id}`，请求时把变量段换成实际值，例如 `/mock/DEMO/api/users/42`。

> 关于“复制 curl”：
>
> - 一定会包含当前环境的 `X-Mock-Env` 头；非 GET/HEAD 请求会补 `Content-Type`；也会带上规则里已有的旧版匹配 Header、Query 和请求体配置。
> - 规则里用新版“条件匹配”（`matchConditions`）配置的 Header / Query / Body 条件**不会**自动写进 curl，需要你按条件手动补 `-H`、查询参数或 `--data-raw`。
> - 若规则设置了 `targetHost`，复制出的 curl 上方还会带一行注释说明该规则会拦截探针访问的出站目标。

### 2.4 必须记住的三条规则

1. **所有环境都必须显式带 `X-Mock-Env`，默认环境也不例外。**
   - 缺少该头：返回 `400`，`missReason=MISSING_ENV`，不会自动回退到默认环境。
   - 环境编码不存在：返回 `404`，`missReason=ENV_NOT_FOUND`。
   - 非默认环境（例如 `dev`）把命令里的头换成 `-H 'X-Mock-Env: dev'` 即可。
2. **未命中返回 404，不会透传到真实后端。**
   - 未命中响应是 JSON，包含 `matched: false`、`missReason`、`environment`、`traceId`，响应头带 `X-Mock-Result: MISS`。
   - 规则被停用或过期后，该路径返回 `404`（`missReason=NO_RULE`），同样不会回落到真实接口。
3. **生产环境禁止 Mock。**
   - 管理台会禁用新建/导入/启用等操作。
   - 请求 `X-Mock-Env` 指向生产环境时，`/mock/**` 返回 `403`，响应包含 `mockAllowed: false`、`reason: PRODUCTION_ENVIRONMENT`。
   - 探针拉取规则时会收到空列表和 `X-Mock-Allowed: false`，不会执行方法 Mock 或出站拦截；录制也永远关闭且不允许开启。

---

## 3. 三种接入方式

按使用场景选一种即可，也可以组合使用：

| 场景 | 推荐方式 |
| --- | --- |
| 前端联调、接口测试、脚本里直接替换真实接口地址 | 外部直调 `/mock/...` |
| 前端项目只希望 Mock 少量接口，其余继续走真实后端 | 配置化接入：`mock.config.json` + Vite 插件或浏览器 SDK（见 3.2） |
| 业务 Java 应用要做方法 Mock、拦截自己的出站 HTTP 调用、录制流量 | 给业务 JVM 挂探针 `-javaagent` |

### 3.1 外部直调 `/mock/...`

请求地址模板：

```text
http(s)://<平台地址>/mock/{projectCode}{规则路径}
```

每次请求必须带 `X-Mock-Env: <环境编码>`。示例：规则为 `POST /api/pay/orders`，条件为 Header `X-Channel` 等于 `blue`、Body `$.order.amount` 等于 `1000`：

```bash
curl -i -X POST 'http://localhost:8081/mock/PAY/api/pay/orders' \
  -H 'X-Mock-Env: dev' \
  -H 'Content-Type: application/json' \
  -H 'X-Channel: blue' \
  --data-raw '{"order":{"amount":1000}}'
```

**CORS 提醒（浏览器跨域直调时）**

- 平台按请求反射 Origin，从不发布 `*`（管理台要带会话 cookie，`*` + credentials 浏览器会直接拒）。因此跨域能否拿到响应头取决于白名单判定。
- 本机免登录模式放行**任意 loopback 端口**：`http://localhost:*`、`http://127.x.x.x:*`、`http://[::1]:*`、`http://*.localhost:*` 都可用，dev server 起在 5174/3000/8080 都不必改配置、不必重启后端。
- 非 loopback 的 Origin（共享开发机、手机走局域网联调）必须显式追加到 `MOCK_CORS_ALLOWED_ORIGINS` 再重启后端；启用登录后不再放行任意 loopback 端口，避免同机其他进程冒充。
- 被拒时返回 `403` + JSON：`code: CORS_ORIGIN_NOT_ALLOWED`、当前 `allowedOrigins`、`loopbackOriginsAllowed`，`hint` 会给出可执行动作（优先改用 Vite 插件的同源代理）。按提示做即可，把 `allowed-origins` 写成 `*` 既不安全也不解决问题。
- curl、Postman、后端服务、自动化测试不是浏览器跨域请求，不受 CORS 影响。
- 通过前端 Vite 的同源 `/mock` 代理访问平台时，浏览器看到的是同源请求，不涉及跨域，也不会出现在上面的拒绝里。

**访问限制提醒**

- 默认本机免登录模式只接受 Host 为 `localhost` / `127.0.0.1` / `[::1]` 的请求，并会拒绝带 `X-Forwarded-For` 的请求（返回 `403 LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED`）。团队共享或对外访问需要先启用认证，见 README 第 4 节。
- 免登录模式下 `/api/**` 管理接口可直接调用；启用认证后 `/api/**` 需要登录会话，`/mock/**` 与 `/api/agent/**` 仍不做登录校验（但有环境与生产门禁）。只读的 `/api/mock-client/config` 在认证模式下默认**拒绝匿名读取**（`403 MOCK_CLIENT_TOKEN_NOT_CONFIGURED`），需配置只读 token 或保留真实登录会话，详见 3.2 第 4 节。不要把免登录入口直接暴露到公网。

### 3.2 前端本地按需 mock（配置化接入推荐）

仓库提供零依赖的 `mock-frontend-sdk/` 模块（浏览器 SDK + Vite 插件），详细说明见 `mock-frontend-sdk/README.md`。约定只有一条：**一份 `mock.config.json` 同时喂给插件和 SDK**，插件负责 dev 代理与生产剔除，SDK 负责运行时拦截与平台下发配置。

- **Vite 插件**：读取 `mock.config.json` 自动注入 `server.proxy`，业务代码零改动，且浏览器全程同源（不涉及 CORS）。
- **浏览器 SDK**：应用启动最早期调用一次 `installMockClient(config)`，自动拦截 `fetch` 和 `XMLHttpRequest`，从平台拉取该环境的规则路径，mock MISS 时回退真实后端。

最省事的起步方式是用 npx 脚手架一条命令生成配置与框架代理模板（SDK ≥ 1.2.0 自带 CLI，路径清单直接来自平台真实规则）：

```bash
# Vite（SDK 路线；插件路线加 --route plugin）
npx mock-frontend-sdk init --project PAY --env dev --framework vite --route sdk
# Next.js / Webpack
npx mock-frontend-sdk init --project PAY --env dev --framework next
npx mock-frontend-sdk init --project PAY --env dev --framework webpack

# 校验配置并对比平台最新 SDK 版本（过期给升级命令；--strict 时退出码 1，适合 CI）
npx mock-frontend-sdk check --strict
```

- 生成物：`mock.config.json` + 对应框架模板（`mock.vite.config.mjs` / `mock.proxy.mjs` + `mock.next.config.mjs` / `mock.webpack.proxy.cjs`）；已存在且内容不同的文件默认跳过，`--force` 才覆盖。平台不可达时用 `--paths /api/pay/**,/api/refund` 或 `--offline` 生成（缺省 `/api/**`）。
- 平台声明最新/最低支持版本在 `GET /api/mock-client/sdk`；管理台「前端接入」页的「一键接入与 SDK 版本」卡片可切换框架复制命令、查看升级提示并输入本地已装版本即时比对。
- `mock-frontend-sdk` 尚未发布公共 npm：已通过 `file:`/内部私服安装时直接 `npx mock-frontend-sdk ...`；未安装时用 `node <repo>/mock-platform/mock-frontend-sdk/bin/cli.mjs init ...`，或继续用仓库 CLI：

```bash
<repo>/mock-platform/bin/mockctl frontend init PAY --env dev --out .
```

示例中的项目编码 `PAY`、环境编码 `dev` 请替换成实际值。`mock-frontend-sdk` 是仓库内的本地包，本机开发安装走 `npm i -D file:<repo>/mock-platform/mock-frontend-sdk`；要给团队分发或升级（tarball / 内部私服），见本节第 7 小节；若直接引用仓库目录，把导入路径换成相对路径即可。

安全默认值（务必先读）：`enabled` 默认 `false`，`platformBase` 默认同源，`fallbackOn404` 默认 `true`。即使配置文件写了 `enabled: true`，SDK 还要求「开发许可」（打包标记 `__MOCK_FE_SDK_DEV__=true`、页面是 loopback、或 host 命中 `allowedHosts`），并且 `vite build` 默认把 SDK 整段剔除，误发生产也不会劫持线上流量。

#### 1）配置文件 `mock.config.json`

```json
{
  "enabled": true,
  "projectCode": "PAY",
  "envCode": "dev",
  "paths": ["/api/pay/orders", "/api/pay/**"],
  "excludePaths": ["/api/pay/health"],
  "platformBase": "",
  "refreshIntervalMs": 30000,
  "fallbackOn404": true,
  "devGuards": true,
  "waitForPlatform": true
}
```

| 字段 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `false` | 总开关。为 `false` 时插件不注入代理、SDK 不拦截；为 `true` 时必填 `projectCode` 和 `envCode`，且仍需通过下面的开发许可 |
| `projectCode` | 无 | 平台项目编码，请求改写到 `/mock/{projectCode}{path}` |
| `envCode` | 无 | 环境编码，命中请求带 `X-Mock-Env: {envCode}`；`handle.setEnv()` 或改文件（插件会热更新）都能不重启切换 |
| `caseName` | `""` | 本地选中的 Case（同一接口的第几个响应）。非空时 SDK/插件给命中 `paths` 的请求加 `X-Mock-Case: {caseName}`，平台用普通「Header 条件 + 更高 priority」的规则认领，后端不需要新实体；留空即不带头、走平台默认兜底。`handle.setCase()` 或页面浮层能只切当前标签页 |
| `cases` | `{}` | 按接口指定 Case：`{"POST /api/pay": "card-declined"}`，优先于 `caseName`。键支持 `METHOD /path`、`ANY /path` 和与 `paths` 相同的通配，越具体越优先；值同样必须是 ASCII Case 名 |
| `paths` | `[]` | 本地兜底白名单，支持精确路径和通配符 `*`（单段）、`**`（任意段，含零段）、`{var}`（单段变量），匹配语义与平台规则路径一致。根级通配（`/**`、`/*`、`/{env}/**`）一律拒绝：那会把 dev server 自身的 HMR 与模块请求也代理走 |
| `excludePaths` | `[]` | 排除路径，优先级高于白名单和平台下发的 patterns；也兼容旧写法 `exclude`。排除项只取本地配置 |
| `platformBase` | `""`（同源） | 平台地址。留空即同源，配合 Vite 插件的支持代理最省事（浏览器不跨域）；插件的 dev 代理目标在留空时回退 `http://127.0.0.1:8081`，SDK 不会默认指向本机 |
| `refreshIntervalMs` | `30000` | SDK 专用。大于 0 时启动即拉取平台配置并定时刷新；`0` 表示只用本地 `paths`（仍可 `handle.refresh()` 手动拉取）。Vite 插件忽略该字段 |
| `fallbackOn404` | `true` | SDK 专用。mock MISS（HTTP 404 或响应头 `X-Mock-Result: MISS`）时按原请求回退真实后端（保留 method/headers/query/body，XHR 回退期间不把 mock 404 事件暴露给业务回调，同步 XHR 同样支持）；设 `false` 则直接返回 mock 的 404。Vite 插件不做回退 |
| `devGuards` | `true` | 开发许可校验开关：按「打包标记 → loopback host → `allowedHosts`」顺序判定，全部不满足即不拦截并给出 `blockedReason`。设 `false` 等于放弃生产保护，控制台会警告一次 |
| `allowedHosts` | `[]` | 除 loopback 外允许拦截的页面 host（联调域名、局域网 IP，精确匹配，不含端口） |
| `allowedOrigins` | `[]` | 允许按 pathname 改写的跨域请求 origin。默认**不动跨域绝对 URL**（只比 pathname 会误劫持第三方同路径接口） |
| `forwardSensitiveHeaders` | `false` | 默认把 `Authorization`/`Cookie`/`Proxy-Authorization`/`X-API-Key`/`apikey`/`X-Auth-Token`/`X-Access-Token` 从发往平台的请求里剥掉；只有平台规则真要按这些头分流时才设 `true` |
| `configToken` | `""` | 与平台 `MOCK_CLIENT_CONFIG_TOKEN` 同值的只读 token，走 `X-Mock-Client-Token`。接了 Vite 插件时由插件在服务端补头，浏览器不必知道它 |
| `waitForPlatform` | `true` | 首屏等待平台答案（`handle.ready`），避免 ready 之前发出的请求绕过 mock 打到真实后端 |
| `readyTimeoutMs` | `1500` | 上述等待上限（硬顶 10000ms），超时后按本地 `paths` 起并继续后台刷新 |

#### 2）Vite 插件（业务代码零改动）

```js
// vite.config.js（你的前端项目）
import { defineConfig } from 'vite'
import mockPlatformPlugin from 'mock-frontend-sdk/vite'

export default defineConfig({
  // 配合下面第 3 步的浏览器 SDK 用 SDK 路线（MISS 可回退真实后端）；
  // 只用插件、不装 SDK 时去掉 proxyRulePaths: false，走插件路线。两条路线别叠用。
  plugins: [mockPlatformPlugin({ proxyRulePaths: false })],
  server: {
    proxy: {
      '/api': {
        target: 'http://real-api.example.com',
        changeOrigin: true
      }
    }
  }
})
```

插件在 dev 自动完成，在 `vite build` 默认把 SDK 剔除：

- 读取 Vite root 下的 `mock.config.json`，为 `paths` 中精确路径和通配符生成代理规则，转发到 `platformBase`（留空时用 `http://127.0.0.1:8081`），把路径改写为 `/mock/{projectCode}{path}`（保留 query），并添加 `X-Mock-Env: {envCode}`。
- 精确/更具体的前缀排在宽泛前缀之前，且所有 mock 代理都排在已有的 `/api` 等业务代理之前；未命中的请求继续走原有真实后端代理。
- 自动加入 `^/api/mock-client/config` 和 `^/mock` 两个支持代理，分别用于 SDK 拉取平台配置和发送 `/mock` 请求；配置了 `configToken` 时由插件在服务端补 `X-Mock-Client-Token`，token 不进浏览器。被 `excludePaths` 排除的路径不会命中 mock 代理，会继续匹配后续代理（例如现有 `/api` 真实后端代理）。
- 每条 mock 代理都排除了 Vite 自身的路径（`/@vite`、`/@fs`、`/@id`、`/src`、`/node_modules`、`/assets`、`/public`、`/favicon.ico` 等），并且拒绝根级通配 `paths`（`/**`、`/*`、`/{env}/**`）——否则 HMR 和模块请求会被代理走，页面直接白屏。
- 提供虚拟模块 `virtual:mock-platform/config`：入口 `import mockConfig from 'virtual:mock-platform/config'` 拿到的就是插件读过的同一份配置，`mock.config.json` 是唯一要改的文件（TypeScript 项目在 `tsconfig.json` 的 `include` 里加 `node_modules/mock-frontend-sdk/types/virtual-config.d.ts`）。
- 监听 `mock.config.json`：改文件即让虚拟模块失效并触发整页重载，dev server 不用重启；文件写坏（非法 JSON、缺字段、根级通配）只打一条警告并沿用上一份可用配置；改 `envCode` 通过每条代理的 `X-Mock-Env` 逐请求生效。
- `vite build` 的 `productionStrategy`：`strip`（默认，把 `mock-frontend-sdk` 与 `/vite` alias 到 no-op 模块，虚拟模块只导出 `{enabled:false}`，bundle 里不含 projectCode/环境/路径白名单）、`guard`（保留代码但注入 `__MOCK_FE_SDK_DEV__=false`，`installMockClient` 空转）、`allow`（保留代码和真实配置，但不注入 `__MOCK_FE_SDK_DEV__=true`：仍要过运行时开发许可，公网 host 依然拦截，只有 loopback / `allowedHosts` 才生效）。
- 插件选项：`{ root, configFile, config, target, watchConfig, productionStrategy, proxyRulePaths }`。
- **两条路线别叠用**（`proxyRulePaths`）：默认 `true` 是「插件路线」——插件按 `paths` 代理业务路径，零代码且覆盖 SSE/sendBeacon/worker，但 mock MISS 会停在平台 404，回不到真实后端；设 `false` 是「SDK 路线」——插件只代理 `/mock` 与配置接口，业务路径继续由你自己的 `/api` 代理打真实后端，改写和 MISS 回退都由浏览器里的 SDK 完成，路径还能跟着平台实时变。同时开启会让 SDK 的回退请求又被代理回平台，等于没有回退，所以二选一。

#### 3）浏览器 SDK（自动拦截 fetch / XHR，支持平台下发配置）

在应用启动入口最早期调用一次（务必早于首个业务请求）：

```js
// src/main.js（你的前端项目）
import { installMockClient } from 'mock-frontend-sdk'
import mockConfig from 'virtual:mock-platform/config'   // 与 Vite 插件读同一份 mock.config.json

const mockClient = installMockClient(mockConfig)
await mockClient.ready                                  // 首屏等平台答案，readyTimeoutMs 后放行
console.table(mockClient.getStatus())                   // enabled / blockedReason / lastError / stats
```

不想引入虚拟模块就自己传配置（`import cfg from './mock.config.json'` 或内联对象）：

```js
const mockClient = installMockClient({
  enabled: true,
  projectCode: 'PAY',
  envCode: 'dev',
  // 平台不可达时的本地兜底白名单，可按需留空
  paths: ['/api/pay/orders', '/api/pay/**'],
  excludePaths: ['/api/pay/health'],
  // 配合 Vite 插件的支持代理时设为 ""，走同源配置接口
  platformBase: ''
})
```

行为说明：

- 自动拦截 `fetch`（支持字符串、相对/绝对地址和 `Request` 入参）和 `XMLHttpRequest`；命中白名单/平台下发路径时改写成同源 `/mock/{projectCode}{path}` 并加 `X-Mock-Env: {envCode}`，query、method、headers、body 保留；未命中、被排除或已经是 `/mock/...` 的请求原样放行。
- **显式开关（运行期守卫）**：只有配置里显式 `enabled: true` 才会包装 `fetch` / `XMLHttpRequest`；未写或为 `false` 时原生请求函数保持原样，不注入任何 mock 头。`handle.updateConfig({ enabled: false })` 会立即恢复原生 `fetch` / XHR，之后的真实请求原样发出。
- **开发许可**：`enabled: true` 只是必要条件。`devGuards`（默认开）按「打包标记 `__MOCK_FE_SDK_DEV__` → 页面 host 是 loopback（`localhost` / `127.x` / `::1` / `*.localhost`）→ host 精确命中 `allowedHosts`」判定，全不满足就不拦截，`getStatus().blockedReason` 写明原因；生产构建默认用 no-op 入口剔除 SDK，并注入 `__MOCK_FE_SDK_DEV__=false` 作第一层防线。
- **跨域绝对 URL 默认不动（非 mock 域直接放行）**：只有 origin 命中 `allowedOrigins` 才按 pathname 改写，否则不改写、不加 `X-Mock-Env` / `X-Mock-Case`，原请求原样发出并计入 `stats.crossOriginSkipped`——只比 pathname 会误劫持第三方的同路径接口。
- **敏感头默认剥离**：发往平台的请求不带 `Authorization`/`Cookie`/`Proxy-Authorization`/`X-API-Key`/`apikey`/`X-Auth-Token`/`X-Access-Token`（计入 `stats.sensitiveHeadersStripped`）；平台规则确实要按这些头分流时显式设 `forwardSensitiveHeaders: true`。
- **首屏不绕过**：`waitForPlatform: true`（默认）且 `refreshIntervalMs > 0` 时，首个平台答案到达（或 `readyTimeoutMs`，上限 10s）之前，命中 mock 的 `fetch` 与异步 XHR 会等待后按平台配置改写，避免 ready 前的请求直接打到真实后端；`handle.ready` 就是这个信号。同步 XHR 与超时后的请求不阻塞。
- 重复调用 `installMockClient` 不会二次包装 fetch/XHR，而是更新配置并复用已有包装；`mockClient.uninstall()` 恢复原生 fetch/XHR 并清理定时器；`setEnv()` / `setProject()` 在线切换，不用重启 dev server。
- **平台下发配置（推荐主路线）**：`refreshIntervalMs > 0` 时，SDK 启动立即拉取 `GET {platformBase}/api/mock-client/config?projectCode=...&envCode=...`，成功时使用返回的 `enabled`、`paths`、`patterns` 作为当前生效路径（本地 `excludePaths` 仍生效）；之后每隔 `refreshIntervalMs` 自动刷新。生产环境平台固定返回 `enabled: false`，SDK 会锁定关闭：**收到 `enabled: false` 之后即使后续刷新失败也不会退回本地 `paths`**（`getStatus().platformDisabled` / `source: 'platform-disabled'`）。这把锁是粘性的，`setEnv()` / `setProject()` / `updateConfig()` 都不能解除，只有平台重新答 `enabled: true` 或显式调用 `handle.clearPlatformLock()` 才会回到本地 `paths`，且下一次平台应答会重新接管。普通拉取失败（没有被锁时）只是记 `lastError` 并暂时用本地 `paths`，平台恢复后自动重来。
- 拉取配置的请求本身不经过拦截、不带 `X-Mock-Env`。
- `fallbackOn404` 默认 `true`：mock MISS（HTTP 404 或响应头 `X-Mock-Result: MISS`）时 fetch 和 XHR 都按原请求回退真实后端（XHR 回退期间不会把 mock 404 事件暴露给业务回调，同步 XHR 也支持回退）；设 `false` 才直接返回 mock 的 404。
- **拦截范围**：只有 `fetch` / `XMLHttpRequest`。`sendBeacon`、`EventSource`/SSE、`WebSocket`、Web Worker / Service Worker 内的请求都不走 SDK，需要覆盖它们时靠插件的同源代理（WS 还要在 `server.proxy` 上开 `ws: true`）。
- SDK 改写后的 mock 请求是**同源相对路径** `/mock/...`，因此需要同源 `/mock` 代理（上面的 Vite 插件已自动添加）；如果不用 Vite 插件，请自行把 `/mock` 配到平台，或在页面与平台同源部署时直接使用。`platformBase` 只决定配置接口的请求地址。
- 匹配粒度：平台先按 **path + method** 选规则，命中后才比 headers/query/body 条件；条件不满足是 `MISS`（`missReason: QUERY_MISMATCH`），不代表这条 path 不该 mock。所以同 path 上并存条件规则时，保留 `fallbackOn404: true` 才不会把普通请求打成 404。

#### 4）接口多 Case（同一接口配多个响应，业务代码零 header）

一个接口（method + path）常要配好几个响应：成功、余额不足、风控拒绝……如果让业务代码手写
`headers: {'X-Case': 'declined'}`，mock 就渗进了被测系统，还留下删不掉的分支。这里的约定是
**业务代码永远只写真实路径**，选哪个 Case 由本地配置/调试入口决定：

```bash
# 1) 平台侧：给同一接口加一条「条件 Case」规则，条件就用现有 header 能力
cat > /tmp/declined.json <<'JSON'
{
  "name": "pay-declined", "path": "/api/pay", "method": "POST",
  "statusCode": 200, "contentType": "application/json",
  "responseBody": "{\"code\":\"CARD_DECLINED\"}",
  "matchHeaders": {"X-Mock-Case": "declined"},
  "priority": 20, "enabled": true
}
JSON
bin/mockctl rule-create PAY --env dev --file /tmp/declined.json

# 2) 前端侧：只改一行配置，或只在浏览器里点一下
#    mock.config.json → "caseName": "declined"
#    或控制台 → window.__mock.case('declined')
```

要点（都已由 `scripts/verify-frontend-cases.sh` 对本机平台实测）：

- **后端零改动**：Case 只是平台已有条件模型的一次用法——`matchHeaders` 匹配 SDK 注入的
  `X-Mock-Case`，`priority` 决定它排在默认兜底前面（示例里兜底是 10，Case 规则给 20）。
- **不带头就是兜底**：`caseName` 留空、页面不在开发许可内、或 Case 名平台没配，都不会 404——
  请求仍然命中那条无条件兜底规则（`X-Mock-Result: HIT`）。所以别人不受你本地选择影响。
- **三层优先级**：本标签页接口级 > 本标签页全局 > `cases` > `caseName` > 平台兜底。
- **隔离**：`handle.setCase()` 只写 `sessionStorage`（不用 localStorage），刷新还在、换标签页就没了；
  要团队共享或固定自己的默认值就改 `mock.config.json`，插件会 watch 该文件，dev server 不用重启。
- **Case 名只能是 ASCII**（`[A-Za-z0-9][A-Za-z0-9._:-]`，≤64）：它要作为 HTTP 头值发送，写中文或带换行
  会在 `installMockClient()` 加载配置时直接报错，而不是在某个 `fetch()` 里抛 `Invalid header value`。
- **生产不会带**：`productionStrategy: 'strip'`（默认）下拦截代码整段剔除；即使 `guard` 保留了 SDK，
  开发许可不通过就一个头都不注入，`setCase()` 也绕不过这道闸门。

SDK 侧的入口：`handle.setCase('declined')`（全局）、`handle.setCase('POST /api/pay', 'declined')`
（只钉一个接口）、`handle.getCase()`、`handle.clearCases()`，以及浏览器控制台里的
`window.__mock.case()` / `window.__mock.case('declined')` / `window.__mock.clear()`。
`getStatus().caseSelection` 会说明当前选择来自哪里（`session` / `file` / `none`）。

管理台侧不用手拼 JSON：**HTTP Mock 页默认按接口聚合**（右上角可切回「按规则」，选择会记住），一个接口
一张卡，卡里列出它的 Case 并标出「可手动切 / 按业务字段 / 默认兜底」。点「新建 Case」只回答三件事：
叫什么、按什么命中、返回什么。写进去的仍是普通规则（`X-Mock-Case` 头条件 + 更高 priority），界面没覆盖
的字段（Body 匹配、结构化条件、目标服务）原样保留，不会被保存洗掉。右栏「命中自检」当场给出前端切换
命令和 curl，以及停用这个 Case 后下一个会答的是谁；顺序序列在弹窗里单独开关，限制逐条写明（≤20 步、
计数只在内存、多实例不共享、默认 24h 过期、生产禁用）；加权随机模式在每一步填权重（1–1000，默认 1）
即可让同一 Case 按概率返回不同响应。按路径参数命中的条件本期不做，界面置灰并标
「待核对」，不承诺后端没有的能力。

工作台还说得出「这条 Case 最近真的答过」：顶栏合计、接口卡角标、Case 行和右栏读的是同一次
`GET /api/projects/{projectId}/http-rules/hit-stats?environment=dev&hours=24`（`hours` 取 1–720，权限与规则
列表同为该环境的 VIEW）。它按规则 / 接口 / 具体 URL 折叠近 24h 的命中次数、最近命中时间、最后一次真正
应答的规则，以及撑住「看证据」的请求快照：method、路径、query、`X-Mock-Case` 头、状态码、耗时、
trace / 日志 id。口径全部沿用调用日志表，不新增表也不新增字段，并且只统计 `type=HTTP` 的记录，所以方法
规则即使 id 相同也不会串进来；未命中按具体 URL 记账，通配卡只认领自己被覆盖到的那些路径。没数据就说没
数据——未加载、加载失败、窗口内确实无命中是三套不同文案，不会把「没查到」写成「0 次」。点 Case 行的
「看证据」跳到调用日志并带上 `ruleId`，日志页的「返回来源」再原路带回工作台；打开工作台或切换环境时自动
统计，也可以手动「重新统计」。

快照里另外给了两个字段，界面上的两句结论就靠它们，不是前端猜的。`lastCaseHeader` 只能证明调用方
**发过**这个头，`lastCaseName` 才是回答那条规则自己的 Case 名，`lastCaseClaimed` 由后端按**回答那条规则自己
怎么读这个头**来判定（与运行时回显 `X-Mock-Case`、配置下发同一处实现，不会各说各话）：结构化 `equals`
条件要求整值相等（忽略大小写），legacy 头条件本来就是「大小写不敏感的包含」，所以
`X-Mock-Case: my-declined-2` 命中值为 `declined` 的 legacy 规则**算已认领**，界面写成
「已生效（由 Case「declined」按包含命中）」；只要求头存在（`*` / `exists`）或按业务字段命中的规则不认领
任何 Case。所以「带了 `X-Mock-Case: xxx` 却没被任何 Case 认领」这种 200 会被直接点破：Case 行、接口流量条
和右栏都写明「携带 X-Mock-Case: xxx，未匹配任何 Case 规则」，而不是只显示一个看起来成功的 200；如果实际
由另一个 Case 回答，文案改成「实际由 Case「yyy」回答」。后半句要说的是**谁答的**，所以它按证据来写：能
证明应答者就是本接口的默认答案（Case 行是自己的 `kind`，接口卡按 `lastRuleId` 回查卡内规则）才写「由兜底
规则回答」，由业务字段规则或结构化 `contains` / `regex` 标记规则接走的，写「由规则「zzz」回答」——夜间自查
里就是这条：一条 `tenant=acme` 的业务规则吞掉了标记请求，旧文案把它说成兜底，人会去改错的那条规则；证据里
连规则名都查不到时写「由一条不认领 Case 的规则回答」，不编一个兜底出来。没有任何规则应答的未命中请求不给
认领判定，避免把「没匹配」说成「兜底接管」。

`totals.hits` 只统计**现存**规则，因此顶栏合计一定等于下面可见接口卡之和。规则删掉后日志行还会保留到
清理周期结束，这些命中不进合计，而是单列为 `totals.orphanRules` / `totals.orphanHits`，界面在合计旁边标出
「另有 N 次命中来自已删除规则，未计入合计」，两边不再互相矛盾。

同一份判定也用在下发给前端 SDK 的 Case 目录（`GET /api/mock-client/config` 的 `interfaces[].cases[]`）：
一条只写「`X-Mock-Case` 存在」（legacy 头条件 `*`，或 `exists` / `contains` / `regex` 条件）的规则**不会**被
当成一个叫 `*` 的可切 Case 下发，也**不会**被标成 `fallback`（不带 Case 头的请求到不了它，写「没选就是它」
是假的）；它会带着 `conditions[]` 里的 `header X-Mock-Case` 那条读法一起下发，浮窗据此写明「按 X-Mock-Case
任意值 命中，点不了」。能命名的 Case 才带 `switchable: true`：结构化条件是 `equals` 一个 ASCII 值，
或 legacy 头里写了一个非 `*` 的值（后者按上面说的「包含」匹配）。规则名不能当 HTTP
头值时回落到规则名，行为不变。一条规则同时写了通配读法和命名读法（例如 legacy `*` 加一条
`equals ready` 条件）时，三处都按**命名读法**优先，叫法不会各说各话。
浮窗里的读法用中文写清楚是哪一种：`任意值`、`只要头存在`、`包含 del`、`完全相等 declined`、
`正则匹配 ^dec`——「包含」与「完全相等」不是一回事，前者会让一个更长的标记值也算命中同一个 Case。
工作台 Case 行的条件 chip 说同一套话（`page 完全相等 2`、`$.amount 包含 100`、`X-Plan 完全相等 pro`、
`sourceIp 属于列表 10.1.2.3`、legacy body 则写 `完全相等` / `包含` / `包含这些字段`），不再打印
`equals` / `contains` 这类算子字面量；`*` 一律读作 `任意值`，存在性读法不附带值（写了值就像在比较）。
词表只有一处真值：`mock-frontend-sdk/src/marker-labels.js`（导出为 `mock-frontend-sdk/marker-labels`）。
管理台在 `frontend/src/utils/endpointCases.js` 里保留一张同名镜像表——跨包 import 会把管理台 dev server
的文件白名单放宽到仓库根，代价大于收益——`endpointCases.test.js` 逐键比对两张表并把整张「算子 × 值」矩阵
在两边各渲染一次，所以任何一边改了说法，另一边的构建就会红。legacy 包含与结构化 equals 这两种读法都进了
隔离 CDP 门的真实请求（`/api/cases/pay` 走包含、`/api/cases/strict` 走 equals），卡片、合计、单条 Case 行
的命中数由门自己的流量台账算出而不是写死，两种读法的证据/认领文案因此在门里都实际渲染过一遍。

**把 Case 打包成场景：整套一键切换**

每个接口有了可切换 Case 之后，可以到左侧「场景切换」页把多个接口打包成一个业务场景（如「登录成功→下单→支付失败」）：新建场景 → 勾选接口 → 每个接口单选一个 Case →（可选）添加场景变量、给成员配「响应字段抽取」→ 点「启用」。启用后当前环境里**没带** `X-Mock-Case` 头的 `/mock/**` 请求就按场景选定的 Case 应答；带了显式头的请求仍以头为准，SDK/插件里手动选 Case 的行为完全不变。成员规则被停用、过期或删除时，对应接口自然回落到默认 Case，不会 404。「当前生效」是环境级状态：dev 和 sit 可以各启用各的场景。停用场景或删除场景（会自动清理生效引用）后一切照旧。场景启用时 `/api/mock-client/config` 还会附带 `scenario` 块把 Case 映射与变量下发给前端（旧版 SDK 会忽略这些新增字段）。**场景变量**（如 `orderId=O-777`）会在命中时渲染进响应 Body 与自定义响应头里的 `{{var.orderId}}` 占位符（裸名 `{{orderId}}` 也可以，未知名字原样保留方便发现拼写错误）；命中响应带 `X-Mock-Scenario-Active: <场景id>` 与 `X-Mock-Scenario-Vars: <变量名>` 回显头，调用日志的场景证据同样可见。**响应字段抽取**让变量跟着真实响应走：给某个成员配「目标变量 + 来源路径」（路径只认点号字段与数字下标，如 `data.order.id`、`items[0].sku`），该接口 Case 命中时就会从返回的响应体里抽出这个字段值存进场景变量，后续接口命中时用 `{{var.变量名}}` 直接读到最新值——动态抽取值会覆盖同名静态变量。抽取只支持标量（字符串/数字/布尔），失败不会破坏旧值：路径没命中记 `fail:not-found`、响应不是 JSON 记 `fail:not-json`，来源步响应的 `X-Mock-Scenario-Extract: <变量>=<结果>` 回显头与调用日志的场景证据都会如实记录。抽取值只存在服务进程内存里：停用场景、重新启用或服务重启后回到只有静态变量的状态。**步骤编排与成员条件**：场景编辑器里可以把成员从默认的「自由」切到「按步骤顺序」——之后只有按成员列表顺序依次命中才算数（例如必须先登录接口再下单接口，跳过或重复上一步都会回落到默认 Case），可勾选「循环」在走完最后一步后回到第 1 步；每个成员还能加一个条件（如 `tier` 等于 `gold`、`orderId` 存在），条件按「静态变量 + 前一步抽取的动态值」判断，不满足时该成员不注入、回落默认 Case。命中响应的 `X-Mock-Scenario-Step` 头（有序或有条件时出现）形如 `2/3:injected` / `1/3:waiting` / `3/3:done` / `1/2:condition-false`，一眼看出走到了第几步、为什么没注入；停用再启用或编辑保存场景后进度从第 1 步重新开始。生产环境不允许启用场景。对应 API：`GET/POST /api/projects/{projectId}/scenarios`、`PUT/DELETE /api/projects/{projectId}/scenarios/{id}`、`PUT /api/projects/{projectId}/scenarios/active?environment=dev`（body `{"scenarioId":N|null}`）。

#### 5）平台下发配置接口

```http
GET /api/mock-client/config?projectCode=PAY&envCode=dev
```

返回示例：

```json
{
  "enabled": true,
  "projectCode": "PAY",
  "envCode": "dev",
  "paths": ["/api/pay/orders"],
  "patterns": ["/api/pay/**", "/api/pay/orders/{id}"]
}
```

行为与限制：

- 只读接口，响应带 `Cache-Control: no-store`。访问判定只有一处：
  - 平台配了 `MOCK_CLIENT_CONFIG_TOKEN` → 必须带 `X-Mock-Client-Token`（常量时间比较），不匹配返回 `401 MOCK_CLIENT_TOKEN_INVALID` + `hint`；带真实登录会话可读（管理台/mockctl 不必拿到 token）。
  - 没配 token 但开了登录 → 匿名读取返回 `403 MOCK_CLIENT_TOKEN_NOT_CONFIGURED`，`hint` 说明两条出路（设 `MOCK_CLIENT_CONFIG_TOKEN` 或 `MOCK_CLIENT_CONFIG_REQUIRE_TOKEN=false`）；带真实登录会话可读。
  - 本机免登录模式直接放行，开发链路零配置。
- 暴露面要清楚：这份答案本身就是信息（项目里有哪些接口 path、当前环境），所以认证模式下不再匿名可读。token 是**只读**凭证，可以安全地交给前端项目（推荐只写进 `mock.config.json` 让插件在服务端发送，别打进 bundle）；它不能读规则响应体、不能改任何配置。
- 汇总当前环境**已启用且未过期**的 HTTP 规则路径并去重：纯字面量路径进入 `paths`，包含 `*` / `**` / `{var}` 的通配符进入 `patterns`；停用、过期和其他环境的规则不会返回。
- `envCode` 省略时使用项目默认环境；缺少 `projectCode` 返回 400。
- 项目不存在与环境不存在返回**完全相同**的载荷与文案（`200 / enabled: false / paths: [] / patterns: []` +
  「项目或环境不存在：请核对 projectCode 与 envCode（两者任一不存在都是这个答案）」）：不能再用猜 envCode 的方式确认某个
  projectCode 是否存在，排障时也不会因为两条文案不同而绕路。生产环境是第三种情况，明确说明「该环境标记为生产环境，平台不会下发
  mock 路径」——它需要的是换环境，不是核对拼写。完整对照见 [docs/mock-client-errors.md](mock-client-errors.md)。
- 该接口只下发路径白名单；具体请求是否命中仍由平台按规则的方法、条件、延迟等配置判定（条件不满足是 `MISS`，配合 SDK 默认的 `fallbackOn404: true` 会回退真实后端）。
- 排障：`bin/mockctl frontend check PAY --env dev [--config-token ...]` 原样打印接口答案（含 `code`/`hint`），`bin/mockctl frontend init` 用它生成 `mock.config.json`。
  管理台左侧「前端接入」页（项目/环境选定后）给出同一份配置、Vite/入口片段与 5 步清单，可直接复制。
- 接入期所有 code / missReason / `blockedReason` 的现象、原因、处置与验证集中在
  [docs/mock-client-errors.md](mock-client-errors.md)；403 响应体里的 `remediation` 就是该页对应条目的摘要。

#### 6）兜底：不使用 SDK/插件时的手写方式

如果暂时不接入 `mock-frontend-sdk/`，原来的手写请求白名单或 Vite proxy 分流仍然可用。

**手动方式 1：请求白名单 + 同源代理**

先在前端项目的 Vite 配置里，把 `/mock` 代理到平台，把 `/api` 代理到真实后端：

```js
// vite.config.js（你的前端项目）
import { defineConfig } from 'vite'

export default defineConfig({
  server: {
    proxy: {
      '/mock': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true
      },
      '/api': {
        target: 'http://real-api.example.com',
        changeOrigin: true
      }
    }
  }
})
```

再在请求封装里按路径白名单决定走 Mock 还是真实接口：

```js
// src/request.js
const MOCK_PROJECT = 'PAY'
const MOCK_ENV = 'dev'
const MOCK_PATHS = [/^\/api\/pay\//, /^\/api\/coupon\//]

export function request(path, options = {}) {
  const useMock = MOCK_PATHS.some((re) => re.test(path))
  const url = useMock ? `/mock/${MOCK_PROJECT}${path}` : path
  const headers = {
    ...(options.headers || {}),
    ...(useMock ? { 'X-Mock-Env': MOCK_ENV } : {})
  }
  return fetch(url, { ...options, headers })
}

// 走平台 Mock：实际请求 /mock/PAY/api/pay/orders，并带 X-Mock-Env: dev
request('/api/pay/orders', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: '{}'
})

// 不走 Mock：继续请求真实后端的 /api/user/profile
request('/api/user/profile')
```

平台里的规则路径仍然写 `/api/pay/orders`（不含 `/mock/PAY`），环境选 `dev`。

**手动方式 2：Vite proxy 直接按路径分流**

只想把某一段路径转发到 Mock 平台、业务代码完全不改时，可以在 Vite 里直接用 `rewrite` 改写路径并补环境头：

```js
// vite.config.js（你的前端项目）
export default defineConfig({
  server: {
    proxy: {
      '/api/pay': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true,
        rewrite: (path) => `/mock/PAY${path}`,
        headers: { 'X-Mock-Env': 'dev' }
      },
      '/api': {
        target: 'http://real-api.example.com',
        changeOrigin: true
      }
    }
  }
})
```

说明：

- `/api/pay/...` 会被改写成 `/mock/PAY/api/pay/...` 发到平台，其余 `/api/...` 继续去真实后端。
- 更具体的 `/api/pay` 必须写在更宽泛的 `/api` 前面，Vite 按配置顺序匹配代理。
- 这套配置属于前端项目本身；如果不用 Vite 代理而是直接跨域请求 `http://127.0.0.1:8081/mock/...`，请按 3.1 配置 CORS。

#### 7）分发给团队：本地目录、tarball 与私服

`mock-frontend-sdk` 目前未发布到公共 npm，仓库内的包有三种安装方式（均已实测），按场景选：

| 方式 | 命令 | 实际行为 | 适用场景 |
| --- | --- | --- | --- |
| 目录直挂 | `npm i -D file:<repo>/mock-platform/mock-frontend-sdk` | npm 建**符号链接**（`node_modules/mock-frontend-sdk -> 仓库目录`），SDK 源码改动即时生效 | 只在本机开发、或你正在同时改 SDK |
| tarball | 在 SDK 目录 `npm pack` 得到 `mock-frontend-sdk-<version>.tgz`，业务侧 `npm i -D file:./mock-frontend-sdk-1.1.0.tgz` | 真正**复制**安装，tgz 可提交、可走内网/离线分发，lockfile 不含个人路径 | 小团队共享、不便搭私服时 |
| 内部 npm 私服 | 在 SDK 目录 `npm publish --registry <内网 registry>`，业务侧 `npm i -D mock-frontend-sdk@<version> --registry <内网 registry>` | 标准包语义：版本不可变、可回退装旧版本 | 有私服、需要多项目统一升级节奏 |

注意：

- **`git+` 直装不可行**——仓库没有根 `package.json`/workspaces，SDK 只是子目录，`npm i github:…/mock-frontend-sdk` 会失败；要走远端分发就选 tarball 或私服。
- 打包只带 `files` 白名单里的内容（`src/`、`types/`、`README.md`、`package.json`，整包约 46 KB），零运行时依赖，`engines` 要求 Node ≥ 18，只有 ESM（`"type": "module"`，无 CJS 入口，老构建链需自行确认支持 `import`）。
- 子路径导出（`mock-frontend-sdk/vite`、`/config`、`/matcher`、`/marker-labels`、`/no-op` 等）在三种方式下都可用；TypeScript 项目把 `node_modules/mock-frontend-sdk/types/virtual-config.d.ts` 加进 `tsconfig.json` 的 `include` 即可，虚拟模块类型随包分发，私服路线不受影响。
- 私服上可复核当前已发布版本：`npm view mock-frontend-sdk versions --registry <内网 registry>`。

发版检查单（改动 SDK 后）：

1. SDK 目录跑 `npm test`（`node --test`，当前 95 个用例全绿才发）。
2. `package.json` 的 `version` 按 semver 递增（补丁修行为、次版本加导出/字段、主版本破坏兼容）。
3. `npm pack` 冒烟：在一个干净临时目录 `npm i file:<刚打出的 tgz>`，再动态 `import('mock-frontend-sdk')`、`import('mock-frontend-sdk/vite')`、`import('mock-frontend-sdk/marker-labels')` 确认可解析。
4. `npm publish --registry <内网 registry>`（或把 tgz 交付给使用方）。
5. 业务侧升级后，回归平台仓库 `scripts/verify-all.sh` 里的前端 SDK 相关门禁（如 `verify-frontend-sdk-*`），确保消费面没被导出变更打破。

### 3.3 探针接入（业务 Java 应用）

探针适用于三类需求：Java 方法 Mock、拦截业务应用发出的出站 HTTP 调用并改写为 Mock 响应、代理录制/回放。**仅使用 HTTP Mock、调用日志和调试台时不需要接入探针**，探针离线也不影响这些功能。

#### 1）获取 jar 并启动

无需给业务项目加编译依赖，只要在业务 JVM 启动命令最前面加 `-javaagent`：

```bash
java -javaagent:/absolute/path/to/mock-agent.jar=server=http://localhost:8081,projectCode=PAY,environment=dev \
  -jar your-app.jar
```

获取 jar 的两种方式：

- 管理台左侧菜单「探针接入」页面点击下载，下载接口为 `GET /api/projects/{projectId}/agent/download`，文件名为 `mock-agent.jar`。
- 或在平台仓库本地构建：`mvn -pl mock-agent -am package -DskipTests`，产物为 `mock-agent/target/mock-agent.jar`。

也支持配置文件：

```properties
# /etc/mock-agent.properties
enabled=true
base_url=http://127.0.0.1:8081
project=PAY
environment=dev
refreshSeconds=3
heartbeatSeconds=10
recordEnabled=false
```

```bash
java -javaagent:/path/to/mock-agent.jar=config=/etc/mock-agent.properties \
  -jar your-app.jar
```

配置优先级从低到高：**内置默认值 < 配置文件 < 环境变量 < `-javaagent` 启动参数**。配置文件路径也可用环境变量 `MOCK_AGENT_CONFIG` 指定。常用参数：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `server` / `base_url` | `http://localhost:8081` | 平台地址 |
| `project` / `projectCode` | `DEMO` | 接入的项目编码 |
| `environment` / `env` | 默认环境 | 接入的环境编码；编码不存在会报错，不回退 |
| `agentId` | 自动派生 | 可选的稳定实例标识，按主机 + 项目 + 环境 + 主类派生 |
| `refreshSeconds` | `3` | 规则刷新周期；`0` 表示只在启动时拉取一次 |
| `heartbeatSeconds` | `10` | 心跳周期，范围 1–3600 秒；启动时立即上报一次 |
| `httpIntercept` | `true` | 出站 HTTP 拦截总开关 |
| `httpInterceptClients` | `resttemplate,okhttp,apache4,apache5,feign,webclient` | 启用的客户端织入列表 |
| `httpInterceptTimeoutMs` | `3000` | 转发到 Mock 平台的超时（100–60000 ms），超时按未命中回退真实调用 |
| `httpInterceptMaxResponseBytes` | 4 MB | Mock 响应缓冲上限（1 KB–64 MB），超限回退真实调用 |
| `recordEnabled` | `false` | 本地录制 opt-in 开关；关闭时零抓取、零上传 |
| `recordMaxBodyBytes` | `256 KB` | 录制单请求/响应体上限（1 KB–1 MB） |
| `recordMaxEntries` | `200` | 探针本地录制队列条数上限（1–5000） |

常用环境变量：`MOCK_AGENT_BASE_URL`、`MOCK_AGENT_PROJECT`、`MOCK_AGENT_ENVIRONMENT`、`MOCK_AGENT_AGENT_ID`、`MOCK_AGENT_REFRESH_SECONDS`、`MOCK_AGENT_HEARTBEAT_SECONDS`、`MOCK_AGENT_HTTP_INTERCEPT`、`MOCK_AGENT_HTTP_INTERCEPT_CLIENTS`、`MOCK_AGENT_HTTP_INTERCEPT_TIMEOUT_MS`、`MOCK_AGENT_HTTP_INTERCEPT_MAX_RESPONSE_BYTES`、`MOCK_AGENT_RECORD_ENABLED`、`MOCK_AGENT_RECORD_MAX_BODY_BYTES`、`MOCK_AGENT_RECORD_MAX_ENTRIES`。

#### 2）在哪里确认探针在线

打开管理台「探针接入」页面，右上角切换到探针所在项目和环境，页面会列出当前环境的探针实例：在线/离线、实例 ID、主机、来源 IP、PID、环境、已加载规则数、最近心跳时间、离线原因、版本等。

在线判定：最近一次心跳时间不超过 `3 × heartbeatSeconds`。探针启动后会立即上报一次心跳；如果业务应用已启动但页面一直离线，先检查 `server` 地址、项目编码、环境编码以及业务 JVM 到平台的网络。

#### 3）出站 HTTP 如何被 Mock

给 HTTP 规则填写 `targetHost` 后，该规则不仅可通过 `/mock` 直调，也会下发给探针拦截业务应用对应的出站请求：

- `targetHost` 写法：主机名或主机:端口，例如 `api.pay.example.com`、`127.0.0.1:9000`；支持通配后缀 `*.pay.example.com`（可带端口）和 `[IPv6]` / `[IPv6]:port`。只填主机部分，不带协议、路径、空格或逗号，不做 DNS 解析。**不填 `targetHost` 的规则只通过 `/mock` 入口生效，不下发探针。**
- 支持的客户端：Spring `RestTemplate`、Spring 6.1+ `RestClient`（与 RestTemplate 共用织入点，由 `resttemplate` 开关控制）、OkHttp（同步/异步）、Apache HttpClient 4、Apache HttpClient 5、Feign、Spring `WebClient`。
- **不支持** JDK 自带 `java.net.http.HttpClient`。
- 拦截流程：探针周期性拉取带 `targetHost` 的启用 HTTP 规则 → 业务发起的出站调用先在探针本地按 host / method / path / header / query / body / 条件匹配 → 本地不匹配直接发真实请求，不访问平台；本地匹配则把原 method、query、body、headers 转发到平台 `/mock/{projectCode}{path}` 并带 `X-Mock-Env` → 只有平台响应头为 `X-Mock-Result: HIT` 时才用 Mock 响应返回给业务；平台未命中、报错、超时、响应为流式或超过大小上限时，探针回退真实请求。
- 生产环境下平台对探针返回空规则和 `X-Mock-Allowed: false`，探针清空缓存并停止拦截。
- 探针使用独立 HTTP/1.1 客户端访问平台且不走代理，不会递归拦截自己发往平台的请求。
- 业务侧不需要添加任何 Maven 依赖（反射织入）；探针只能织入启动时规则涉及的类，后续新增要拦截的类需重启业务 JVM。

#### 4）Java 方法 Mock 怎么工作

在「方法 Mock」页面新建规则，填写：

- 类名、方法名（例如 `com.example.demo.UserService` / `getUser`）。支持静态方法与实例方法，包括 `private` 实例方法和 `private static` 方法；类名必须填方法声明所在的类，且目标类需在探针启动时已纳入织入范围（运行中新增要拦截的类需重启业务 JVM）。同名方法的所有重载都会被拦截。
- 参数匹配 `argMatchType`：`NONE`（不限制参数）、`EQUALS`、`CONTAINS`、`REGEX`。参数文本规则：单参数取 `String.valueOf(arg)`，多参数取 JSON 数组文本。
- 返回 JSON `returnJson`：必须是合法 JSON，探针用 Jackson 转成方法真实返回类型；返回字符串时要写成带双引号的 JSON 字符串，例如 `"Hello"`；`void` 返回 `null`；转换失败会回退调用真实方法。
- 优先级 `priority`：同一类/方法有多条规则时按优先级降序生效。
- 环境、启停状态，以及可选的定向条件（见下面的“按 IP 定向”）。

保存时平台只校验格式；探针在下一轮刷新（默认约 3 秒）加载并回填校验结果。校验失败的规则及失败原因会显示在「方法 Mock」页面，该规则不会生效。

不用等探针上线也能验证规则：编辑器「更多」菜单里有「试推演」，弹窗按当前规则预填类名/方法名/参数示例与环境（API 为 `POST /api/projects/{projectId}/method-rules/evaluate`）。它复用与日志页「重新推演」同一个匹配引擎，直接回答「现在调用会命中吗、命中哪条、其余候选为什么不行」——只读，不产生任何调用日志，也未保存的编辑不参与推演。

可选：给业务项目添加 `mock-annotations` 依赖并使用 `@Mock` 注解，探针启动时会扫描 classpath 生成**未启用草稿**，需要人工到「方法 Mock」页确认返回值并启用后才生效；新增/删除注解方法需重启业务 JVM。详见 README §7.4。

#### 5）按 IP 定向怎么用

- **HTTP 规则的 `sourceIps`**：限制谁能调用这条 `/mock` 规则。匹配对象是平台服务端看到的 TCP 来源地址（`request.getRemoteAddr()`），不信任 `X-Forwarded-For`。支持单个 IPv4/IPv6、CIDR、逗号/空格分隔的多个值，留空表示不限；非法值保存/导入直接拒绝。示例：`127.0.0.1,10.20.0.0/16`。
- **方法规则的 `targetIps` 和 `targetAgentIds`**：控制规则下发给哪些探针实例。`targetIps` 按探针心跳/请求的 TCP 来源 IP 或 CIDR 过滤，同样不信任 `X-Forwarded-For`；`targetAgentIds` 按逻辑 `agentId` 列表过滤。两者都留空表示下发给该环境全部探针实例；同一优先级下定向规则的优先级高于通用规则。无效 IP 保存会被拒绝。

---

## 4. 规则能力

### 4.1 路径、方法与条件匹配

HTTP 规则支持的方法包括常见 HTTP 方法；路径写法：

- 精确路径：`/api/users/1`
- `*`：匹配单段
- `{var}`：匹配单段并可作为路径变量，例如 `/api/users/{id}`
- `**`：匹配任意多段，例如 `/files/**/meta`

HTTP 规则支持两套条件字段，可同时存在，所有条件按 **AND** 组合：

**新版条件匹配 `matchConditions`**（管理台规则编辑器的条件行）：

| 项 | 支持内容 |
| --- | --- |
| 来源 `source` | `HEADER`（请求头）、`QUERY`（查询参数）、`BODY`（JSON 请求体） |
| 算子 `operator` | `equals`、`notEquals`、`contains`、`regex`、`exists`、`notExists` |
| 字段 `field` | Header 名、Query 参数名，或 Body 的 JSONPath（仅 BODY 来源） |
| 值 `value` | `exists` / `notExists` 不填值；其余填字符串、数字或布尔值等 JSON 标量 |

细节：

- Header 和 Query 的字段名不区分大小写，这两类来源的 `equals` / `notEquals` / `contains` 忽略大小写，多值参数中任意一个值满足即可。`regex` 使用 Java 正则的 `find()`（部分匹配），需要整段匹配请自己写 `^...$`。
- Body 的 JSONPath 只支持一个子集：根 `$`、点号字段、`[数字]` 下标、引号字段（如 `$.order.items[0].sku`、`$['a.b']`）。**不支持** `..`、`[*]`、通配符等语法。
- Body 的 `equals` / `notEquals` 对数字字符串按数值等价比较（如 `"1000.00"` 与 `1000`）；`contains` / `regex` 作用于节点文本。
- 最多 50 条条件；单条字段名不超过 256 字符，正则不超过 512 字符，标量值不超过 4096 字符。
- 非法来源、算子、正则或 JSONPath 会在**保存或导入时**直接拒绝，提示信息带 `matchConditions` 和可读原因，不会留到运行时才报错。

示例：同一路径 `/pay` 的三条规则分别按不同条件命中：

```json
[
  {"source": "HEADER", "field": "X-Channel", "operator": "equals", "value": "blue"},
  {"source": "QUERY", "field": "scene", "operator": "regex", "value": "^pay_\\d+$"},
  {"source": "BODY", "field": "$.order.amount", "operator": "equals", "value": 1000}
]
```

**旧版匹配字段**（保持原有语义，老数据零迁移）：

- `matchHeaders`：值为 `*` 表示只要求 Header 存在；否则大小写不敏感地做“包含”匹配。
- `matchQuery`：值为 `*` 表示只要求参数存在；否则大小写不敏感地做等值匹配。
- `bodyMatchType`：`NONE` / `EXACT` / `CONTAINS` / `JSON`（JSON 子集匹配，不支持 JSONPath；需要 JSONPath 或算子请用 `matchConditions`）。
- `matchBody`：旧版 JSON Body 字段条件，支持 `equals` / `notEquals` / `gt` / `gte` / `lt` / `lte` / `regex` / `exists`。
- 旧字段与新版 `matchConditions` 同时配置时，两套条件都必须满足。

**匹配优先级与未命中**：

1. `priority` 降序；
2. 同优先级下，带来源 IP 条件（`sourceIps`）的优先于不限来源；
3. 有 Body 匹配的优先于无 Body 匹配；
4. 条件数量更多者优先；
5. 路径更具体者优先：字面段更多、通配段更少；
6. 最后按规则 `id` 升序。

未命中时返回 `404` JSON，带 `matched: false`、`missReason`、`traceId`，不会透传真实后端。`missReason` 常见值：`NO_RULE`、`MISSING_ENV`、`ENV_NOT_FOUND`、`HEADERS_MISMATCH`、`QUERY_MISMATCH`、`CONDITIONS_MISMATCH`、`BODY_MISMATCH`、`BODY_INVALID`、`BODY_TOO_LARGE`、`IP_MISMATCH`。

> 兼容例外：为兼容旧数据，旧版 body 条件不满足时，平台可能命中同路径、同方法且非 body 条件都满足的旧规则，并在响应头标记 `X-Mock-Match-Mode: fallback`。带新版 `matchConditions` 或 `matchBody` 的规则不满足时严格返回 `404`，不回落。

### 4.2 响应模板变量

响应体中可以写 `{{...}}` 模板变量，命中时渲染：

| 变量 | 说明 |
| --- | --- |
| `{{random.uuid}}` | 随机 UUID |
| `{{random.int:1:10}}` | 闭区间内的随机整数，最小值和最大值都包含 |
| `{{now}}` | 当前时间，ISO-8601 UTC |
| `{{seq}}` | 进程级递增计数，从 1 开始；后端重启后归零 |
| `{{request.method}}` | 请求方法 |
| `{{request.path}}` | 规则匹配后的请求路径（不含 `/mock/{projectCode}` 前缀） |
| `{{request.query.<name>}}` | Query 参数，例如 `{{request.query.scene}}` |
| `{{request.header.<name>}}` | 请求头，例如 `{{request.header.X-Trace-Id}}` |
| `{{request.pathvar.<name>}}` | 路径变量，例如规则 `/users/{id}` 可用 `{{request.pathvar.id}}` |
| `{{request.body}}` | 平台捕获并脱敏、截断后的请求体文本（日志预览上限 4KB），不要依赖它还原大报文或敏感原文 |
| `{{var.<name>}}` | 场景变量（如 `{{var.orderId}}`，裸名 `{{orderId}}` 亦可）：静态定义值与「响应字段抽取」的动态值都会参与渲染（动态覆盖同名静态），仅当环境启用场景时生效；未启用或名字未定义时原样保留，详见「把 Case 打包成场景」 |

`request.*` 的名称不区分大小写；请求里不存在的值会展开为空字符串；无法识别的变量会原样保留。命中响应中会带 `X-Mock-Result: HIT`、`X-Mock-Rule-Id`、`X-Mock-Delay-Ms`，有规则版本时带 `X-Mock-Rule-Version`，带 `X-Mock-Trace-Id`；场景开启步骤编排或有成员条件时另带 `X-Mock-Scenario-Step: <步>/<总数>:<injected|waiting|passed|done|condition-false>`。规则用 `X-Mock-Case` 头条件表达 Case 时，响应还会回显 `X-Mock-Case: <name>`（只有真的按该 Case 命中才回显），前端浮窗据此区分「切到了」和「被兜底忽略了」；环境有生效场景时另带 `X-Mock-Scenario-Active: <场景id>` 与 `X-Mock-Scenario-Vars: <变量名清单>`；该请求执行了响应字段抽取时再带 `X-Mock-Scenario-Extract: <变量>=<ok|fail:原因>`。

### 4.3 有状态响应序列

同一条命中规则可以配置多步响应序列，让第 1 次、第 2 次……调用返回不同状态或响应体：

- 在 HTTP 规则编辑器中配置响应序列：模式 `last`（默认，最后一步执行完后保持最后一步）、`loop`（循环）或 `random`（加权随机，每次请求按步骤权重抽一步）；最多 20 步。
- 每一步可覆盖状态码、Content-Type、响应体、响应头、延迟与故障注入（单步故障见 4.4 末节）；未覆盖的字段沿用规则本身配置。
- `random` 模式使用每步的 `weight`（整数 1–1000，不填按 1 计）；例如两步权重 9 和 1，大约 90% / 10% 的概率分别命中，适合模拟偶发失败、限流等概率场景。权重超出范围在保存和导入时会被拒绝。
- 步骤状态码范围 100–599；单步响应体 ≤256KB，总序列响应体 ≤1MB；单步延迟 0–60000ms；Content-Type ≤128 字符。
- 命中时在延迟之前消耗一步；带相同幂等键的重放不会推进序列。
- 响应头会带 `X-Mock-Sequence-Step`、`X-Mock-Sequence-Total`、`X-Mock-Sequence-Calls`、`X-Mock-Sequence-Mode`。
- 序列状态保存在内存中，按“环境 + 规则”隔离；默认空闲 24 小时后回收，最多 10000 个计数器。**后端重启后计数归零，多实例部署不共享计数。** `GET /api/http-rules/<ruleId>/sequence` 在 `random` 模式返回 `weights` 数组，不返回 `nextStep`。
- 查看/重置接口：

  ```bash
  curl -sS 'http://localhost:8081/api/http-rules/<ruleId>/sequence'
  curl -sS -X POST 'http://localhost:8081/api/http-rules/<ruleId>/sequence/reset'
  ```

- 生产环境不能保存启用的响应序列，只能查看、清除或保持不启用。
- 序列（含每步的状态码 / Content-Type / 响应体 / 响应头 / 延迟 / 权重 / 单步故障）会随项目导出包（bundle）一起导出，导入 / 克隆逐字段还原；回收站恢复同样保留完整序列。

### 4.4 延迟、超时与断连（故障注入）

**延迟**

- 在规则或序列步骤里设置延迟毫秒数（页面范围 0–60000）；步骤延迟优先于规则延迟。
- 实际生效的延迟会通过响应头 `X-Mock-Delay-Ms` 返回。
- 延迟期间请求被中断时返回 `500 DELAY_INTERRUPTED`。

**超时 / 断连注入**

规则可选配置 `faultInjection`，用来模拟下游「挂着」或「连接被掐断」，而不只是返回一个错误码。编辑器把它收成四个一键预设，默认「正常」，不会误伤别的规则：

| 预设 | 实际写入 | 调用方会碰到什么 |
| --- | --- | --- |
| 正常 | `faultInjection` 为空 | 正常返回状态码与响应体 |
| 慢 N 秒 | `delayMs = N * 1000` | 等 N 秒后仍拿到完整响应 |
| 超时 | `{"mode":"timeout","holdMs":N}` | 连接挂住 N ms（1000–60000，默认 15000）后被服务端断开，拿不到响应体 |
| 断连 | `{"mode":"reset"}` | 命中后立即断开，一个响应体字节都不发（断连没有挂起时长，保存时 `holdMs` 会被清空） |

- **发生位置**：故障注入排在命中链路的最后一步——路径/方法匹配、优先级与 Case 选择、响应序列取步、模板渲染、`delayMs` 延迟、证据响应头都已完成，只差「把响应交给调用方」时被拦下。所以它不会改变哪条规则命中，也不会跳过任何匹配条件。
- **与响应序列、Case 的组合**：序列照样按命中推进（`X-Mock-Sequence-Step/-Calls` 已写入证据头，断开连接不会把这一步退回），幂等重放仍然不推进；Case 选择、批量生成的规则、导入导出的规则都按各自的匹配结果决定是否中招，故障只是「命中之后要不要把连接打断」。想「第 1 次正常、第 2 次断连」不必再拆成两条规则，见下方「单步故障」。
- **证据**：断开前状态行与证据头已经发出，因此调用方（以及控制台日志）能看到 `X-Mock-Fault: timeout|reset` 与 `X-Mock-Fault-Hold-Ms`；调用日志的状态记为 `000`，说明写清「响应头已发出，响应体（N 字节）未返回，连接由服务端关闭」，规则列表和接口工作台会显示「超时 / 断连」标记，避免被误读成平台故障。
- **谁能中招**：只有命中该规则的请求。预设「正常」或未配置时行为与以前完全一致；同前缀下的其他路径、未命中的请求不受影响。
- **重试语义**：带 `Idempotency-Key` 的请求如果因故障断开，本次幂等声明会被释放而不是记为完成，重试会重新执行规则（再次断开），不会被当成成功响应重放。
- **挂起并发护栏（仅防误配置）**：慢响应 `delayMs` 与超时故障 `holdMs` 都是在请求线程里等待，单条高频长挂起规则理论上可以把线程池占满、连控制台都失去响应。平台默认允许同时挂起最多 **64** 个请求（环境变量 `MOCK_FAULT_HOLD_MAX_CONCURRENT` 调整，`0` = 不限制）；限内的 1–60s 挂起行为与之前完全一致。超限的请求**不排队**：慢响应立即完整作答、超时故障立即掐断，响应头带 `X-Mock-Hold-Throttled: delay|timeout|delay+timeout`，调用日志同样写明「已达上限、未挂起直接断开 /（护栏跳过 N ms 挂起）」，绝不静默伪装成「没配故障」。故障日志行仍保持 `000` 前缀，5.6 的「只看故障注入」过滤不受影响。
- **进程内调用**：探针/Agent 这类没有真实 Socket 的调用路径拿不到「断开」，会退化为空响应体但仍带 `X-Mock-Fault`，不会挂住线程。
- **生产环境**：与其他守卫一致——生产环境禁止保存启用的故障注入规则，清空故障仍然允许，便于收尾。
- **导入导出**：OpenAPI 导出写入 `x-mock-fault` 扩展并给出警告，重新导入本平台可还原；第三方工具会忽略该扩展（`x-mock-fault` 仍是规则粒度，不表达单步故障）。Postman 导出无法表达，会提示。项目导出包（bundle）携带 `faultInjection` 与 `responseSequence`（含每步延迟/权重/响应头/单步故障），导出 → 导入逐字段还原，跨项目导入/克隆后行为保持一致；不含这些字段的旧包照常导入（按「无该配置」处理）。

**单步故障（响应序列按步覆盖）**

响应序列的每一步也可以自带故障，编辑器在每步的「本步故障」下拉里给三态（步骤标题上会出现故障徽标提示这一步会断开）：

| 选择 | 实际写入 | 这一步的行为 |
| --- | --- | --- |
| 跟随整条规则 | 不写（留空） | 规则配了故障就中招，没配就正常——与旧行为完全一致 |
| 正常返回 | `{"mode":"none"}` | 即使规则本身配了超时/断连，这一步也完整作答 |
| 挂起后中断 / 立即断连 | `{"mode":"timeout","holdMs":N}` 或 `{"mode":"reset"}` | 只有这一步用该故障，覆盖规则级设置（挂起时长同样限 1000–60000 ms，断连会清空 `holdMs`） |

- 典型配法：`第 1 步正常 → 第 2 步断连 → 第 3 步超时 1s`，或整条规则挂超时、唯独某一步选「正常返回」验证调用方的兜底分支。
- 生效位置、证据头（`X-Mock-Fault` / `X-Mock-Fault-Hold-Ms`）、调用日志 `000` 与「连接断开」措辞、挂起并发护栏、幂等释放，全部沿用上面的规则级契约，只是「用哪个故障」改为先看步、步没配再回落规则。
- 编辑序列步骤（含改单步故障）会重置该规则的计数，从第 1 步重新走；旧规则与旧导出包没有这些字段，照常导入并按「跟随整条规则」处理。
- 生产环境守卫不变：生产环境仍禁止保存任何启用的响应序列，单步故障自然也在禁止范围内。

> 浏览器 `fetch` 在连接被断开时只会得到一个网络错误（`TypeError: Failed to fetch`），拿不到响应头，所以前端 SDK 的浮窗只在 Case 目录上标注「会超时 / 会断连」，不假装读到了 `X-Mock-Fault`。

**保存与启用前的轻确认**

故障规则的「效果」很容易被人误当成 bug，所以凡是要让故障真实生效的动作，页面都先用一句话讲清后果再执行（文案同源，`frontend/src/utils/faultLog.js`）：

- 编辑器保存带 `timeout` / `reset` 的规则时，弹「本规则会制造超时 / 断连」确认，正文写明命中请求将收不到响应体、挂起多久或立即断开，以及「其他规则、未命中的请求不受影响」；纯延迟（慢 N 秒）与「正常」不打扰。
- 从规则列表把一条**已停用**的故障规则直接开关启用，走同一套轻确认（按钮为「确认启用」，文案由 `faultEnableConfirmText` 与保存共用同一影响描述）；批量启用里若混有带故障的停用规则，会用 `faultBatchEnableConfirmText` 汇总列出规则名再确认一次。取消则不发请求、规则保持原状。
- 批量向导选「超时 / 断连」时同屏提示「本批 N 条都会中招」，见 4.7。

### 4.5 按 IP 定向

HTTP 规则的 `sourceIps` 使用方法见 3.3 第 5 点。补充：

- 留空表示不限制来源；
- 匹配的是平台服务端 TCP 来源 `remoteAddr`，不信任 `X-Forwarded-For`；
- 非法 IP/CIDR 在保存和导入时拒绝，不做 DNS 解析。

### 4.6 有效期与提示

- **页面新建 HTTP 规则默认“永久”**（可选 1 小时 / 1 天 / 7 天 / 永久）；方法规则页面新建也默认“永久”。直接调用 API 新建且既未传 `expiresAt` 也未传 `permanent` 时，后端默认 24 小时。
- 编辑规则时页面默认“保持当前有效期”；API 更新时省略 `expiresAt` 和 `permanent` 也保持原值。
- 过期规则在运行时立即不参与匹配，且后台定时任务会停用并记入活动流。
- 单条 HTTP 规则响应体上限 10MB，超过会被保存校验拒绝。

### 4.7 批量 Mock 向导与批量修改

「HTTP Mock」页面右上角「批量 Mock」（空态时为主按钮）打开 3 步向导：**选范围 → 设条件与返回 → 确认并生成**，成功后进入结果页。它复用现有规则校验、冲突判定与优先级排序语义，不新增匹配语义，也不新增数据表。

**第 1 步：选范围**

- 先选目标环境和请求方法（默认 `ANY（所有方法）`）。调用 `/mock/{projectCode}{path}` 时仍必须显式带 `X-Mock-Env: <env>`；没带会返回 `400 MISSING_ENV`，规则未命中或条件不满足返回 `404`（不会透传真实后端），页面统一提示「404 NO_RULE」。
- **按路径前缀**（默认）：填一个前缀生成 1 条通配规则。输入会做规范化：去空白、补/去前导 `/`、合并重复 `/`、去尾 `/`、剥离尾部 `/**` / `/*` / `**`，例如 `/api/pay/` → `/api/pay`，最终规则路径为 `/api/pay/**`；有变化时页面显示「已规范化」。只接受字面路径段，不能带 `?query`、`#hash`、空白、通配符或 `{id}` 占位符，最长 200 字符。
- **根级通配拦截**：`/**`、`/*`、`/{id}`、`/` 以及等价的全路径吞并写法会吞掉整站接口，前后端都会以 `400` 可读错误拒绝（`不支持根级通配，会吞掉整站所有接口`），并给出 `/api/**`、`/api/pay/**` 改写建议；单条规则编辑/接口同样拦截根级通配。想覆盖整份文档请用「从文档导入」。像 `/api` 这样的单段前缀允许保存但会提示「比较宽」。
- **选接口清单**：来源可选 `OpenAPI 文档`（复用现有导入解析，选择文件后按文档里的 method+path 列出接口）或 `最近调用（24h）`（来自当前环境最近 24 小时 HTTP 调用日志）；支持按路径/名称/标签搜索、按标签分组、全选当前结果，按 method+path 去重，至少勾选 1 个接口。选中的接口生成 N 条精确规则。
- 已有启用规则与新范围重叠时会出现 info 提示，可点「查看这些规则」。
- 生产环境在入口置灰；即使绕过界面调用接口，服务端也会拒绝。

**第 2 步：设条件与返回**

- **统一条件**（可选）：支持 Header / Query / Body 三种来源，多条条件按 **AND** 组合；Header/Query 需要 key 与 value，Body 的字段需为合法 JSONPath 或 JSON，key 重复、算子不支持、正则非法等会内联报错并禁用下一步。`来源 IP（需后端支持）` 本期置灰不可选，不做按域名 Host 匹配。
- **返回策略**三选一：
  - `统一响应体`（默认）：状态码 200、`Content-Type: application/json`、默认响应体 `{"code":0,"message":"ok","data":{}}`，可格式化或插入示例；非法 JSON 会阻止进入下一步或生成。
  - `按 OpenAPI 文档批量生成`：每接口按文档示例生成一条精确规则（需在「选接口清单」勾选了 OpenAPI 接口）。
  - `从最近请求录制生成`：使用最近 24 小时调用日志生成精确规则。**限制**：调用日志只保留 `responseSummary`，不保存完整响应体；若摘要本身是合法 JSON 则直接作为响应体，否则包装成 `{"recordedSummary":"..."}`，不是真实响应回放。没有最近记录时页面会提示并可直接「改用统一响应体」。
- **生效期**：默认永久有效（对应 `permanent: true`），也可指定未来时间。**规则名称**留空时按 `/api/pay 前缀 Mock`（或各接口名称）自动生成。
- **响应方式**（默认「正常」）：整批共用的一键预设 `正常 / 慢 N 秒 / 超时 / 断连`，写法与单条规则编辑器完全一致（见 4.4）。选「超时 / 断连」时本批每条规则都会带上 `faultInjection`，确认页摘要会明确写出将写入的内容；非法挂起时长（超出 1000–60000ms）在本地就拦下，不会等服务端报错。留默认不会给已有规则加故障。

**第 3 步：确认并生成**

- 核对 9 项摘要（环境、范围、方法、匹配条件、响应策略、响应方式、生效期、规则名称、预计生成条数）与规则预览。进入本步会调用预检接口；若预检结果与首次不同，会提示摘要已刷新。
- **立即启用**默认勾选，生成后直接生效；取消勾选则保存为停用草稿，提交按钮变为 `生成并保存为草稿（N 条）`，草稿不会响应任何流量，可在规则列表启用。
- **重复规则不静默覆盖**：如果已有「方法+路径+条件」完全相同的规则（或同批次内完全重复），预检/创建会报冲突。页面弹「已存在相同路径的规则」确认框，默认主按钮为 `打开已有规则`，也可显式选 `仍然新建重复规则`（`force=true`）新建副本，原规则不会被修改或覆盖。
- **原子回滚与重试**：一次批量创建的所有规则在同一个事务里写入，任何一条校验或冲突失败都会整体回滚，不会留下半成品；页面会保留已填配置并显示 `生成失败，未创建任何规则`，主按钮变为 `重试`，重试沿用同一个幂等键。
- **幂等键**：请求体 `idempotencyKey` 或查询参数/请求头 `Idempotency-Key` 均可。同一项目、同一动作、同一键在内存中缓存 10 分钟，重放会返回原结果（`replayed: true`）且不重复写入；同键不同载荷返回 `400`。缓存不落库，**后端重启后失效**，最多保留 512 条。

**成功后**

- 结果页展示状态 `已生成，立即生效`（草稿显示 `已保存为草稿`）、入口 URL、`X-Mock-Env` 与条件 chip、可直接复制的 curl（已包含 `X-Mock-Env` 和 Header/Query/Body 条件）。
- `试试调用` 会从页面带条件真实请求 `/mock/...` 并展示状态码、耗时、命中规则与响应体；本批选了「超时 / 断连」时这次调用失败正是预期结果，页面会照直说明（连接被服务端断开，响应体不会到达）并显示 `故障注入 timeout|reset`，可据此确认故障已生效；草稿态不提供调用与结果卡，可 `去规则列表启用`。也可 `再加一个前缀` 继续生成。
- 退出向导时若已有改动会二次确认（`退出批量 Mock？`），退出不会保存未提交配置，也不影响已生成规则。

**列表页配套能力**

- 通配规则（路径含 `**` / `*` / `{var}`）在列表中带紫色 `通配` 标识，悬停说明覆盖该前缀下所有接口。
- 通配规则行菜单首项为 `加精确例外`：打开新建规则右栏并预填前缀下带尾斜杠的路径（如 `/api/pay/**` 预填 `/api/pay/`），编辑时会展示遮蔽预览「原命中 /api/pay/** → 保存后命中 /api/pay/settlements」；保存一条精确路径即可覆盖该接口。新建规则的路径下方也提供 `想一次覆盖整个前缀？用「批量 Mock」` 快捷入口。
- 列表多选 ≥1 条后，批量栏新增 `加条件`、`改响应` 和 `清空选择`：
  - **加条件**（约 660px 弹窗）：默认一行 Header 条件，可追加 Header/Query/Body；先自动预检并显示将影响条数与遮蔽告警（例如某条规则可能被更精确规则遮蔽）；确认后把新条件 **AND 追加**到每条规则原有条件上，原条件不丢失。提交按钮为 `确认修改 N 条`。
  - **改响应**（约 620px 弹窗）：统一设置状态码（100–599 的整数）与 JSON 响应体，`Content-Type` 固定 `application/json`；预检会提示所选规则当前响应一致或「不一致」——不一致时明确警告继续保存会统一覆盖；**匹配条件保持不变**。
  - 这两个批量修改同样要求非生产环境（生产环境按钮置灰，服务端也拒绝）且整批原子提交：任一条失败整体回滚，页面提示未修改任何规则并可重试。提交中锁定按钮与关闭。

**对应接口**

```bash
export PROJECT_ID=1
# 预检（dry-run）：prefix 示例；也支持 range.type=interfaces + interfaces[...]
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/batch/preview" \
  -H 'Content-Type: application/json' \
  -d '{"environmentId":2,"method":"ANY","range":{"type":"prefix","pathPrefix":"/api/pay/"},
       "conditions":[{"source":"HEADER","field":"X-Mock-Case","operator":"equals","value":"v1"}],
       "response":{"statusCode":200,"contentType":"application/json","responseBody":"{\"ok\":true}"},
       "priority":0,"enabled":true,"permanent":true}'

# 原子批量创建：把预检返回的 rules 原样提交；冲突时返回 409（force=false）
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/batch?force=false" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: my-batch-001' \
  -d '{"rules":[...]}'

# 批量加条件（AND 追加）与批量改响应（覆盖响应、条件不变）
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/batch/conditions" \
  -H 'Content-Type: application/json' \
  -d '{"ruleIds":[10,11],"conditions":[{"source":"HEADER","field":"X-Mock-Case","operator":"equals","value":"v1"}],"dryRun":true}'

curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/batch/response" \
  -H 'Content-Type: application/json' \
  -d '{"ruleIds":[10,11],"statusCode":503,"contentType":"application/json","responseBody":"{\"down\":true}","dryRun":true}'

# 同一接口也能改「响应方式」：显式传才生效，缺省即保持不变（不会清掉已有的超时/断连配置）
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/batch/response" \
  -H 'Content-Type: application/json' \
  -d '{"ruleIds":[10,11],"statusCode":200,"responseBody":"{\"ok\":true}","faultInjection":{"mode":"reset"},"dryRun":true}'
```

- 批量创建一次最多 200 条规则；预检与创建共用同一套校验与冲突判定。
- 生产环境：预检、创建、批量加条件、批量改响应（含 dry-run、停用规则）一律 `400` 拒绝，不产生任何写入。
- `dryRun: true` 的加条件/改响应只返回 `affected`、`shadowed` 或 `mixedResponses`，不写库；提交时可带 `idempotencyKey`。`mixedResponses` 同时比较状态码、响应体与响应方式（`faultInjection.mode`），一批里有人配了超时、有人正常返回时会被标出来，避免一次统一覆盖悄悄改掉故障测试。

**空态一键造样例**

「HTTP Mock」在**当前环境还没有任何规则**的空态里提供「一键造超时/断连样例」按钮（生产环境禁用），让新手在空环境里也能立刻体验故障链路：

- 弹一次轻确认选择效果：「断连（立即中断）」或「超时（挂起后中断）」，正文写明只新增 1 条、不改动任何已有规则。
- 样例载荷由 `buildFaultSampleRequest` 生成：路径固定 `/api/fault-sample`、方法 ANY、启用中、永久有效，名字为「故障样例·超时（可随时删除）/ 故障样例·断连（可随时删除）」，超时默认挂起 15000 ms；与编辑器、批量向导共用同一套故障口径。
- 创建成功后出现「故障样例已就位」提示条：给出真实入口 `/mock/{projectCode}/api/fault-sample`、试跑「复制 curl」与「一键删除样例」；样例规则被删除（哪怕从列表删）后提示条自动消失，路径恢复未命中 404，环境不留残留。

---

## 5. 导入导出与工具

以下工具都在「HTTP Mock」页面顶部入口，接口均为平台 API。管理台会使用当前项目/环境；直接调 API 时请把 `<projectId>`、`<envId>` 换成实际数字 ID（可在项目/环境接口或页面地址中获取），环境编码用 `environment` 参数传递。

### 5.1 OpenAPI / Postman 导入

点击「HTTP Mock」→「从文档导入」：

1. 选择 OpenAPI 3.x、Swagger 2 或 Postman Collection v2.1 文件（JSON/YAML，自动识别，最大 20MB）。Postman 只提取请求元数据和保存的示例响应，忽略脚本、认证、Cookie。
2. 选择目标环境，按需勾选“只导入带示例的响应”“把必填参数作为匹配条件”“去除文档 basePath”等选项，可统一设置过期时间。
3. 先看预览：区分新增 / 冲突 / 未变化 / 不支持的操作，可勾选要导入的行。
4. 执行导入；冲突策略 `skip`（默认）跳过同名 method+path，或 `overwrite` 覆盖。同一 method+path 重复时只导入第一条。
5. 生产环境禁止导入；导入需要在目标环境有编辑权限。

对应接口（multipart 上传）：

- 预览：`POST /api/projects/{projectId}/http-rules/import/openapi/preview`
  - 表单字段：`file`、`environmentId`；可选 `onlyWithExample`、`includeMatchConditions`、`stripBasePath`、`expiresAt`
- 执行：`POST /api/projects/{projectId}/http-rules/import/openapi/execute`
  - 除上面字段外，还需要预览返回的 `specHash`；可选 `conflictStrategy`（`skip` / `overwrite`）、`include`（选中的操作 key）

### 5.2 OpenAPI / Postman 导出

在「HTTP Mock」顶部「导出」选择格式，或直接调用（只读，生产环境也可以导出）：

```bash
export PROJECT_ID=1
curl -fL "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/export/openapi?environment=dev" \
  -o PAY-dev-openapi.json
curl -fL "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/export/postman?environment=dev" \
  -o PAY-dev-postman.json
```

- OpenAPI：导出 OpenAPI 3.0.3，`servers` 指向 `/mock/{projectCode}`；规则 ID、优先级、启用状态、路径、条件、响应序列、来源 IP、过期时间等通过 `x-mock-*` 扩展保留；重复 method+path 放入 `x-mock-alternates`，任意方法写 `x-mock-any-method`。有兼容性转换时通过响应头 `X-Mock-Export-Warnings-Count` 和 URL 编码的 `X-Mock-Export-Warnings` 给出说明，页面会提示。
- Postman：导出 Collection v2.1，集合变量 `baseUrl` 为 `http://localhost:8081/mock/{projectCode}`，请求自动带 `X-Mock-Env`；响应序列无法在 Postman 中表达，会警告并忽略，需要保留序列请用 OpenAPI 导出。

### 5.3 OpenAPI 覆盖率

「规则分析」→「OpenAPI 覆盖率」：上传文档，查看当前环境已覆盖/缺失的接口，以及文档外的多余规则。分析本身只读，需要 VIEW 权限，最大 20MB；勾选同步动作后可在同一弹窗「一键同步契约差异」写回规则（见下）。

```bash
export PROJECT_ID=1
export ENV_ID=2
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/coverage/openapi" \
  -F "file=@openapi.yaml" \
  -F "environmentId=${ENV_ID}"
```

结果按操作区分 `covered`、`missing`、`disabled`（仅存在停用规则）、`expired`（仅存在过期规则）、`unsupported`，返回总体覆盖率 `coveragePercent` 和文档外规则警告。

分析完成后弹窗下方会出现「一键同步契约差异」动作区，三个动作各自独立开关、默认只开「补缺失规则」（需要 EDIT 权限）：

- **补缺失规则**（`createMissing`，默认开）：为文档里缺失的操作按示例响应新建规则；通配/前缀规则已能匹配到的操作算已覆盖，不会被重复建。
- **覆盖响应漂移**（`updateChanged`，默认关）：仅当同 method+path+目标的规则属于当前用户且响应内容与文档不一致时，用文档示例更新该规则的响应，规则的启用状态、优先级、过期时间不动。
- **停用文档外规则**（`disableExtra`，默认关）：把不在文档里的启用规则停用，绝不删除。

任何人都不动的情况会列入 `pendingReview` 返回：他人创建的规则、只有停用/过期规则且内容有漂移的操作。勾选了「覆盖」或「停用」时页面会先弹二次确认；纯补缺失直接执行。生产环境一律拒绝写入；同步写回的每条改动都走正常规则保存链路，版本历史可逐条回滚。同步成功后弹窗会自动重跑一次只读分析，覆盖率按落库现状重算。

```bash
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/contract/sync" \
  -F "file=@openapi.yaml" \
  -F "environmentId=${ENV_ID}" \
  -F "createMissing=true" -F "updateChanged=false" -F "disableExtra=false"
```

返回 `summary`（operations/created/updated/disabled/covered/unsupported/skippedMissing/batchDuplicates/pendingReview/extraRules）与 `created[]`、`updated[]`、`disabled[]`、`pendingReview[]` 明细；整个批次是一个事务，写失败全部回滚。

### 5.4 规则体检

「规则分析」→「规则体检」：列出当前环境规则中值得处理的问题，只读。常见问题类型：

- `EXPIRED`：已过期；`EXPIRING_SOON`：24 小时内过期；
- `DISABLED`：已停用；
- `DUPLICATE`：同 method + path + targetHost 重复；
- `NEVER_HIT`：创建超过 7 天且从未命中；
- `UNUSED`：最近命中超过 30 天。

```bash
curl -sS "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/diagnostics?environment=dev"
```

### 5.5 响应契约校验

「规则分析」→「响应契约校验」：上传 OpenAPI/Swagger 文档，把当前环境规则实际配置的响应体按文档 schema 校验。只读；需要 VIEW 权限，最大 20MB。

```bash
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/contract/openapi" \
  -F "file=@openapi.yaml" \
  -F "environmentId=${ENV_ID}"
```

- 支持 `type`、`required`、`enum`、`nullable`、`items`、嵌套对象，以及 `date`、`date-time`、`uuid` 格式。
- 非 JSON 响应、空响应体、超过 512KB 的响应体、包含 `{{` 模板变量的规则会跳过并标记 `skipped`，不做误报。
- 页面会显示规则、对应文档操作、字段路径和错误 keyword，便于定位。

### 5.6 调用日志与调试台

- 「调用日志」支持按类型（HTTP / METHOD / MQ / CACHE）、是否命中、环境、实例、Trace ID、Header、规则 ID、路径等筛选，另有「只看故障注入」勾选框（对应接口 `GET /api/projects/{projectId}/logs?fault=true`，导出 `logs/export?fault=true` 同样生效）；默认保留 90 天。
- 故障注入的调用在列表与详情里显示「故障 · 超时」「故障 · 断连」中文徽标，而不是裸的 `000` 状态码：徽标从日志摘要解析（`faultFromLog`，正则与后端 000 摘要同口径），悬停说明写全「响应头已发出、响应体（N 字节）未返回、连接由服务端关闭」与挂起时长，避免 000 被误读成平台故障。
- HTTP 日志详情支持「复制 curl」：按日志里的方法/路径/查询/请求头/请求体一键生成可粘贴终端复现的命令（自动带 `X-Mock-Env`，敏感请求头保持日志里的 `***` 脱敏形态，不会伪造密钥）。
- 导出 CSV 复用当前过滤条件（无分页），最多导出最近 10000 行，响应头 `X-Export-Count` / `X-Export-Truncated` 说明是否截断：

  ```bash
  curl -fL "http://localhost:8081/api/projects/${PROJECT_ID}/logs/export?type=HTTP&environment=default" \
    -o logs.csv
  ```

- 日志请求体预览上限 4KB 且会脱敏；详情接口为 `GET /api/projects/{projectId}/logs/{logId}`。
- 「调试台」可以手工填 method/path/query/header/body 或选择已有规则回填（旧版 matchHeaders/matchQuery/bodyMatchType 会回填），发真实请求到 `/mock/{projectCode}{path}`，自动补当前环境的 `X-Mock-Env`，填写 body 时会补 JSON `Content-Type`。对使用新版 `matchConditions` 的规则，需要在调试台手工补上对应 Header / Query / Body。
- 调试台会区分“未命中返回的 404”和“规则故意返回的 404”：以后者要检查是否带 `X-Mock-Result: HIT`。

### 5.7 日志重放（HTTP / MQ / 方法 / 缓存）

「调用日志」不再只有 HTTP 能重放。选中一条记录点顶部按钮，或进入批量模式勾选最多 50 条一键重放：后端 `POST /api/projects/{projectId}/logs/replay` 按类型复用**现有**引擎，保证证据链与真实流量一致，不另起一套。

| 类型 | 重放方式 | 结果里能看到 | 是否产生新日志 |
| --- | --- | --- | --- |
| HTTP | 把记录里的方法/路径/query/请求头/请求体原样打回本实例 `/mock/{projectCode}...`，真实走一遍命中链路 | HTTP 状态、命中规则 `#id`、新日志 Trace ID（一键「查看本次重放的新日志」） | 会（新行带全套 `X-Mock-*` 证据头） |
| MQ | 从记录定位原主题（规则 → 主题，或解析 `publish {topic名}` 目标）后用录下的消息体重新发布，与「MQ 工作台」同一发布入口 | 新消息 ID、回复消息、命中规则名（可跳「MQ 工作台」查看） | 会（MQ 类型新行） |
| 方法 | 复用探针诊断同一个候选匹配器（`MethodEvaluationService`）做「推演」：按当前规则重算这条类名/方法名 + 参数会命中哪条、为什么 | 将命中/暂不命中、返回内容、每个候选的失败条件（可直接跳规则编辑） | 不会（明确标注「不产生新日志」） |
| 缓存 | `get` 记录按当前环境把该 key 重新读一次（走 `CacheService`，与缓存工作台读取同一入口）；`set/delete/flush` 写记录没有可重放语义，直接拒绝并给出该 key 的**现状** | get：命中与否、「原始记录 → 现在」对照（如 `HIT → EXPIRED`，TTL 效果一眼可见）、当前值、到期时间；写：原因 + 当前是否还有值/值摘要/到期情况 + 一键「到缓存工作台看这个 key」 | get 会（新行按调用链记录，与工作台读取同证据）；写不会 |

要点：

- **脱敏值不伪造**：日志请求头里的 `***` 会跳过并在结果里提示跳过数量；方法记录参数含 `***` 时标注「按脱敏文本比对」。MQ 重放同样受生产环境守卫约束，生产一律拒绝。
- **故障规则重放**：命中带 `timeout` / `reset` 的规则时响应头照常读回、响应体截断——结果明说「这正是预期效果」，并给出新日志 Trace ID 作为证据。
- **不可重放给原因**：缺路径、缺环境、MQ 主题已删除且无法定位等记录，结果行给出 `reasonCode` + 中文原因 + 下一步建议（去哪个工作台补做）；批量里其他记录照常执行，全部拒绝时页面给轻提示不静默。
- **CACHE 的替代验证路径**：缓存值是服务端写的，日志解释不了「现在还在不在、还对不对」，所以 `get` 行按钮叫「重放读取」——真实重读一次，新日志进证据链，并用「原始记录 → 现在」对照直接演示 TTL 过期（`HIT → EXPIRED`）与键被删除（`HIT → KEY_NOT_FOUND`）；`set/delete/flush` 行按钮是「为何不能重放」，点开说明为什么（日志里只存了值的文本摘要、delete 的旧值没留、flush 是整个环境）并给该 key 当前状态。两种结果行都能一键「到缓存工作台看这个 key」，跳过去后地址栏带 `?key=`、搜索框已按它预填。生产环境的缓存 Mock 恒为未命中且不落日志，所以生产 get 也会单独拒绝（`CACHE_PRODUCTION`），提示去非生产环境验证。
- **旧入口保留**：HTTP 记录仍有「改参重放（调试台）」，把 method/path/query/headers/body 带入调试台自动发送，适合调整参数再试。
- **没有日志也能问「现在会命中吗」**：方法规则工作台编辑器「更多」→「试推演」（见 §3.3 第 4 小节）走同一个 `MethodEvaluationService` 推演引擎，入口在规则侧、只读不落日志；日志页的「重新推演」适合回看某次真实调用，「试推演」适合验证规则本身。

### 5.8 时间趋势（近 1 小时到 30 天五档）与异常命中提示

Case 工作台和规则行都能打开「时间趋势」弹窗（Case 卡片点「趋势」、规则行菜单点「本规则时间趋势」、工作台顶栏点「时间趋势」看全环境），把最近调用按桶画出来，一眼看出流量形状和异常：

- **窗口五档切换**：近 1 小时（按分钟）/ 近 6 小时 / 近 24 小时（按小时）/ 近 7 天 / 近 30 天（按 UTC 自然日）；桶按整点/整分/自然日对齐，空桶补零，所以柱子加起来永远等于顶部汇总数。数据直接来自现有调用日志字段，**没有新表、不需要迁移**。
- **三种颜色**：绿色 = 命中，红色 = 没命中（MISS），橙色段 = 命中里被超时/断连故障注入拦截的部分。注意橙色包含在绿色高度里（同一批请求），不是额外的请求——弹窗底部有这句话，避免误读。
- **异常提示说人话**：Case 卡片徽标、规则行「近 24h」胶囊和工作台顶栏都会显示「N 次命中 · N 次没命中 · 其中 N 次被故障注入」；最近一次命中若被故障拦截，侧栏会写明「请求确实命中了规则，但调用方没拿到正常响应」并给「查看故障日志」入口。
- **下钻到日志**：弹窗底部三个按钮——「看全部调用日志」「只看没命中的」「只看故障注入」——跳到调用日志页并自动带上筛选（规则 ID / 路径 / matched / fault，全在地址栏里，可分享可回退）。
- **概览页同一口径**：项目/环境概览的「调用趋势」图与「近 1 小时命中率」卡也直接读本端点（24 小时档按小时、7 天档按 UTC 自然日、命中率卡按分钟），图例、tooltip 与命中率数字都是服务端聚合结果；不再依赖「抓取最近若干条日志后浏览器分桶」，流量大时不会少柱、不会算错命中率。
- 接口：`GET /api/projects/{projectId}/http-rules/hit-trend?environment=xxx&granularity=hour|minute|day&hours=1..720&ruleIds=1,2&paths=/a,/b`（`granularity=day` 时柱数 = `ceil(hours/24)`、`bucketMinutes=1440`；`ruleIds`/`paths` 最多各 500 个；`hit-stats` 同步返回 `faults` 与最近命中的原始摘要）。

---

### 5.9 规则影响范围：停用 / 修改 / 删除前先看谁在依赖

打开方式：按接口工作台的 Case 行「影响范围」（或 Case 侧栏「影响范围」）、按规则列表行菜单「影响范围」、编辑器「更多」→「影响范围」。

弹窗只读汇总三类依赖，不写日志、不改规则：

- **风险等级**：规则未生效（停用/过期）为「无流量影响」；生效且近期有命中或被当前生效场景引用为「影响较高」；生效但只有其他场景引用或同接口存在竞争规则为「有一定影响」；其余为「影响较低」。
- **场景引用**：同环境哪些场景把这条规则列为成员，并标出是否当前生效；停用后当前生效场景的对应接口会回落到兜底 Case。
- **同接口其他规则**：同环境同 `method + path + targetHost` 的规则按平台真实匹配次序（优先级高先匹配，同优先级 ID 小先匹配）列出，注明「先于它匹配 / 停用后接管 / 排在后面 / 已停用 / 已过期」；没有后续生效规则时明确说明未命中会回落真实服务（`/mock` 入口返回 404）。
- **近期流量**：近 1 小时 / 近 24 小时 / 近 7 天窗口内命中次数、故障注入次数、最近命中时间与最近 3 条 trace 证据；窗口可切换。

```bash
curl -sS "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/${RULE_ID}/impact?hours=24"
```

`hours` 取值 1–168，越界返回 400；规则不存在或不属于该项目返回 404。统计口径为已落库 HTTP 调用日志命中（`matched=true`），关闭日志记录时只能看到场景与竞争规则依赖。

### 5.10 规则责任人 + 到期提醒

给规则填一个责任人，到期前就能找到人；过期后也不会悄悄消失。

- **填责任人**：规则编辑器基础信息区的「责任人（可选）」输入框（工号 / 姓名 / 邮箱，最长 64 字符）保存后生效；规则列表会显示「责 xxx」。留空即清除显式责任人。改责任人不进规则版本历史，只在活动日志留痕；普通保存规则不会覆盖责任人，复制规则会沿用来源责任人。
- **到期提醒**：规则页「规则分析」→「到期提醒」。弹窗按窗口（1 天 / 7 天 / 30 天，默认 7 天）列出当前环境「窗口内已过期」和「启用中且即将到期」的规则，按到期时间升序，显示状态徽标、剩余或已过期时长、到期时间、责任人（含来源），点「打开规则」直接进编辑器处理。停用中的规则和永久规则不提醒。
- **责任人怎么来**：规则责任人（自己填的）→ 环境责任人（环境创建人）→ 项目负责人；都没填时显示「未指定责任人」，汇总里单独计数。所以即使没给每条规则填人，过期提醒也能找到环境 / 项目的负责人。

```bash
# 设置 / 清除责任人（owner 传空串或 null 即清除）
curl -sS -X PUT "http://localhost:8081/api/http-rules/${RULE_ID}/owner" \
  -H 'Content-Type: application/json' -d '{"owner":"alice"}'

# 过期提醒（days 默认 7，范围 1–90）
curl -sS "http://localhost:8081/api/projects/${PROJECT_ID}/http-rules/expiry-reminders?environment=dev&days=7"
```

- 提醒本身只读：不改规则、不写调用日志；口径与自动停用调度器无关，已过期的规则即使已被自动停用也仍会在窗口内出现，方便续期或清理。
- 责任人只对 HTTP 规则生效；项目导出导入、回收站恢复不会带责任人。

### 5.11 mock.config.json 校验与导入向导

手里已经有一份 `mock.config.json`（同事给的、从旧项目拷的、手工改过的）时，先别急着放进前端项目：在「前端接入」页的「mock.config.json 校验与导入向导」卡片里粘进去或选文件，点「校验并对齐」，一次看清这份配置能不能用、和平台当前下发对得上吗。

- **校验**：和 SDK 用同一套规则，但 SDK 只抛第一个错误，这里一次全部列出，每条带中文说明和错误码。分为三级：**错误**必须改（启用时缺项目 / 环境编码、根级通配 `/**`、Case 名含中文、`enabled` 写成字符串 `"false"`——SDK 会把它当成开启）；**提醒**建议改（未知字段拼错、配置里带 `configToken` 小心别提交、关了开发守卫、`readyTimeoutMs` 超 10000 会被截断、关了刷新等）；**说明**只是告诉你 SDK 会怎么规范化（补前导斜杠、重复路径去重、首尾空格裁掉）。
- **对齐平台**：用本页当前项目 / 环境去比平台当前下发的路径。作用域写错会提示「项目 / 环境不一致」；平台未开启（生产环境或该环境关闭）会说明原因；平台生效规则里有路径没被配置的 `paths` 覆盖时，开了刷新只提醒，没开刷新直接标为阻塞（这些接口永远不会被 mock 拦截）；配置里多出的路径会说明会被拦截但可能回退真实后端。切换顶部项目 / 环境后对齐结论自动重算。
- **帮你起稿**：「填入本页生成的配置」把页面按当前环境生成的配置填进文本框，先看一份合格配置长什么样再改；「选择文件」直接读本地 `mock.config.json`；校验通过后下方给出「规范化后的配置」（SDK 实际读取的值），可一键复制。
- 整个校验只在浏览器里完成，不上传、不改平台数据。

### 5.12 重复规则检测

规则多了以后，「同接口配了两条一模一样条件的规则」「兜底规则优先级太高把带条件的规则遮住了」「复制规则改了条件忘改响应」在列表里看不出来，只表现为「明明配了却不命中」。规则页「规则分析」→「重复规则检测」会一次列出来。

- **完全重复**：两条启用规则的方法、路径、目标主机和全部匹配条件完全一样（请求头名大小写、JSON 字段顺序不影响判断）。按优先级和创建顺序排在后面的那条永远不会被选中，建议停用或删掉，或给它加上不同的条件。
- **被遮蔽**：前一条规则没有任何请求头 / 查询 / 请求体 / 来源 IP 条件且优先级更高，后一条的条件更严格——满足后者的请求一定先被前者接走。建议提高后一条的优先级，或给前一条补上区分条件。
- **响应相同**：两条规则条件不同，但状态码、响应体、响应头、延迟、故障和响应序列全部一样，标为「可优化」，确认是不是漏改了其中一条的响应。
- 每条问题都列出「先命中 / 更宽」与「被遮蔽 / 副本」两张卡片（规则名、优先级、条件摘要、响应摘要）、原因与建议，点「打开规则」直接进编辑器处理。只检查当前环境「已启用且未过期」的规则，停用 / 过期规则不参与；检测只读，不改规则、不写日志。

### 5.13 示例项目：一键看全平台能力

不知道从哪开始？在「项目与成员」页点「创建示例项目」，平台会生成一个「示例项目：电商下单链路」并自动进入它的默认环境，里面有 9 条规则和 1 个场景，全部可以直接发请求体验。

- **9 条规则覆盖的玩法**：登录（动态模板 `{{random.uuid}}` / `{{now}}`）、商品列表、创建订单（递增序号 `ORD-{{seq}}`）、查询订单（路径变量 `{orderId}`）、支付三个分支（带 `X-Mock-Case: success` 返回成功、带 `declined` 返回银行卡余额不足、什么头都不带走默认兜底 PENDING）、推荐位通配路径 `/api/recommend/**`、优惠券延迟 300ms。
- **1 个场景**：「下单支付成功」，默认未启用；到「场景切换」页启用后，请求 `/api/pay` 不带 Case 头也会返回成功。
- **马上试一下**（请求必须带 `X-Mock-Env: default`）：

```bash
curl -sS -X POST "http://localhost:8081/mock/sample-shop/api/auth/login" \
  -H 'Content-Type: application/json' -H 'X-Mock-Env: default' -d '{}'
# 同一个接口看三种支付结果
curl -sS -X POST "http://localhost:8081/mock/sample-shop/api/pay" \
  -H 'Content-Type: application/json' -H 'X-Mock-Env: default' -H 'X-Mock-Case: success' -d '{}'
curl -sS -X POST "http://localhost:8081/mock/sample-shop/api/pay" \
  -H 'Content-Type: application/json' -H 'X-Mock-Env: default' -H 'X-Mock-Case: declined' -d '{}'
curl -sS -X POST "http://localhost:8081/mock/sample-shop/api/pay" \
  -H 'Content-Type: application/json' -H 'X-Mock-Env: default' -d '{}'
```

- 再点一次「创建示例项目」会生成 `sample-shop-2` 这样的新项目，不会改动已有的示例项目；示例项目就是普通项目，可以随意修改、导出或删除。到「规则分析」→「重复规则检测」看它，会显示「未发现重复或遮蔽」。

### 5.14 契约漂移检查

契约同步只在上传那一刻发现问题；之后有人手改了规则、删了规则、文档换了版本，没人再上传就发现不了。规则页「规则分析」→「契约漂移检查」随时把最近一次同步保存的契约快照和当前规则比一遍。

- **三类问题**：契约里有、当前环境却没有规则能覆盖（缺失）；规则在，但响应内容和契约示例不一样（不一致）；契约里没有、却在启用状态的规则（文档外）。
- 每条不一致和文档外的规则都能「打开规则」直接去改；全部一致时显示「契约一致」。
- 没做过契约同步的环境会提示先去同步一次；重新同步会覆盖快照（只保留最近一份）。检查是只读的，不会改任何规则。

### 5.15 响应占位符一键插入

规则响应体里可以用动态占位符：`{{random.uuid}}`（每次请求都不同的 UUID）、`{{random.int:1:100}}`（区间随机数）、`{{now}}`（当前时间）、`{{seq}}`（递增序号），以及 `{{request.method}}` / `{{request.path}}` / `{{request.header.名称}}` / `{{request.body}}` 这类引用真实请求的值。创建 / 编辑规则的第 2 步（配返回）里，占位符速查下方有一排可点击的「点击插入」按钮，点一下就插到响应体光标位置，不用手敲。未知或拼错的占位符会原样返回，不会悄悄变成空串。

### 5.16 录制转方法规则

「流量录制」页选中一条录制后，右侧详情多了一个「转方法规则」按钮：把这条录制的响应体直接变成一条 JVM 方法级规则草稿（探针拦截目标 Java 方法并返回录制响应，不再等真实出站调用）。填写类名与方法名（平台无法从 HTTP 录制推断调用点，需要你来指定），可选参数匹配与参数类型；预检确认后生成 `source=RECORDING` 的停用规则，并自动跳到方法规则页逐条检查。录制没有响应体、响应体不是 JSON、或当前是生产环境时按钮不可用；同一提交可带幂等键，重试不会重复生成规则。

### 5.17 GraphQL mock

GraphQL 接口直接按普通 HTTP 规则配：路径填 `/graphql`，条件来源选「GraphQL 操作」，比较值填操作名（如 `CreateOrder`）。平台会从请求里解析操作名——POST 请求体里 `operationName` 字段优先，其次解析 `query` 文本；GET 请求用 `operationName` / `query` 参数。匿名操作（不写名字的 `query { ... }`）算「空名」，`equals` 留空可命中；非 GraphQL 请求只有选「不存在」算子时命中。解析不出操作名的请求会进 404 诊断，并告诉你实际解析到的操作名。

### 5.18 SSE 流式 mock

把规则的 Content-Type 配成 `text/event-stream`，响应体里用空行分隔多个事件块，平台就会按 SSE 流式逐帧推给调用方：每帧独立渲染（`{{seq}}` / `{{now}}` 每帧新值），默认按体里的块数决定事件数、每 200ms 一帧。想自己控制，就在规则的自定义响应头里加 `X-Mock-Sse-Count`（总事件数，帧模板循环复用）和 `X-Mock-Sse-Interval`（间隔毫秒，上限 5000），这两个头会作为生效值回显。裸文本块会自动包成 `data:` 帧；已经写了 `event:` / `id:` / `data:` 的块原样保留。

### 5.19 WebSocket mock

WebSocket 接口用 `/mock-ws/{项目编码}/{环境}?path=/房间/1` 连接，路径放在 `path` 参数里。规则照常建：方法选 `ANY` 或 `GET`，路径填 WS 路径（支持通配，如 `/room/**`），响应体就是发给客户端的那条消息——里面可以用 `{{request.body}}`（收到的消息）、`{{request.path}}`、`{{request.method}}`。没命中任何规则时原样把消息回显（echo）。单条消息超过 64KB 会被断开；生产环境的连接直接拒绝；未知项目、未知环境也会被关闭并给出原因码。

### 5.20 gRPC mock

gRPC mock 默认关闭，启动时加 `--mock.grpc.enabled=true`（端口默认 9091，可用 `--mock.grpc.port=9091` 改）。开启后，HTTP 规则页里路径写成 `/包名.服务名/方法名`（如 `/demo.Greeter/SayHello`）、方法选 `POST` 或 `ANY` 的规则就是该 gRPC 方法的 mock，不用写 proto。调用方在 gRPC 元数据里带 `x-mock-project`（项目编码）和 `x-mock-env`（环境编码，缺省 `default`）。

规则响应体直接作为返回消息：普通文本按 UTF-8 发回；要返回二进制（比如 protobuf 字节）就在响应体里写 `base64:` 加 base64 串。要模拟 gRPC 报错，在规则响应头里加 `grpc-status`（数字状态码，如 5）和可选的 `grpc-message`。没有命中规则的调用返回 UNIMPLEMENTED，并带上 `MOCK_GRPC_NO_RULE`。



录制用于把业务应用真实发出的出站 HTTP 调用抓下来，再一键生成一条停用的 HTTP Mock 草稿规则。

### 6.1 开启录制的“两把钥匙”

录制必须同时满足两个开关，缺一不可：

1. **探针本地 opt-in**：启动业务应用时设置 `recordEnabled=true`（配置文件、启动参数或 `MOCK_AGENT_RECORD_ENABLED=true` 环境变量），重启业务 JVM 生效。默认 `false`，关闭时零抓取、零上传。
2. **平台环境开关**：在管理台「流量录制」页面右上角打开录制开关，或调接口：

   ```bash
   curl -sS -X PUT "http://localhost:8081/api/projects/${PROJECT_ID}/recording-settings?environment=dev" \
     -H 'Content-Type: application/json' \
     -d '{"enabled":true}'
   ```

开启后，探针会在下一次心跳（默认约 10 秒）收到配置并开始上传录制。平台只能暂停/恢复已经 opt-in 的探针，**无法远程开启 `recordEnabled=false` 的探针**；生产环境不允许开启录制。

查看当前录制设置与录制列表：

```bash
curl -sS "http://localhost:8081/api/projects/${PROJECT_ID}/recording-settings?environment=dev"
curl -sS "http://localhost:8081/api/projects/${PROJECT_ID}/recordings?environment=dev"
```

### 6.2 能录到什么

- 开启后，探针通过支持的 HTTP 客户端发出的**成功真实出站调用**会被采集；已被 Mock 命中改写的调用不会覆盖录制列表。
- 记录内容包括方法、路径、query、目标主机、请求/响应头、请求/响应体（受大小上限与脱敏限制）、状态码、耗时。
- 支持的客户端与 3.3 第 3 点一致；JDK 自带 `java.net.http.HttpClient` 不支持，也不会被录制。

### 6.3 脱敏范围与限制

探针侧和平台侧都会做脱敏（掩码为 `***`）：

- **敏感请求/响应头**：`authorization`、`proxy-authorization`、`cookie`、`set-cookie`、`x-api-key`、`apikey`、`x-auth-token`、`x-access-token`、`x-csrf-token`、`x-xsrf-token`、`x-amz-security-token`，以及名称中包含 `token` 或 `apikey` 的任意 Header。
- **JSON / 表单 / Query 中的敏感字段**：`password`、`passwd`、`pwd`、`secret`、`clientSecret`、`token`、`access_token`、`refresh_token`、`id_token`、`auth_token`、`security_token`、`authorization`、`cookie`、`set_cookie`、`apikey`、`x-api-key`、`credential` / `credentials`、`private_key`，以及名称以 `password` / `secret` / `token` / `apikey` 结尾的字段。
- **纯文本 body 不做字段脱敏**；二进制或已知二进制类型（图片、音视频、文件流、multipart 等）会标记跳过；超过大小上限的 body 会截断并标记。
- 平台保存前会再次脱敏，并移除响应头中的 `content-length`、`transfer-encoding`、`connection`、`keep-alive`、`content-encoding`、`set-cookie`。

上限默认值：

| 项 | 默认 | 可调范围 / 配置 |
| --- | --- | --- |
| 探针单请求/响应体上限 | 256KB | 1KB–1MB，`recordMaxBodyBytes` / `MOCK_AGENT_RECORD_MAX_BODY_BYTES` |
| 探针本地队列条数 | 200 | 1–5000，`recordMaxEntries` / `MOCK_AGENT_RECORD_MAX_ENTRIES`；超限丢最旧 |
| 平台单请求/响应体上限 | 262144 字节 | 1024–1048576，`MOCK_RECORDING_MAX_BODY_BYTES` |
| 平台每环境保留条数 | 200 | 1–5000，`MOCK_RECORDING_MAX_ENTRIES`；超限裁剪最旧 |
| 平台保留时间 | 3600 秒 | 最小 60 秒，`MOCK_RECORDING_RETENTION_SECONDS`；后台每 5 分钟清理一次 |
| 路径 / Query 长度 | — | 路径最多 1024 字符，Query 最多 2048 字符 |

探针采纳心跳返回的平台上限时会取较小值，平台上限只能收紧不能放大探针配置；探针每批最多上传 20 条，上传失败会重新排队；正常退出时最多再 flush 3 批。

### 6.4 生成草稿规则与清理

- 在「流量录制」列表选择一条录制，点击“生成规则”：

  ```bash
  curl -sS -X POST "http://localhost:8081/api/recordings/${RECORDING_ID}/generate-rule"
  ```

- 生成的规则名称为 `录制 {METHOD} {path}`，默认 **停用**（草稿）；会拷贝录制的响应状态码、Content-Type、响应体、响应头和 `targetHost`，并归属当前环境。
- **不会拷贝录制请求的匹配条件**，生成后请到「HTTP Mock」检查规则、补上需要的 Query/Header/Body 条件，再手动启用。
- 若同环境已存在相同 method + path + targetHost 的规则，接口返回重复提示；页面确认“仍然生成草稿”后调用 `?allowDuplicate=true` 强制生成。
- 删除单条：`DELETE /api/recordings/{recordingId}`；清空某环境全部录制：`DELETE /api/projects/{projectId}/recordings?environment=dev`。

### 6.5 录制批量转规则（批量向导）

一条一条点“生成规则”太慢时，用「流量录制」页右上角的**批量转规则**：进入批量模式后勾选录制（一次最多 200 条，可「全选当前列表」），或点「按条件批量选…」用路径包含 / 方法 / 时间窗 / 条数直接圈选最新流量，然后走三步向导：

1. **选择范围与策略**：确认来源，并选冲突策略——已有同 method + path + 目标服务的规则时，默认 `跳过已有规则`（重跑不产生任何改动）；`覆盖响应（合并）` 只替换已有规则的状态码/Content-Type/响应体/响应头，名称、匹配条件、启用状态保持不变（带响应序列或故障注入的复杂规则会被拒绝覆盖并在预检标出）；`仍然新建副本` 在已有规则旁再生成一条停用草稿供合并。
2. **预检（不落库）**：展示将扫描/新建/覆盖/跳过的数量与每条的原因，以及**脱敏汇总**（手机号×n、邮箱×n……）。转换会按值自动脱敏：手机号、身份证号、银行卡号（Luhn 校验通过才脱敏）、邮箱、JWT、Bearer/Basic 凭证替换为 `<REDACTED:类型>` 占位符；路径里的敏感段泛化为 `*` 通配段（如 `/users/13800138000/orders` → `/users/*/orders`）；含敏感值的响应头直接丢弃。预览与提示中不会出现任何原始敏感明文，二进制响应、超大被跳过的录制会被逐条说明并跳过。
3. **确认生成**：一次性写入（失败整体回滚），新规则一律**默认停用**，去「HTTP Mock」逐条检查补条件后再启用；结果页可直接跳转规则页。每次预检会生成一个**幂等键**随提交带上：网络抖动后重试同一次提交会回放上次结果（结果页提示「幂等命中」）而不会重复生成，`仍然新建副本` 策略重跑也安全；重新预检会换新键，视为一次新提交。

命令行等价接口（`recordingIds` 与 `selector` 二选一）：

```bash
# 预检：保证零写入
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/recordings/to-rules/preview" \
  -H 'Content-Type: application/json' \
  -d '{"environmentId":2,"recordingIds":[11,12,13],"conflictStrategy":"skip"}'
# 确认生成
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/recordings/to-rules" \
  -H 'Content-Type: application/json' \
  -d '{"environmentId":2,"selector":{"path":"/orders","method":"POST","limit":50}}'
```

生产环境不允许批量转规则（预检也会被拒绝）；录制转规则只读取录制，不会删除录制。

### 6.6 导入 HAR 流量文件生成规则

已经有抓包或浏览器导出的 HAR 文件时，不必先开录制：在「流量录制」页点右上角**导入 HAR**，走三步向导：

1. **选择 HAR 与策略**：选择 `.har` 文件（Chrome DevTools → Network → 右键「Save all as HAR with content」）或直接粘贴 HAR JSON；弹窗会即时提示 JSON 是否合法与识别到的条目数（一次最多 200 条）。冲突策略与批量转规则相同（跳过已有规则 / 覆盖响应（合并）/ 仍然新建副本）。
2. **预检（不落库）**：只接受 http/https 请求；没有响应、缺少响应体、base64/二进制响应、超过 2MB、站点根路径的条目会被逐条跳过并给出中文原因；HAR 内同一接口重复时保留最后一条（最新一次）。脱敏口径与录制转规则一致：手机号/身份证号/卡号/邮箱等敏感值替换为 `<REDACTED:类型>` 占位符、路径里的敏感段泛化为 `*`、敏感响应头直接丢弃。预检页列出将新建/覆盖的规则、已有规则名与脱敏明细，不会出现任何原始敏感明文。
3. **确认写入**：新规则一律**默认停用**，去「HTTP Mock」检查后再启用；结果页可直接跳到规则页。已有同名规则时按所选策略处理：默认跳过不改动它；覆盖响应只替换状态码/Content-Type/响应体/响应头（带响应序列或故障注入的复杂规则会被拒绝覆盖并在预检标出）。

命令行等价接口：

```bash
# 预检：保证零写入
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/recordings/har/preview" \
  -H 'Content-Type: application/json' \
  -d "$(jq -nc --argjson env 2 --argjson har "$(cat flow.har)" '{environmentId:$env,har:$har,conflictStrategy:"skip"}')"
# 确认写入
curl -sS -X POST "http://localhost:8081/api/projects/${PROJECT_ID}/recordings/har/import" \
  -H 'Content-Type: application/json' \
  -d "$(jq -nc --argjson env 2 --argjson har "$(cat flow.har)" '{environmentId:$env,har:$har,conflictStrategy:"skip"}')"
```

生产环境不允许导入 HAR：按钮禁用，接口预检与提交也都会被拒绝且不写入任何规则。

---

### 6.7 未命中候选提示与追踪解释

请求没有命中任何规则时，平台不会只丢回一个 404：

- **未命中响应自带线索**：`/mock/**` 未命中的响应体会带上 `hint`（一句话说明未命中并点名最接近的规则）、`candidates`（最接近的 3 条规则及各自差几个条件）、`fallbackToReal: true`；响应头带 `X-Mock-Miss-Reason`（未命中原因码）、`X-Mock-Candidate-Count`（候选数）与 `X-Mock-Trace-Id`（追踪号）。探针拦截的业务出站请求未命中时仍会回退真实服务，`/mock` 入口不会透传。
- **调试台**：未命中卡片列出最接近的候选规则、差几个条件与具体失败原因，点「追踪解释」即可看完整解释；命中时工具条也有「追踪解释」入口。
- **请求级追踪解释**：用追踪号（响应头 `X-Mock-Trace-Id`，或调用方自己带的 `X-Trace-Id`）还原一次请求的全部结论——命中了哪条规则（含责任人）或为什么没命中（原因码 + 中文解释）、最接近的候选、全量候选与每条失败的条件（期望值 vs 实际值）、生效场景。入口有两个：调试台/未命中卡片的「追踪解释」按钮，或「调用日志」页顶部的「追踪解释」按钮（会带入当前追踪号筛选）。查询是只读的，不会重放请求或产生新日志。

```bash
# 命令行等价：按追踪号查看解释
curl -sS "http://localhost:8081/api/projects/${PROJECT_ID}/trace/${TRACE_ID}"
```

## 7. 常见问题与限制

**生产环境为什么什么都做不了？**
生产环境（显式标记，或编码为 `prod` / `production`）禁止一切 Mock：平台写入接口拒绝，`/mock/**` 返回 403，探针拉不到方法/出站规则且停止拦截，录制永远关闭且无法开启。需要联调请切到 `dev` / `test` 等非生产环境。

**`/mock` 未命中会转发真实后端吗？**
不会。`/mock/**` 是独立的 Mock 入口，未命中直接返回 404 JSON；停用或过期规则同样是 404。只有探针拦截业务出站请求时，平台未命中/超时/错误才会让业务调用回退到真实目标。

**探针没启动会影响 HTTP Mock 吗？**
不会。HTTP Mock、调用日志、调试台都不依赖探针；探针只负责方法 Mock、出站 HTTP 拦截、心跳/在线状态和流量录制。探针离线期间方法 Mock 不会生效，业务走真实方法。

**探针支持哪些客户端？**
Spring RestTemplate、Spring 6.1+ RestClient（由 `resttemplate` 开关控制）、OkHttp、Apache HttpClient 4、Apache HttpClient 5、Feign、Spring WebClient。**不支持 JDK `java.net.http.HttpClient`**。探针通过反射织入，无需业务编译依赖。

**JSONPath 支持到什么程度？**
`matchConditions` 的 BODY 来源只支持 `$`、点号字段、`[0]` 下标、引号字段（`$['a.b']`）；不支持 `..`、`[*]`、通配符。非法正则/路径在保存或导入时校验并返回可读错误。更复杂的旧式 JSON 字段条件可用 `matchBody`（支持 `equals` / `notEquals` / `gt` / `gte` / `lt` / `lte` / `regex` / `exists`）。

**请求体匹配有大小限制吗？**
有。HTTP body 匹配最多读取 1MiB；超过后 body 条件不命中并记录 `BODY_TOO_LARGE`，不带 body 条件的规则仍可命中。请求体日志和 `{{request.body}}` 只保留脱敏后约 4KB 预览。HTTP 规则响应体上限 10MB。

**响应序列为什么重启后从第一步开始？**
序列计数保存在后端内存中，按“环境 + 规则”保存，默认空闲 24 小时回收，最多 10000 个计数器；后端重启或多实例部署时不会共享，重启后会从第一步重新开始（加权随机模式没有“第几步”，重启后只是调用次数清零，权重配置仍保存在规则里）。可用 `POST /api/http-rules/{ruleId}/sequence/reset` 手动重置。`{{seq}}` 同样是进程级计数，后端重启归零。

**配了「超时 / 断连」的调用为什么拿不到响应体？会不会误伤别的服务？**
这正是预设要做的事：故障注入发生在规则命中之后、响应返回之前，平台先把状态行和证据头（`X-Mock-Fault`、`X-Mock-Result: HIT` 等）发出去，再关闭连接，因此调用方看到的是「连接被断开 / 响应不完整」而不是一个错误码，控制台日志记为 `000 mock 故障注入「…」`。只有命中该规则的请求会中招，未命中、其他路径以及预设「正常」的规则行为完全不变。注意三点：超时挂起（1000–60000ms，默认 15000）会占住一个请求线程，别在长期开启的高流量规则上用；故障按规则粒度配置，不能只让响应序列的某一步断开（整条规则要么正常要么打断）；探针/进程内调用没有真实 Socket，会退化成「空响应体 + `X-Mock-Fault`」而不是挂住线程。

**方法 Mock 改了规则多久生效？为什么新增类不生效？**
探针默认每 3 秒刷新规则，保存后稍等几秒即可；验证失败原因会在刷新后回填。探针只能织入启动时规则涉及的类，新增要拦截的类需要重启业务 JVM；`@Mock` 注解也只在业务启动时扫描一次。返回 JSON 转成真实返回类型失败时会回退调用真实方法。

**默认有效期到底是多久？**
管理台页面新建 HTTP 规则和方法规则默认“永久”；直接调用后端 API 新建且不传 `expiresAt` / `permanent` 时默认 24 小时。更新时省略这两个字段会保持原有效期。

**录制为什么开了平台开关还是没数据？**
先确认探针启动时设置了 `recordEnabled=true` 并已重启业务 JVM，且「探针接入」页能看到实例在线；平台开关只在探针心跳（约 10 秒）后生效。再看业务调用是否走了支持的客户端且为成功调用；纯文本 body 不会做字段脱敏，请避免在录制期间发送敏感明文。

**部署与网络注意事项（使用侧可见部分）**
- 默认后端只监听 `127.0.0.1:8081`，管理台开发服务为 `5173`；跨机器访问或多人共用必须先启用认证并配置 `MOCK_CORS_ALLOWED_ORIGINS` 白名单，不能使用 `*`。
- 如果前面加了反向代理/网关，必须原样保留 `X-Mock-Env`；本机免登录模式会拒绝带 `X-Forwarded-For` 的请求，Host 也必须是 loopback。
- `/mock/**` 与 `/api/agent/**` 不校验登录凭证，完全依赖环境隔离、生产门禁和内网边界；不要直接暴露到公网。
- 本机免登录模式下所有项目对所有能访问 8081 的人可见可改，没有跨用户隔离；只适合本机单人使用。

更多限制细节（MQ/缓存单实例、导入导出包格式、审计与回收站等）见 README §11.11。

---

## 8. 一页速查表

| 项 | 值 / 命令 |
| --- | --- |
| 管理台 | `http://localhost:5173` |
| 健康检查 | `curl -sS http://127.0.0.1:8081/api/health` |
| Swagger UI | `http://localhost:8081/swagger-ui.html` |
| Mock 入口 | `http://localhost:8081/mock/{projectCode}{path}` |
| 前端配置下发 | `GET /api/mock-client/config?projectCode=PAY&envCode=dev`（无需登录；生产环境返回 `enabled: false`） |
| 前端接入模块 | `mock-frontend-sdk/`：`mock.config.json` + Vite 插件（`mock-frontend-sdk/vite`）或浏览器 SDK（`installMockClient`） |
| 一键接入脚手架 / SDK 升级检查 | `npx mock-frontend-sdk init --project PAY --env dev --framework vite --route sdk`（Next.js/Webpack 加 `--framework next|webpack`；生成 `mock.config.json` + 框架代理模板，已存在默认跳过、`--force` 覆盖）；`npx mock-frontend-sdk check [--strict]`（校验配置并对比最新版本，过期给升级命令）；未发布 npm 时用 `node mock-frontend-sdk/bin/cli.mjs`。版本声明：`GET /api/mock-client/sdk`（公开，返回 `latestVersion`/`minimumVersion`/升级命令/变更列表） |
| 必填环境头 | `X-Mock-Env: <envCode>`（默认环境也必须带） |
| 演示规则 | `curl -i 'http://localhost:8081/mock/DEMO/api/users/1' -H 'X-Mock-Env: default'` |
| JSON 请求示例 | `curl -i -X POST 'http://localhost:8081/mock/PAY/api/pay/orders' -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' --data-raw '{"order":{"amount":1000}}'` |
| 命中/未命中响应头 | `X-Mock-Result: HIT` / `MISS` |
| 规则定位响应头 | `X-Mock-Rule-Id`、`X-Mock-Delay-Ms`、`X-Mock-Match-Mode`（`exact` / `fallback`）、`X-Mock-Trace-Id` |
| 序列响应头 | `X-Mock-Sequence-Step`、`X-Mock-Sequence-Total`、`X-Mock-Sequence-Calls`、`X-Mock-Sequence-Mode` |
| 探针启动 | `java -javaagent:/path/to/mock-agent.jar=server=http://localhost:8081,projectCode=PAY,environment=dev -jar app.jar` |
| 探针 jar 下载 | `GET /api/projects/{projectId}/agent/download` |
| 序列查看 / 重置 | `GET /api/http-rules/{ruleId}/sequence`、`POST /api/http-rules/{ruleId}/sequence/reset` |
| 导出 OpenAPI / Postman | `GET /api/projects/{projectId}/http-rules/export/openapi?environment=dev`、`GET /api/projects/{projectId}/http-rules/export/postman?environment=dev` |
| 规则体检 | `GET /api/projects/{projectId}/http-rules/diagnostics?environment=dev` |
| 规则影响范围 | `GET /api/projects/{projectId}/http-rules/{ruleId}/impact?hours=24`（`hours` 1–168；返回风险等级、场景引用、同接口接管规则、近期命中与 trace 证据，只读） |
| 规则责任人 | `PUT /api/http-rules/{ruleId}/owner`（body `{"owner":"alice"}`；空串清除，最多 64 字符；不写版本快照） |
| 到期提醒 | `GET /api/projects/{projectId}/http-rules/expiry-reminders?environment=dev&days=7`（`days` 1–90；返回窗口内已过期 + 启用中即将到期的规则，按责任人分组，只读） |
| 配置对齐源 | `GET /api/mock-client/config?projectCode=…&envCode=…`（返回 `enabled`、`paths` 字面量、`patterns` 通配、生产 / 未知目标时 `enabled=false` 与 `message`；「mock.config.json 校验与导入向导」的对齐数据来源，只读） |
| 重复规则检测 | `GET /api/projects/{projectId}/http-rules/duplicates?environment=dev`（返回完全重复、被遮蔽、响应相同三类问题分组与建议，只读） |
| 示例项目 | `POST /api/projects/sample`（一键创建 `sample-shop` 示例项目：9 条规则 + 1 个场景，返回规则清单与上手步骤；重复调用生成 `sample-shop-2`…） |
| 契约漂移检查 | `GET /api/projects/{projectId}/http-rules/contract/status?environment=dev`（用最近一次契约同步的快照对比当前规则：缺失 / 不一致 / 文档外，只读） |
| 自监控 | `GET /api/self-check`（免登录只读：数据库 / 调用日志 / 版本库 / 回收站四项检查，最近 1 小时命中与未命中计数；`DEGRADED` 表示某项检查失败） |
| 备份恢复演练 | `bash scripts/backup-restore-drill.sh`（对运行实例只读：全项目导出存档 + SHA256SUMS，起隔离实例 dry-run + 导入恢复并核对规则数；管理员登录或 `AUTH_DISABLED=1`） |
| 门禁分层 | `bash scripts/verify-layer.sh unit` / `api` / `ui` / `--list`（按层跑门禁：unit 纯前端单测约 20 秒，api 隔离后端门禁，ui CDP 冒烟；完整门禁仍是 `verify-all.sh`） |
| 覆盖率 / 契约校验 | `POST /api/projects/{projectId}/http-rules/coverage/openapi`、`POST /api/projects/{projectId}/http-rules/contract/openapi`（multipart：`file`、`environmentId`） |
| 契约差异一键同步 | `POST /api/projects/{projectId}/http-rules/contract/sync`（multipart：`file`、`environmentId`、`createMissing`/`updateChanged`/`disableExtra`；需 EDIT，生产环境拒绝） |
| 场景 CRUD / 整套切换 / 变量 / 抽取 / 步骤编排 | `GET/POST /api/projects/{projectId}/scenarios?environment=dev`、`PUT/DELETE /api/projects/{projectId}/scenarios/{id}`（body 可带 `variables:{名:字符串值}`；成员可带 `extract:[{var,from}]` 响应字段抽取、`when:{var,op,value?}` 条件；顶层可带 `orchestration:{mode:"ordered",loop}`；非法路径/变量名/算子/超条数/循环组合 400）、`PUT /api/projects/{projectId}/scenarios/active?environment=dev`（body `{"scenarioId":N\|null}`；「当前生效」是环境级，显式 `X-Mock-Case` 头只豁免注入不豁免变量/抽取，生产禁止启用；重新启用即清空抽取状态与步骤游标） |
| 日志查询 / 导出 | `GET /api/projects/{projectId}/logs?type=HTTP&environment=dev&page=0&size=20`、`GET /api/projects/{projectId}/logs/export?...` |
| 近 24h 命中聚合 | `GET /api/projects/{projectId}/http-rules/hit-stats?environment=dev&hours=24`（`hours` 1–720；返回 `totals` + 按规则的 `rules[]`、按接口的 `endpoints[]`、按具体 URL 的 `paths[]`，只算 `type=HTTP` 的调用日志；`totals` 仅计现存规则，已删除规则的命中在 `orphanRules`/`orphanHits` 单列；命中快照带 `lastCaseHeader` / `lastCaseName` / `lastCaseClaimed` 说明请求要的 Case 到底有没有被认领） |
| 录制设置 / 列表 | `GET/PUT /api/projects/{projectId}/recording-settings?environment=dev`、`GET /api/projects/{projectId}/recordings?environment=dev` |
| 生成录制规则 | `POST /api/recordings/{recordingId}/generate-rule`（重复时加 `?allowDuplicate=true`） |
| 录制批量转规则 | `POST /api/projects/{projectId}/recordings/to-rules/preview`（预检零写入）/ `POST /api/projects/{projectId}/recordings/to-rules`（提交），body 含 `environmentId` + `recordingIds` 或 `selector` + `conflictStrategy`（skip/overwrite/duplicate）+ 可选 `idempotencyKey`（同键同请求回放、不同请求 409） |
| HAR 流量文件导入 | `POST /api/projects/{projectId}/recordings/har/preview`（预检零写入）/ `POST /api/projects/{projectId}/recordings/har/import`（提交），body `{environmentId, har, conflictStrategy?}`（完整 HAR JSON，最多 200 条；脏条目逐条跳过并给原因码；生产环境拒绝） |
| 请求追踪解释 | `GET /api/projects/{projectId}/trace/{traceId}`（traceId 可为 `X-Mock-Trace-Id` 或调用方 `X-Trace-Id`；只读，返回命中规则或未命中原委、最接近候选与逐条失败条件；查无记录 404） |
| 批量 Mock | `POST /api/projects/{projectId}/http-rules/batch/preview`、`POST .../batch`（原子创建）、`POST .../batch/conditions`、`POST .../batch/response`；根级 `/**` 与生产环境都会被拒绝 |
| 生产环境 | 禁止 Mock：`/mock` 返回 403 `PRODUCTION_ENVIRONMENT`，探针不下发规则，录制不可开启 |
