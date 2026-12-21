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
