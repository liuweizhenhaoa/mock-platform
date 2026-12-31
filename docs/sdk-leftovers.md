# 前端 SDK 遗留清单（已知但本轮不做）

本轮只做「生产防线复验 + 运行期环境守卫」：文档从零接入、dev 命中、`vite build` 生产抓包、显式 `enabled` / 非 mock 域放行、门禁接入 `scripts/verify-all.sh`。
下面这些是已知缺口，记录在这里，不在本轮顺手改。

## 傻瓜式接入

- **未发布 npm**：仍未发布到公共 npm。分发与升级的操作路径（目录直挂=符号链接、`npm pack` tarball、内部私服 publish、发版检查单）见 `docs/USER_GUIDE.md` 3.2 第 7 节。R29 起 SDK 包内自带 `bin/cli.mjs`（`bin.mock-frontend-sdk`）与 `GET /api/mock-client/sdk` 版本声明，`npx mock-frontend-sdk init/check` 可在包可解析时使用（本地 `file:` 依赖或内部私服）；但公共 registry、tag、CHANGELOG、自动升级仍没有，目录直挂的 `file:` 依赖不会自动同步新版本（重装或私服发新版后才更新），`npx` 也无法从公共 registry 拉取最新包。
- **脚手架只生成模板、不改现有构建配置**：`init` 写出 `mock.config.json` 与框架模板文件，已有且内容不同的文件默认跳过（`--force` 覆盖），不自动把插件/代理合并进 `vite.config.js`、`next.config.mjs`、`webpack.config.js`；`--route plugin` 只对 Vite 生效，Next.js / Webpack 模板是 SDK 路线（只代理 `/mock` 与 `/api/mock-client`，不做业务路径改写），Rspack / 其他构建器仍需手工配代理；现有 `mockctl frontend init` 仍保留，两条入口生成的 `mock.config.json` 字段一致但互不感知对方写过的文件。
- **插件选项与 SDK 配置仍是两处**：`mock.config.json` 走虚拟模块后只有一份，但 `vite.config.js` 里仍有 `proxyRulePaths` / `target` / `productionStrategy` 等选项；若业务改成内联 `installMockClient({...})`，容易与文件漂移，目前没有一致性校验。
- **框架适配面窄**：R29 已提供 Vite / Next.js / Webpack 的代理模板与 `npx` 脚手架，但版本对比只在 `check` 与前端接入页按「手动填写 / 本地 node_modules 版本」进行，Vite 开发期不会主动弹升级提醒；仍无 Rspack 等构建器模板，也没有 React/Vue 专用入口。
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
