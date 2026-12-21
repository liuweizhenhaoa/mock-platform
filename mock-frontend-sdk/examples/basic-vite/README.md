# basic-vite —— mock-frontend-sdk 最小可跑示例

一个页面演示「业务代码里没有任何 mock 分支」：`fetch('/api/search')` 写死真实路径，是否被 mock 完全由
平台的规则决定。默认对接 **本机 mock 平台的 `DEMO` 项目 / `dev` 环境**（`http://127.0.0.1:8081`）。

## 跑起来（3 条命令）

```bash
cd mock-frontend-sdk/examples/basic-vite
npm install            # 只装 vite；mock-frontend-sdk 走 file:../.. 本地链接
npm run backend        # 终端 A：假“真实后端”，端口 5398
npm run dev            # 终端 B：Vite，端口 5399 → http://127.0.0.1:5399
```

打开页面后应看到：

- `SDK 状态` 里 `enabled=true`、`source=platform`、`paths` 与平台一致；
- 左下按钮返回带 `X-Mock-Result: HIT` 的 mock 响应（Network 里路径是 `/mock/DEMO/...`）；
- 右下按钮返回 `X-Real-Backend: 1`，说明请求原样回到了真实后端。

平台没起也能跑：配置拉取失败时 `lastError` 会写明，并按本地 `paths` 继续；但如果平台先前答过
`enabled:false`，SDK 会保持关闭（`platformDisabled=true`）——这是生产护栏，不是故障。

## 切 Case（同一接口配多个响应）

页面上的「切 Case」按钮演示阶段 1 的能力：业务代码依旧只写 `fetch('/api/users/1')`，
选中 Case 后 SDK 自己带内部标记头，平台用**现有的 header 条件 + priority** 认领——后端零改动。

先给 `DEMO/dev` 加一条 Case 规则（只对带标记的请求生效，别人不带标记就完全不受影响）：

```bash
cat > /tmp/users-declined.json <<'JSON'
{
  "name": "users-case-declined", "path": "/api/users/1", "method": "GET",
  "statusCode": 200, "contentType": "application/json",
  "responseBody": "{\"id\":\"1\",\"name\":\"Declined by Case\",\"case\":\"declined\"}",
  "matchHeaders": {"X-Mock-Case": "declined"},
  "priority": 20, "enabled": true
}
JSON
<repo>/mock-platform/bin/mockctl rule-create DEMO --env dev --file /tmp/users-declined.json
```

> 关键约定：Case 规则用 `matchHeaders` 匹配内部标记头，且 `priority` 要高于默认兜底（DEMO 里
> `/api/users/1` 的兜底是 `priority: 10`，所以示例用 20），否则先命中的仍是兜底。管理台 HTTP Mock
> 页面上它就是「同一张接口卡片下的另一个 Case」。`rule-create` 默认给 24h TTL，演示完自动消失。

然后（下面的结论都是本机 8081 实测）：

- 点 `declined` → 响应变成 `{"case":"declined"}`，`status` 面板里 `caseSelection.source=session`；
- 点 `一个平台没配的 Case` → 平台没有匹配的规则，落回默认兜底 `Mocked Alice`（不是 404，也不会
  因此判定为 MISS：兜底规则仍然是 HIT）；
- 刷新页面 → 选择还在（sessionStorage）；关掉标签页重开 → 回到 `mock.config.json` 的取值；
- 想团队共享 / 固定自己 local 的默认：把 `mock.config.json` 的 `caseName` 改成 `"declined"`，
  或按接口写 `"cases": {"GET /api/users/1": "declined"}`——插件路线改完也不用重启 dev server；
- Case 名只能是 ASCII（`[A-Za-z0-9][A-Za-z0-9._:-]`，≤64）：它要作为 HTTP 头值发送，写中文会在加载配置时
  直接报错，而不是在 `fetch()` 里抛 `Invalid header value`。

## 换成自己的项目

```bash
# 仓库根目录，路径清单直接来自平台真实规则
bin/mockctl frontend init <projectCode> --env <envCode> --out mock-frontend-sdk/examples/basic-vite
```

然后改 `src/main.js` 里的按钮 URL（或直接用你自己的页面替换 `index.html`）。只有三处需要接：

1. `mock.config.json` —— 唯一的配置来源（插件代理与浏览器 SDK 读同一份）；
2. `vite.config.js` —— `mockPlatformPlugin({ proxyRulePaths: false })`；
3. `src/main.js` —— 首个业务请求之前 `installMockClient(mockConfig)`，`mockConfig` 来自
   `virtual:mock-platform/config`。

## 两条路线（选一，别叠）

| 本示例 | `proxyRulePaths: false` = SDK 路线：平台实时下发路径，MISS 自动回退真实后端 |
| --- | --- |
| 插件路线 | 去掉该选项即可：插件按 `mock.config.json` 的 `paths` 代理，业务代码零改动，但新增规则要改文件或等 watch 生效 |

## 生产构建

`vite build` 默认（`productionStrategy: 'strip'`）把 SDK 换成空实现：产物里既没有拦截代码，也没有
项目 code、环境 code 与 mock 路径清单。校验：

```bash
npm run build
grep -RniE "platformDisabled|crossOriginSkipped|MOCKBUILD|/mock/DEMO" dist || echo "clean: 产物无 mock 痕迹"
```

## 排障

- 页面 403：`docs/mock-client-errors.md#c`（本机模式放行任意 loopback 端口，被拒说明页面不是本机地址）。
- 状态全 `false`：看 `blockedReason` / `devReason`，同页 K 条。
- 改了 `mock.config.json` 不生效：插件会 watch 该文件并在终端提示；若 dev server 不是插件启动的那份，重启它。
