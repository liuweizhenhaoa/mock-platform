# Mock Platform

一个可独立运行的前后端 Mock 平台，覆盖 HTTP 接口、Java 方法、消息（MQ）与缓存四类 Mock，并提供 Web 管理台、文档导入导出、日志排障与流量录制。

> **第一次使用：** 先看 [docs/USER_GUIDE.md](docs/USER_GUIDE.md)（5 分钟跑通、三种接入方式、规则能力、导入导出、录制回放、常见问题、一页速查表）。
> **运行参数与验收细节：** 见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

## 1. 项目定位与主要能力

- **HTTP Mock**：统一入口 `/mock/{projectCode}/**`，按路径/方法/Header/Query/Body 条件匹配，支持状态码、响应体、多值响应头、延迟、模板变量、响应序列、慢响应 / 超时 / 断连故障注入与有效期。
- **Java 方法 Mock**：通过 `-javaagent` 探针拦截指定类的静态/实例方法并返回配置 JSON，支持心跳、规则校验与 `@Mock` 注解草稿。
- **消息 Mock**：内置 Topic、消息投递/消费、按环境生效的自动回复规则与消息记录，不依赖 Kafka/RabbitMQ。
- **缓存 Mock**：内置 key/value、TTL、删除与按环境清空，不依赖 Redis。
- **接入与运维**：OpenAPI/Postman 导入导出、覆盖率、规则体检、响应契约校验；探针与外部调用统一支持按 IP / 探针定向、生产环境禁 Mock、流量录制回放与脱敏；默认本机免登录，可显式开启认证与多用户隔离。

## 2. 快速开始

前置：JDK 17+、Maven 3.9；需要前端时安装 Node 20/22 + npm 10。

```bash
cd /path/to/mock-platform

# 最短路径：缺 jar 会自动构建并启动后端(8081) + 前端(5173)，仅监听 127.0.0.1
./start.sh

# 首次需要顺带安装前端依赖时（可替换为你的 npm 镜像）
INSTALL_FRONTEND=1 NPM_REGISTRY=http://npm.internal.example/ ./start.sh
```

启动后：

- 管理台：<http://localhost:5173>（默认本机免登录，固定身份“本机用户 / local”）
- 健康检查：<http://localhost:8081/api/health>（就绪检查 `/api/ready`）
- Swagger UI：<http://localhost:8081/swagger-ui.html>

验证一条自带演示规则（`X-Mock-Env` 必填）：

```bash
curl -i http://localhost:8081/mock/DEMO/api/users/1 -H 'X-Mock-Env: dev'
```

启动方法 Mock 探针（需先构建出 `mock-agent/target/mock-agent.jar`）：

```bash
./scripts/demo-method.sh
# 等价方式
java -javaagent:mock-agent/target/mock-agent.jar=server=http://localhost:8081,projectCode=DEMO,environment=default,refreshSeconds=3 \
  -cp demo-app/target/classes com.example.demo.DemoMain
```

手动启动 / 停止：

```bash
# 后端
mvn -B -DskipTests package
java -jar backend/target/mock-platform-backend.jar

# 前端（另开终端）
cd frontend && npm ci && npm run dev
cd frontend && npm run build          # 生产包输出 frontend/dist

./stop.sh                              # 停止 start.sh 启动的进程
```

开启认证（可选）：

```bash
MOCK_ADMIN_USER=admin MOCK_ADMIN_PASSWORD='change-me' ./start.sh
```

默认只绑 `127.0.0.1`；绑定非 loopback 地址前必须配置账号或 `MOCK_AUTH_ENABLED=true`。临时验收实例可用 `MOCK_SKIP_PASSWORD_CHANGE=true`，不要用于共享实例。更多启动/数据库切换说明见 [docs/DEVELOPMENT.md §1](docs/DEVELOPMENT.md#1-运行与部署)。

### 2.1 业务前端接入（5 步，约 5 分钟）

前端项目只想 mock 少量接口、其余继续打真实后端时，用仓库自带的 `mock-frontend-sdk/`（零依赖，浏览器 SDK + Vite 插件，一份 `mock.config.json` 通吃）：

```bash
# 1) 生成配置（路径清单来自平台真实规则，并打印可复制片段）
<repo>/mock-platform/bin/mockctl frontend init PAY --env dev --out <你的前端项目>

# 2) 安装 SDK（本地包，走 file: 路径）
npm i -D file:<repo>/mock-platform/mock-frontend-sdk

# 3) vite.config.js：加插件（dev 代理 + 生产剔除，替掉手写 server.proxy）
#    import { mockPlatformPlugin } from 'mock-frontend-sdk/vite'
#    export default defineConfig({ plugins: [mockPlatformPlugin()] })

# 4) 入口最早期安装 SDK，早于首个业务请求
#    import { installMockClient } from 'mock-frontend-sdk'
#    import mockConfig from 'virtual:mock-platform/config'
#    const handle = installMockClient(mockConfig); await handle.ready

# 5) 自检
#    handle.getStatus() → enabled=true、source、paths/patterns、lastError、stats
```

安全默认值：`enabled` 默认 `false`、`platformBase` 默认同源、`fallbackOn404` 默认 `true`；SDK 只在开发许可（打包标记 / loopback / `allowedHosts`）下拦截，平台一旦回 `enabled: false` 就锁定关闭且刷新失败不会回退本地白名单；`vite build` 默认把 SDK 整段剔除。字段表、拦截矩阵与排障见 [mock-frontend-sdk/README.md](mock-frontend-sdk/README.md)。

想先看一份跑通的最小工程，再往自己项目里搬：[mock-frontend-sdk/examples/basic-vite](mock-frontend-sdk/examples/basic-vite/README.md)（3 条命令起页面，含「真实后端」对照组与生产构建校验）。接入报错（`CORS_ORIGIN_NOT_ALLOWED`、`MOCK_CLIENT_TOKEN_*`、`enabled:false`、SDK `blockedReason` 等）的现象/原因/处置逐条列在 [docs/mock-client-errors.md](docs/mock-client-errors.md)。

## 3. 架构与目录结构

```text
mock-platform/
├── pom.xml            # Maven 聚合父工程
├── start.sh / stop.sh # 一键启停（默认 8081 / 5173）
├── backend/           # Spring Boot 后端：controller / service / repository / entity / security / config
├── mock-agent/        # -javaagent 探针：拉规则、织入客户端/方法、心跳、录制上报
├── mock-annotations/  # @Mock 注解（业务编译期可选依赖）
├── demo-app/          # 方法 Mock 演示程序
├── frontend/          # Vue 3 + Vite + Element Plus 管理台
├── mock-frontend-sdk/ # 业务前端接入：浏览器 SDK + Vite 插件 + mock.config.json（零依赖）
├── bin/mockctl        # 只读为主的平台 CLI：规则/日志/probe/active + frontend init|check
├── docs/              # 使用指南、开发/运行详解、移植与设计文档
├── scripts/           # 演示与验收脚本
├── data/              # H2 文件库（运行时生成）
└── logs/              # 启停日志与 PID（运行时生成）
```

运行时关系：

- 后端 Spring Boot 监听 `127.0.0.1:8081`；前端开发服务器监听 `127.0.0.1:5173`，把 `/api`、`/mock` 代理到 8081。部署 `frontend/dist` 时，把 `/api` 与 `/mock` 反向代理到同一后端即可。
- `/mock/{projectCode}/**` 是外部 HTTP Mock 入口，按必填请求头 `X-Mock-Env` 选择环境；未命中返回 404，不透传真实接口。
- 业务 JVM 通过 `-javaagent` 访问 `/api/agent/**` 拉取规则、上报心跳/命中/注解/录制；探针也可拦截出站 HTTP（规则需配置 `targetHost`）。
- 业务与接入侧不使用 Token，归属由 `projectCode` + `environment`（探针）或 `X-Mock-Env`（HTTP）声明。
- 业务前端用 `mock-frontend-sdk/` 接入：Vite 插件按 `mock.config.json` 注入同源代理（并代理 `/api/mock-client/config`、`/mock`），浏览器 SDK 运行时改写 `fetch`/`XHR`，只读配置接口 `GET /api/mock-client/config` 汇总该环境已启用规则的路径；认证模式下该接口需只读 token 或真实登录会话。

## 4. 功能索引

| 功能 | 说明 | 文档 |
| --- | --- | --- |
| HTTP Mock | 路径支持精确、`*`、`{var}`、`**`；配置状态码/响应体/响应头/延迟/有效期；自动记录调用日志 | [规则能力 §4.1](docs/USER_GUIDE.md#41-路径方法与条件匹配) |
| 方法 Mock | 探针拦截指定类/方法的静态或实例调用，按参数文本匹配并返回 JSON；支持定向下发 | [探针接入 §3.3](docs/USER_GUIDE.md#33-探针接入业务-java-应用) |
| 条件匹配 | 旧 Header/Query/Body 语义不变；新增 `matchConditions`（Header/Query/Body + equals/notEquals/contains/regex/exists/notExists，AND 组合）与 `matchBody` 字段算子 | [条件匹配 §4.1](docs/USER_GUIDE.md#41-路径方法与条件匹配) |
| 模板变量 | `{{random.uuid}}`、`{{random.int:a:b}}`、`{{now}}`、`{{seq}}`、`{{request.*}}`（含 pathvar/query/header/body）按调用渲染 | [模板变量 §4.2](docs/USER_GUIDE.md#42-响应模板变量) |
| 响应序列 | 同一规则按调用次序返回不同步骤，支持 `last`/`loop`/`random`（每步权重 1–1000 加权随机）、每步延迟、每步单独配故障、计数查询与重置 | [响应序列 §4.3](docs/USER_GUIDE.md#43-有状态响应序列) |
| 故障注入 | 命中后、返回前注入慢响应 / 超时挂起 / 直接断连，四个一键预设默认「正常」，带 `X-Mock-Fault` 证据头与 `000` 日志说明；响应序列步骤可按「跟随 / 正常 / 超时断连」覆盖 | [延迟与故障注入 §4.4](docs/USER_GUIDE.md#44-延迟超时与断连故障注入) |
| OpenAPI 导入/导出 | 支持 OpenAPI 3.x / Swagger 2 / Postman 导入；导出 OpenAPI 3.0.3，兼容信息写入 `x-mock-*` 扩展 | [导入 §5.1](docs/USER_GUIDE.md#51-openapi--postman-导入) · [导出 §5.2](docs/USER_GUIDE.md#52-openapi--postman-导出) |
| Postman | 导入 Collection v2.1 请求与示例；导出 Collection v2.1，自动带 `X-Mock-Env` 与 baseUrl 变量 | [导入 §5.1](docs/USER_GUIDE.md#51-openapi--postman-导入) · [导出 §5.2](docs/USER_GUIDE.md#52-openapi--postman-导出) |
| OpenAPI 覆盖率 | 上传文档对比当前环境规则，逐操作标记 covered/missing/disabled/expired/unsupported 并给出百分比 | [覆盖率 §5.3](docs/USER_GUIDE.md#53-openapi-覆盖率) |
| 规则体检 | 汇总过期、即将到期、停用、重复、从未命中、长期未使用规则，给出问题类型与规则 ID | [规则体检 §5.4](docs/USER_GUIDE.md#54-规则体检) |
| 契约校验 | 按 OpenAPI 响应 schema 校验规则响应体配置（type/required/enum/nullable/items 及常见格式） | [契约校验 §5.5](docs/USER_GUIDE.md#55-响应契约校验) |
| 录制回放 | 探针 `recordEnabled=true` + 平台环境开关两把钥匙开启；脱敏后保存真实出站调用，可一键生成禁用草稿规则 | [录制回放 §6](docs/USER_GUIDE.md#61-开启录制的两把钥匙) |
| 前端配置化接入 | `mock-frontend-sdk/`：一份 `mock.config.json` + Vite 插件（dev 代理/生产剔除）+ 浏览器 SDK（fetch/XHR 改写、平台下发、MISS 回退），默认不拦截；管理台「前端接入」页按项目/环境生成可复制片段 | [SDK README](mock-frontend-sdk/README.md) · [最小示例](mock-frontend-sdk/examples/basic-vite/README.md) · [指南 §3.2](docs/USER_GUIDE.md#32-前端本地按需-mock配置化接入推荐) |
| 按 IP 定向 | HTTP 规则 `sourceIps`、方法规则 `targetIps` 按服务端 TCP 来源匹配；方法规则另支持 `targetAgentIds` 定向 | [按 IP 定向 §4.5](docs/USER_GUIDE.md#45-按-ip-定向) |

## 5. 配置项

### 5.1 后端与前端

| 配置项（application.yml） | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `server.port` | `BACKEND_PORT` | `8081` | 后端端口 |
| `server.address` | `SERVER_ADDRESS` | `127.0.0.1` | 后端监听地址（`start.sh` 固定传 `127.0.0.1`）；非 loopback 需认证配置 |
| （`start.sh` / Vite） | `FRONTEND_PORT` | `5173` | 前端开发服务器端口 |
| `mock.auth.enabled` | `MOCK_AUTH_ENABLED` | 空（自动） | 空=有凭据才认证；`true` 强制认证 |
| （账号初始化） | `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` | `admin` / 空 | 管理员账号；设置密码即启用认证，不强制改密 |
| （第二账号） | `MOCK_USER_USER` / `MOCK_USER_PASSWORD` | 空 | 同时设置才创建 `USER` 角色账号 |
| `mock.skip-password-change` | `MOCK_SKIP_PASSWORD_CHANGE` | `false` | 仅临时验收实例跳过首次改密 |
| `mock.cors.allowed-origins` | `MOCK_CORS_ALLOWED_ORIGINS` | `http://localhost:5173,http://127.0.0.1:5173` | 允许的 CORS 来源，禁止 `*` |
| （日志节点标识） | `MOCK_INSTANCE_ID` | 空（`host:port`） | 调用日志的 `instanceId` |
| `mock.logs.retention-days` | `MOCK_LOG_RETENTION_DAYS` | `90` | 调用日志保留天数 |
| `mock.logs.cleanup.enabled` / `cron` | `MOCK_LOG_CLEANUP_ENABLED` / `MOCK_LOG_CLEANUP_CRON` | `true` / `0 30 3 * * *` | 每日自动清理开关与时间 |
| `mock.logs.cleanup.batch-size` | `MOCK_LOG_CLEANUP_BATCH_SIZE` | `1000` | 每批删除条数 |
| `mock.idempotency.ttl-hours` | `MOCK_IDEMPOTENCY_TTL_HOURS` | `24` | `Idempotency-Key` 重放有效期 |
| `mock.idempotency.wait-seconds` | `MOCK_IDEMPOTENCY_WAIT_SECONDS` | `5` | 同键在途等待秒数 |
| `mock.idempotency.lease-seconds` / `heartbeat-seconds` | `MOCK_IDEMPOTENCY_LEASE_SECONDS` / `MOCK_IDEMPOTENCY_HEARTBEAT_SECONDS` | `90` / `30` | 执行租约与续租间隔 |
| `mock.recording.max-body-bytes` | `MOCK_RECORDING_MAX_BODY_BYTES` | `262144` | 录制 body 上限（1KB–1MB） |
| `mock.recording.max-entries` | `MOCK_RECORDING_MAX_ENTRIES` | `200` | 每环境录制条数上限（1–5000） |
| `mock.recording.retention-seconds` | `MOCK_RECORDING_RETENTION_SECONDS` | `3600` | 录制保留秒数（最小 60） |
| `mock.agent.offline-after-seconds` | `MOCK_AGENT_OFFLINE_AFTER_SECONDS` | `0` | `0`=按 `3 × heartbeatSeconds` 判离线 |
| `mock.agent.retention-days` | `MOCK_AGENT_RETENTION_DAYS` | `7` | 离线探针记录保留天数 |
| `mock.agent.cleanup.enabled` / `cron` | `MOCK_AGENT_CLEANUP_ENABLED` / `MOCK_AGENT_CLEANUP_CRON` | `true` / `0 40 3 * * *` | 探针记录清理开关与时间 |
| `--spring.profiles.active=postgres` | `POSTGRES_HOST` / `PORT` / `DB` / `USER` / `PASSWORD` | 见 [porting.md](docs/porting.md) | PostgreSQL 16 |
| `--spring.profiles.active=sqlite` | `SQLITE_PATH` | `./data/mockdb.sqlite` | SQLite（单连接串行写） |
| `--spring.profiles.active=mysql` | `MYSQL_HOST` / `PORT` / `DB` / `USER` / `PASSWORD` | 见 [porting.md](docs/porting.md) | MySQL 8 |

### 5.2 探针（`-javaagent` 参数 / `MOCK_AGENT_*`）

| 参数 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `enabled` | `MOCK_AGENT_ENABLED` | `true` | `false` 时探针完全 no-op |
| `server` / `base_url` | `MOCK_AGENT_BASE_URL`（或 `MOCK_AGENT_SERVER`） | `http://localhost:8081` | 平台地址 |
| `projectCode` / `project` | `MOCK_AGENT_PROJECT`（或 `MOCK_AGENT_PROJECT_CODE`） | `DEMO` | 项目编码 |
| `environment` | `MOCK_AGENT_ENVIRONMENT`（或 `MOCK_AGENT_ENV`） | 项目默认环境 | 规则归属环境，未知环境报错不回落 |
| `config` | `MOCK_AGENT_CONFIG` | 空 | `.properties` 配置文件路径 |
| `refreshSeconds` / `heartbeatSeconds` | `MOCK_AGENT_REFRESH_SECONDS` / `MOCK_AGENT_HEARTBEAT_SECONDS` | `3` / `10` | 规则刷新周期（`0`=仅启动一次）/ 心跳周期（1–3600s） |
| `httpIntercept` / `httpInterceptClients` | `MOCK_AGENT_HTTP_INTERCEPT` / `MOCK_AGENT_HTTP_INTERCEPT_CLIENTS` | `true` / `resttemplate,okhttp,apache4,apache5,feign,webclient` | 出站拦截总开关与客户端列表 |
| `httpInterceptTimeoutMs` / `httpInterceptMaxResponseBytes` | `MOCK_AGENT_HTTP_INTERCEPT_TIMEOUT_MS` / `MOCK_AGENT_HTTP_INTERCEPT_MAX_RESPONSE_BYTES` | `3000` / `4194304` | 平台确认超时 / 响应缓冲上限 |
| `recordEnabled` / `recordMaxBodyBytes` / `recordMaxEntries` | `MOCK_AGENT_RECORD_ENABLED` / `MOCK_AGENT_RECORD_MAX_BODY_BYTES` / `MOCK_AGENT_RECORD_MAX_ENTRIES` | `false` / `262144` / `200` | 录制开关与本地队列限制 |

配置优先级：内置默认值 < 配置文件 < 环境变量 < `-javaagent` 参数。完整参数、客户端支持矩阵与协议边界见 [docs/DEVELOPMENT.md §4](docs/DEVELOPMENT.md#4-java-方法-mock-与探针)。

## 6. 测试与构建

```bash
# 后端构建 / 全量测试
mvn -B -DskipTests package
mvn -B clean test
mvn -B -pl mock-agent -am clean test

# 前端单测与构建（Vitest）
cd frontend && npm ci && npm test && npm run build
```

常用验收脚本（需要隔离实例或自行启动临时端口的脚本不会动常驻 8081/5173；依赖认证/第二账号的脚本请按脚本提示启动隔离实例）：

```bash
./scripts/verify-all.sh              # 四类 Mock 端到端验收 + 前端 Vitest 单测
./scripts/verify-local-noauth.sh     # 本机免登录与认证门禁（临时端口）
./scripts/verify-http-completeness.sh
./scripts/verify-observability.sh
./scripts/verify-environments.sh
./scripts/verify-mq-cache-environments.sh
./scripts/verify-agent-status.sh
./scripts/verify-annotation-mock.sh
./scripts/verify-http-outbound-e2e.sh
./scripts/verify-large-response-db-e2e.sh all   # 需要 Docker + PG/MySQL 镜像
```

全部脚本清单、覆盖项、数据库切换和多版本兼容回归命令见 [docs/DEVELOPMENT.md §8](docs/DEVELOPMENT.md#8-测试构建与验收)。

## 7. 文档入口

| 文档 | 内容 |
| --- | --- |
| [docs/USER_GUIDE.md](docs/USER_GUIDE.md) | 面向使用者的接入/使用指南与一页速查表 |
| [mock-frontend-sdk/README.md](mock-frontend-sdk/README.md) | 业务前端接入：字段表、开发许可/生产剔除、拦截矩阵、排障 |
| [mock-frontend-sdk/examples/basic-vite/README.md](mock-frontend-sdk/examples/basic-vite/README.md) | 最小可跑示例工程：直接 `npm i && npm run dev` 验证接入链路 |
| [docs/mock-client-errors.md](docs/mock-client-errors.md) | 接入错误码索引：401/403/`CORS_ORIGIN_NOT_ALLOWED`/404 等现象 → 原因 → 处置 |
| [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) | 运行部署、详细规则语义、探针/录制/MQ/缓存细节、验收脚本与限制归档 |
| [docs/porting.md](docs/porting.md) | 内网/离线构建、数据库 profile、配置与迁移 |
| [docs/token-removal-migration.md](docs/token-removal-migration.md) | Token 子系统移除与存量列清理说明 |
| [docs/p1-user-isolation-design.md](docs/p1-user-isolation-design.md) | 用户隔离与共享环境授权设计 |
| [docs/interaction-spec.md](docs/interaction-spec.md) / [docs/ui-refresh-spec.md](docs/ui-refresh-spec.md) | 前端交互与界面规范 |
| [docs/contract/closed-loop.md](docs/contract/closed-loop.md) | 跨仓库闭环契约说明 |

## 8. 已知限制与设计边界

- 默认**本机免登录**没有跨用户/跨项目授权边界，仅适合本机单用户；多人或对外访问必须先配置账号并开启认证。免登录模式的 Host/`X-Forwarded-For` 拦截不能覆盖所有反代改写方式。
- 接入侧没有凭证校验：探针与 `/mock/**` 依赖配置声明和内网信任，不要直接暴露到公网；`/mock/**` 的环境只由 `X-Mock-Env` 决定。
- 生产环境（显式 `production=true` 或编码 `prod` / `production`）全面禁 Mock：平台拒绝规则写入与导入、`/mock/**` 返回 403，探针清空规则并短路拦截。
- 会话保存在单实例内存，重启后需重新登录；H2 文件库不支持多进程同时写，SQLite 单连接串行化；MQ 与缓存为进程内模拟，不支持多实例共享。
- 探针只织入启动时规则涉及的类；新增类、增删 `@Mock` 方法后必须重启业务 JVM。`void` 方法返回 `null`，复杂泛型/无法反序列化的返回值会回退真实方法。
- HTTP body 匹配最多读取 1MB（超出记 `BODY_TOO_LARGE`），日志请求体预览最多 4KB；响应序列计数在进程内存中，重启或多实例不共享。
- 超时 / 断连注入可按规则粒度配置，也可在响应序列的每一步单独覆盖（跟随规则 / 强制正常 / 指定超时断连）；超时挂起会占用一个请求线程（1–60s，默认 15s），且「断连」只在真实 HTTP 调用上有完整效果，探针/进程内调用退化为空响应体。
- 出站 HTTP 拦截不支持 JDK `java.net.http.HttpClient`；也不覆盖在织入点前自行改写 URI 的自定义客户端。平台只对 `X-Mock-Result: HIT` 使用 Mock 响应，其余回退真实请求。
- 流量录制默认关闭，必须探针 `recordEnabled=true` 且平台环境开关打开；纯文本 body 不脱敏，二进制/超大 body 跳过或截断，默认保留 1 小时。
- 项目导入导出（schemaVersion 2）保留方法规则的注解来源与关联信息（`source` / `agentId` / `paramTypes` / `methodSignature` / `returnType` / `annotationState` 与确认标记），跨项目导入后仍为注解规则而非手工规则；`annotationKey` 会按目标项目/环境重新绑定。导入只新增/覆盖，不删除目标项目中的其他配置；不含账号、日志、缓存值与 MQ 消息。
- MySQL/PostgreSQL/SQLite 已实测，但 MQ/缓存仍按单进程使用；环境编码创建后不可改，可经 `POST /api/environments/{id}/migrate` 或控制台环境行的「迁移」向导（先预览清单、确认后才执行）一键迁移手工 HTTP/方法规则（注解规则/MQ/缓存留守并回报数量，默认 dryRun 预览，生产编码拒绝为目标）；历史应急全停（升级前记录）按候选勾选确认批量解除（面板每类预览至多 50 条，弹窗显示总数并可分页加载其余候选，确认后整批恢复）；批量加条件/改响应的回滚台账已落库（改前快照与批量改动同事务提交，重启后仍可回滚，全局保留最近 20 批）。
