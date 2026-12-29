# 前端 SDK 遗留清单（已知但本轮不做）

本轮只做「生产防线复验 + 运行期环境守卫」：文档从零接入、dev 命中、`vite build` 生产抓包、显式 `enabled` / 非 mock 域放行、门禁接入 `scripts/verify-all.sh`。
下面这些是已知缺口，记录在这里，不在本轮顺手改。

## 傻瓜式接入

- **未发布 npm**：仍未发布到公共 npm。分发与升级的操作路径（目录直挂=符号链接、`npm pack` tarball、内部私服 publish、发版检查单）见 `docs/USER_GUIDE.md` 3.2 第 7 节；但公共 registry、tag、CHANGELOG、自动升级仍然没有，SDK 目录更新后业务项目要重装（或私服发新版）才会更新。
- **没有独立脚手架 / npx 命令**：`mockctl frontend init` 能生成配置，但依赖本仓库的 Python CLI、且平台要可达；没有面向业务项目的 `npm create` / `npx` 一键接入。
- **插件选项与 SDK 配置仍是两处**：`mock.config.json` 走虚拟模块后只有一份，但 `vite.config.js` 里仍有 `proxyRulePaths` / `target` / `productionStrategy` 等选项；若业务改成内联 `installMockClient({...})`，容易与文件漂移，目前没有一致性校验。
- **框架适配面窄**：只提供 Vite 插件；Next.js / Webpack / Rspack / 非 Vite 工程需手工配 `/mock` 与 `/api/mock-client/config` 代理。没有 React/Vue 专用入口。
- **TS 虚拟模块声明要手加**：`virtual:mock-platform/config` 的类型需要手工把 `node_modules/mock-frontend-sdk/types/virtual-config.d.ts` 加进 `tsconfig.json` 的 `include`。
- **仅 ESM / Node ≥ 18**：CJS 工程或旧 Node 需要额外改构建配置；`package.json` 没有 `"type": "module"` 时只能改 `vite.config.mjs`。

## 覆盖范围与体验

- **SDK 只拦 fetch / XHR**：`sendBeacon`、`EventSource`/SSE、`WebSocket`、Web Worker / Service Worker 不在 SDK 内，需要靠插件路线的同源代理（且 WS 要额外 `ws: true`）。
- **Case 覆盖只到 `X-Mock-Case` 全局/接口级**：没有按 Query/Body 条件由前端切换的通用 UI；路径参数条件仍是平台/控制台侧缺口，不在 SDK 能力内。按权重概率返回由平台响应序列 `mode=random` 提供（面板会显示「随机 N 步」），SDK 不单独实现随机分发。超时 / 断连同样由平台规则配置，面板只在该 Case 上标「会超时 / 会断连」提醒（`fault` 字段），不在 SDK 侧自行打断请求；浏览器也读不到断开后的证据头，故不进最近命中记录。
- **多标签页/团队共享**：浏览器覆盖只写 `sessionStorage`，新标签页即回落到 `mock.config.json`；没有把个人默认值持久化到平台个人配置的入口。
- **端口/域名切换**：`platformBase: ''` 依赖插件 `target` 或本机 `127.0.0.1:8081` 回退；非本机平台需要手工改 `target` 或 `platformBase`，没有环境变量模板。

## 门禁与兼容性

- **新门禁只在 macOS/Linux + Chrome headless 上验证**：缺少 Chrome 时沿用现有约定打印 SKIP 并返回 0（`verify-all.sh` 会记为通过）；没有 Firefox/Safari 的真实浏览器拦截测试。
- **Windows 未纳入脚本**：`verify-frontend-sdk-prod-guard.sh` 使用 bash 进程管理、`pkill` 与 macOS Chrome 路径发现，Windows 开发者需手工按文档接入。
- **生产产物扫描是标记清单**：`dist` 扫描拦截已知 SDK 标记（`x-mock-env`、`x-mock-case`、`platformdisabled`、项目 code 等），不是完整的 AST/来源映射审计；新增 SDK 标记时要同步更新扫描列表。
- **`productionStrategy: 'allow'` 仍可在 loopback / `allowedHosts` 下生效**：这是显式放弃构建期剔除的选项；若团队要「生产产物绝对不可 mock」，应保持默认 `strip`，不要使用 `allow`。
- **新门禁未覆盖全部控制台/SDK 交互**：例如调试浮窗的实际点击流程由既有单测和 UI smoke 覆盖，本门禁只验证 `window.__mock` 自检入口、网络改写与生产剥离。
