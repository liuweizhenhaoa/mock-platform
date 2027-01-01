# Mock Platform 开发、运行与验收详解

本文承接 README，保留完整的运行参数、接口细节、规则语义、验收脚本与已知边界。第一次接入请先看 [USER_GUIDE.md](USER_GUIDE.md)；内网/离线部署见 [porting.md](porting.md)。

## 目录

1. [运行与部署](#1-运行与部署)
2. [架构、目录与请求链路](#2-架构目录与请求链路)
3. [HTTP Mock 详细规则](#3-http-mock-详细规则)
4. [Java 方法 Mock 与探针](#4-java-方法-mock-与探针)
5. [消息 Mock（MQ）与缓存 Mock](#5-消息-mockmq与缓存-mock)
6. [管理台、日志、幂等与协作](#6-管理台日志幂等与协作)
7. [流量录制与回放](#7-流量录制与回放)
8. [测试、构建与验收](#8-测试构建与验收)
9. [已知限制与设计边界](#9-已知限制与设计边界)
10. [文档与迁移说明](#10-文档与迁移说明)

---

## 1. 运行与部署

### 1.1 技术栈、端口与鉴权

| 层 | 技术 |
| --- | --- |
| 后端 | Java 17（目标字节码）、Spring Boot 3.3.5、Spring Security 6、Spring Data JPA、H2 文件库（默认）/ PostgreSQL / SQLite / MySQL 可选、Jakarta Validation、springdoc-openapi、Lombok |
| Java Agent | ByteBuddy 1.15.11、Jackson 2.17.2，`maven-shade-plugin` 打可执行 agent jar |
| 前端 | Vue 3、Vite 5、Element Plus、Pinia、Vue Router、Axios |
| 构建 | Maven 3.9、Node 22 / npm 10 |

默认端口与地址（`application.yml` 支持环境变量覆盖；`start.sh` 固定把后端绑定到 `127.0.0.1`）：

- 后端：`127.0.0.1:8081`（`BACKEND_PORT`、`SERVER_ADDRESS`）
- 前端：`127.0.0.1:5173`（`FRONTEND_PORT`）
- Swagger UI：`http://localhost:8081/swagger-ui.html`（认证模式下需登录；本机免登录模式可直接访问）
- H2 控制台：已关闭（`spring.h2.console.enabled=false`）

> 本机实际运行时 JDK 为 21，`pom.xml` 以 `release=17` 编译，因此产物可在 Java 17+ 运行。

鉴权与隔离（P0）：

- **模式判定（认证 opt-in）**：默认 `local`（本机单用户、免登录）。只有显式配置才启用 `authenticated`：`MOCK_AUTH_ENABLED=true`，或配置了 `MOCK_ADMIN_PASSWORD`（或第二账号）。**历史 `app_users` 账号会保留，但不再作为认证开关**。监听非 `127.0.0.1` / `::1` 且无认证配置时拒绝启动；`MOCK_AUTH_ENABLED=false` 不能覆盖已配置的凭据。
- **免登录模式安全边界**：固定身份 `local`（显示名“本机用户”，角色 `ADMIN`）；`owner` / `createdBy` / `updatedBy` 记 `local`；不做项目归属校验（没有跨用户 / 跨项目授权边界）。为避免反向代理绕过，Host 不是 `localhost` / `127.0.0.1` / `[::1]`，或请求带 `X-Forwarded-For` 时直接返回 403 `LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED`，提示“请开启认证后从外部访问”。
- **认证模式**：除 `/api/health`、`/api/auth/login`、`/api/auth/me`、`/mock/**`、`/api/agent/**`（接入侧按配置声明，不做凭证校验）外，所有 `/api/**`、`/v3/api-docs/**`、`/swagger-ui/**` 都要求登录会话。
- **账号初始化**：默认 `local` 模式不再创建 `admin/admin123`。启用认证时优先使用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD`（配置的密码不强制修改；仍禁止把新密码设为 `admin123`）。仅显式 `MOCK_AUTH_ENABLED=true` 且未设置密码时，启动日志会打印一次随机临时口令，并要求首次登录强制改密。已存在的账号不会被环境变量静默重置。
- **从旧版本升级**：`app_users` 中已有的账号**保留且不清空**，但不再让实例自动进入认证模式；升级后若仍希望登录，请显式设置 `MOCK_ADMIN_PASSWORD`（或 `MOCK_AUTH_ENABLED=true`）再重启。恢复免登录不需要删除账号。
- **非 loopback 启动保护**：绑定 `0.0.0.0` / 具体网卡但未配置账号时，启动直接失败并提示配置 `MOCK_ADMIN_PASSWORD` 或 `MOCK_AUTH_ENABLED=true`，不会静默裸奔。
- 可选第二账号（用于隔离验证/多人）：同时设置 `MOCK_USER_USER` 与 `MOCK_USER_PASSWORD` 才会创建，角色 `USER`，首次登录不要求改密。
- 修改密码：`POST /api/auth/change-password`，提交 `oldPassword` / `newPassword`；新密码至少 8 位且不能是 `admin123`，使用 BCrypt 保存，旧密码立即失效。本机免登录模式下该接口返回 400。
- 会话 cookie：`HttpOnly`、`SameSite=Lax`；CORS 只允许 `MOCK_CORS_ALLOWED_ORIGINS`（默认 `http://localhost:5173,http://127.0.0.1:5173`），不允许 `*`，允许 credentials。所有改变状态的 `/api/**`、`/mock/**` 请求还会校验 `Origin` / `Referer`（跨站来源返回 403 `CSRF_ORIGIN_REJECTED`），两种模式都生效。
- **项目归属与成员**：认证模式下项目有 `owner`，并可通过 `project_members` 共享给 `EDITOR` / `VIEWER`；平台 `ADMIN` 可跨项目读写。单项目配置（改名、删除、Webhook）仍仅项目 owner（或 ADMIN）。本机免登录模式下不校验归属，所有项目均可见可改。
- **审计字段**：Project、HTTP/方法规则、MQ Topic/MQ Rule、缓存条目均带只读的 `createdBy` / `updatedBy`，创建/更新时自动记录当前身份（`local` 或真实登录用户）；字段结构在两种模式下保持一致。
- **接入身份 = 配置声明**：Java Agent 在配置文件中声明 `base_url`、`project`、`environment`；平台据此识别来源并按 `environment` 落数据。没有 Token、没有 `X-Agent-Token`、没有凭证校验，身份边界依赖内网与配置声明（详见 [迁移说明](token-removal-migration.md)）。
- **`/mock/**`**：平台不再校验 Mock Token。环境隔离仅按请求的 `X-Mock-Env` 生效，该请求头**必填**：缺少时返回 400 `MISSING_ENV`，不会回退默认环境；请只在可信内网暴露实例，公网暴露必须叠加认证/网关。

### 1.2 启动

前置：`start.sh` 默认使用 PATH 上的 `mvn`；可用 `MVN=/path/to/mvn` 指定。需要自定义 Maven settings 时设置 `MVN_SETTINGS=/path/to/settings.xml`；离线构建先把依赖预置到本地 `~/.m2/repository`，再设置 `MVN_ARGS=-o`。前端依赖默认**不自动安装**；需要时设置 `INSTALL_FRONTEND=1`，并用 `NPM_REGISTRY` 指向内网 npm 镜像（未设置则跟随 npm 默认配置）。

```bash
INSTALL_FRONTEND=1 NPM_REGISTRY=http://npm.internal.example/ ./start.sh
# 或手动安装/构建
cd frontend && npm ci && npm test && npm run build
```

一键启动：

```bash
cd /path/to/mock-platform
./start.sh
```

脚本行为：

- 三个 jar 任一缺失时执行 `mvn -B -q package -DskipTests`（可加 `MVN_ARGS`）；
- `frontend/node_modules` 缺失时默认**跳过** npm 安装；设置 `INSTALL_FRONTEND=1` 才执行；
- 启动后端（`127.0.0.1:8081`）并等待 `/api/ready` 就绪；
- 启动 Vite 开发服务器（`127.0.0.1:5173`）；无 `node_modules` 或 `START_FRONTEND=0` 时只启动后端；
- PID 写入 `logs/backend.pid`、`logs/frontend.pid`；
- 若后端 jar 比运行中进程新，会重启后端进程。

访问：Web 管理台 <http://localhost:5173>；健康检查 <http://localhost:8081/api/health>；就绪检查 <http://localhost:8081/api/ready>。停止：`./stop.sh`。

自定义端口与账号 / 开启认证：

```bash
# 默认：本机免登录（固定身份 local）
BACKEND_PORT=8082 FRONTEND_PORT=5174 ./start.sh

# 开启认证：配置密码后，打开管理台会要求登录
BACKEND_PORT=8082 FRONTEND_PORT=5174 \
MOCK_ADMIN_USER=admin MOCK_ADMIN_PASSWORD='change-me' \
./start.sh
```

默认不再自动创建 `admin/admin123`。配置的密码不会强制修改；若只设置 `MOCK_AUTH_ENABLED=true` 而未设置 `MOCK_ADMIN_PASSWORD`，启动日志会打印随机临时口令，首次登录必须改密。历史 `app_users` 账号不再自动启用认证：升级后直接重启会回到 `local`，需要登录时显式加回账号配置或 `MOCK_AUTH_ENABLED=true`。临时验收实例如需跳过首次改密，可显式设置 `MOCK_SKIP_PASSWORD_CHANGE=true`；不要在日常/共享实例上使用该开关。

手动启动后端：

```bash
cd /path/to/mock-platform
~/tools/apache-maven-3.9.11/bin/mvn -B -s ~/tools/maven-settings-aliyun.xml package -DskipTests

# 默认：本机免登录，直接启动即可
java -jar backend/target/mock-platform-backend.jar

# 开启认证：配置密码（不会强制改密）
MOCK_ADMIN_USER=admin MOCK_ADMIN_PASSWORD='change-me' \
  java -jar backend/target/mock-platform-backend.jar
# 只设置 MOCK_AUTH_ENABLED=true 而不设密码：使用启动日志中的临时口令并强制改密
# 需要隔离验证时再加：MOCK_USER_USER=user1 MOCK_USER_PASSWORD=user1pass
# 临时测试跳过首次改密：MOCK_SKIP_PASSWORD_CHANGE=true
# 非 loopback 绑定必须配置账号，否则启动失败：
#   java -jar ... --server.address=0.0.0.0   # 会拒绝启动
```

手动启动前端：

```bash
cd /path/to/mock-platform/frontend
npm install --registry=https://registry.npmmirror.com
npm run dev            # 默认代理到 http://127.0.0.1:8081
# 后端换端口时：BACKEND_PORT=8082 npm run dev
npm test               # Vitest 单测（模板筛选、日志导出参数、活动流筛选与资源直达等）
npm run build          # 生产构建，输出 frontend/dist
```

### 1.3 数据持久化与备份

- 默认使用 H2 文件库：`jdbc:h2:file:./data/mockdb`（相对启动目录，即项目根目录 `data/mockdb.mv.db`）。
- 首次启动自动初始化 `DEMO` 项目及示例规则（`default` + `dev` 环境）；已存在 `DEMO` 时不会重复插入。
- 历史数据会在启动时补齐 `owner`（按当前模式使用 `local` 或管理员账号）；Token 列保留但不再读写。
- H2 控制台已关闭；需要排查数据时请先停服务并复制 `data/` 目录，再用 H2 工具离线打开。
- 清空数据：停止后端后删除 `data/` 下数据库文件，重启即可重新初始化。
- 大文本列（HTTP 规则响应体、规则快照、调用日志诊断等）新库按 `text` 建列。旧 H2 库若仍是 `VARCHAR(32600)`，启动时由 `SchemaMigrations` 幂等扩为 `VARCHAR(1000000000)`（H2 对 `text` 的等价映射），已有数据不重写；重复启动不再扩列。手工迁移 SQL 与其它数据库说明见 [porting.md §6](porting.md)。
- P0 改造前的备份位于 `backups/mockdb-20261207-150625.mv.db`（与原始 `data/mockdb.mv.db` 一致）。

### 1.4 切换 PostgreSQL / SQLite / MySQL

PostgreSQL（已实测）：

```bash
POSTGRES_HOST=127.0.0.1 POSTGRES_PORT=5432 POSTGRES_DB=mock_platform \
POSTGRES_USER=postgres POSTGRES_PASSWORD=yourpass \
java -jar backend/target/mock-platform-backend.jar --spring.profiles.active=postgres
```

需要 PostgreSQL 16 与已创建的数据库；`ddl-auto=update` + `SchemaMigrations` 自动建表/补列。大文本列（规则响应体、幂等重放快照、调用日志诊断等）按 `text` 建列，不受 32KB 上限约束；2026-12-10 用 40000 字符响应实测创建、返回与幂等重放均为完整内容。旧库若仍存在 `varchar(32600)` 列，启动时由 `SchemaMigrations` 一次性扩为 `text`，重复启动不再改写。同日用临时 `postgres:16-alpine` 容器验证 **4,456,462 字节**响应：旧列 `varchar(32600)` 启动扩为 `text`，规则保存、数据库字符长度、`/mock` 逐字节返回、完整 `Content-Length` 与真实探针超限回退全部通过；1,000 条规则的环境查询计划使用 `idx_http_rule_project`，多次实测 `Execution Time` 为 0.9–1.9 ms。复现命令见 §3.11 `scripts/verify-large-response-db-e2e.sh`。

SQLite（已实测）：

```bash
SQLITE_PATH=/var/lib/mock-platform/mockdb.sqlite \
java -jar backend/target/mock-platform-backend.jar --spring.profiles.active=sqlite
```

SQLite 只允许单写者，profile 固定 `journal_mode=WAL`、`busy_timeout=15000`，Hikari 只保留 1 个连接串行化写入；调用日志在 SQLite 上加入调用方事务，避免 `SQLITE_BUSY_SNAPSHOT`。旧库无法通过 `ALTER COLUMN` 补 `NOT NULL` 或删除旧约束，这两类迁移在 SQLite 上跳过；新库由 `ddl-auto` 建表。

MySQL（已实测）：

```bash
MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_DB=mock_platform \
MYSQL_USER=root MYSQL_PASSWORD=yourpass \
java -jar backend/target/mock-platform-backend.jar --spring.profiles.active=mysql
```

需要 MySQL 8 与已创建的数据库（`ddl-auto=update` 自动建表）。`scripts/verify-all.sh` **PASS=28 FAIL=0**，HTTP 命中的 trace/规则版本、LOB 读写、活动审计与日志保留清理均通过。MySQL 方言差异由 `SchemaMigrations` 处理：索引改为先查元数据再建（MySQL 不支持 `CREATE INDEX IF NOT EXISTS`），旧约束删除走 `DROP INDEX`，`SET NULL/NOT NULL` 改用 `MODIFY COLUMN`；Hibernate 会把 `LONGVARCHAR` 映射成 64KB 的 `text`，启动时统一扩为 `LONGTEXT`（实测 22 列；实体期望长度已设为 LONGTEXT 容量，扩列后再次启动不再产生 `ALTER`），避免大响应体/规则快照截断；`annotation_key` 的 `varchar(1024)` 唯一索引超过 MySQL 3072 字节上限，改用 `(768)` 前缀唯一索引。HTTP 幂等 claim 已在 MySQL 8 与 PostgreSQL 16 的双实例共享库上验证；MQ 与缓存仍是进程内模拟，不做跨实例一致性。2026-12-10 用临时 `mysql:8.0` 容器验证 **4,456,462 字节**响应：旧 `TEXT` 列启动扩为 `LONGTEXT`，规则保存、数据库字符长度、`/mock` 逐字节返回、完整 `Content-Length` 与真实探针超限回退全部通过；1,000 条规则的环境查询计划使用 `idx_http_rule_project`，MySQL `EXPLAIN ANALYZE` 顶层实际耗时多次为 6–12 ms（含排序与 1,003 行过滤）。复现命令见 §3.11。

### 1.5 登录与访问 API

> 默认本机免登录模式下不需要 cookie，直接访问 `/api/**` 即可；`/api/auth/me` 返回 `mode=local`、`username=local`、`displayName=本机用户`。`/api/auth/login` 返回 400 `AUTH_DISABLED`。下面的登录/改密流程适用于启用了认证的实例。

```bash
BASE=http://localhost:8081
COOKIE=/tmp/mock-platform.cookie

# 认证模式下登录（配置的密码不强制改密；临时口令会返回 mustChangePassword=true）
curl -s -c "$COOKIE" -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"change-me"}' \
  "$BASE/api/auth/login"

# 临时口令首次登录后：强制改密，完成后才能访问其他 API
curl -s -b "$COOKIE" -H 'Content-Type: application/json' \
  -d '{"oldPassword":"change-me","newPassword":"StrongPass#2026"}' \
  "$BASE/api/auth/change-password"

# 当前用户
curl -s -b "$COOKIE" "$BASE/api/auth/me"

# 未登录访问受保护接口 -> 401
curl -i "$BASE/api/projects"

# 登出
curl -s -b "$COOKIE" -X POST "$BASE/api/auth/logout"

# 项目列表：含 owner、createdBy/updatedBy（不再返回任何 Token 字段）
curl -s -b "$COOKIE" "$BASE/api/projects"

# 环境列表：environment 隔离按 code 生效（不再返回 Token 字段）
curl -s -b "$COOKIE" "$BASE/api/projects/1/environments" | jq '.[] | {id,code,name,owner,isDefault}'
```

接入侧不需要任何凭证：探针用配置文件声明 `base_url` / `project` / `environment`；HTTP 调用用必填的 `X-Mock-Env` 选择环境（缺少返回 400 `MISSING_ENV`，不回落默认环境）。Token 相关接口（`/tokens`、`.../mock-token`、`.../agent-token`）已删除，`MOCK_REQUIRE_AGENT_TOKEN` 等开关一并废弃；存量列保留为只读废弃位，见 [迁移说明](token-removal-migration.md)。

后续章节的 `/api/**` curl 在认证模式下默认已执行上面的登录并带上 `-b "$COOKIE"`；本机免登录模式无需 cookie。`/mock/**` 与健康检查两种模式都无需登录。

### 1.6 新项目从 0 到 1 接入

以项目编码 `PAY` 为例：

1. **打开管理台**：打开 <http://localhost:5173>。默认本机免登录直接进入控制台；若已启用认证，用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` 登录，临时口令按提示修改。
2. **创建项目**：进入「项目 / 环境」→「新建项目」，编码填 `PAY`（仅字母数字下划线短横线）。保存后项目列表会出现该项目，默认环境自动生成。
3. **拿到项目编码、环境与 id**：

   ```bash
   curl -s -b "$COOKIE" "$BASE/api/projects" | jq '.[] | {id,code,name,owner}'
   curl -s -b "$COOKIE" "$BASE/api/projects/<项目 id>/environments" | jq '.[] | {id,code,isDefault}'
   ```

4. **让 HTTP Mock 生效**：在「HTTP Mock」页新建规则，或在命令行创建：

   ```bash
   curl -s -b "$COOKIE" -X POST "$BASE/api/projects/<projectId>/http-rules" \
     -H 'Content-Type: application/json' \
     -d '{"name":"pay query","path":"/pay/orders/{id}","method":"GET","statusCode":200,
          "contentType":"application/json","responseBody":"{\"paid\":true}","delayMs":50,
          "priority":0,"enabled":true}'
   curl -s "$BASE/mock/PAY/pay/orders/123" -H 'X-Mock-Env: default'
   ```

   平台不校验 Mock Token。所有 `/mock/**` 请求都必须显式带 `X-Mock-Env: <环境编码>`；缺少该头返回 400 `MISSING_ENV`，不会回退默认环境。请只在可信内网暴露实例，公网暴露必须叠加认证/网关。

   业务侧只需把目标服务地址从真实服务切到 `http://<mock-host>:8081/mock/PAY`（路径保持不变），无需登录。

5. **方法 Mock（可选）**：在「方法 Mock」页按“类名 + 方法名 + 参数匹配”配置规则，业务 JVM 增加启动参数：

   ```bash
   java -javaagent:/path/to/mock-agent.jar=server=http://localhost:8081,projectCode=PAY,environment=default,refreshSeconds=3,heartbeatSeconds=10 \
     -cp ... com.example.YourMain
   ```

   `refreshSeconds=0` 表示仅启动时拉取一次。`environment` 决定规则加载与数据落点，缺省为项目默认环境。探针启动即上报心跳，项目页可看到在线状态、PID/主机、加载规则数和规则校验失败清单。

6. **MQ / 缓存 Mock**：在「消息 Mock」「缓存 Mock」页创建 Topic/规则、读写缓存。当前仅提供 REST 模拟（无 Kafka/Redis SDK 适配），业务代码可通过一层轻量 Adapter 把本地发送/读取切换到平台 REST 接口。
7. **看日志**：业务调用后进入「调用日志」，可按 HTTP/METHOD/MQ/CACHE 与环境过滤，核对命中规则与请求/响应摘要。

### 1.7 环境隔离（P0-6）

环境用于在同一项目内隔离不同阶段（如 dev / test / prod）的规则。

- **编码（code）不可变**：创建后不可修改、项目内唯一，`X-Mock-Env` 只接受编码，不接受显示名；显示名可随时修改，改名不影响已有引用。
- **默认环境**：每个项目自动创建且仅有一个默认环境。新建规则未指定环境时归属默认环境；Mock 请求**不会**回退默认环境，缺少 `X-Mock-Env` 直接返回 400 `MISSING_ENV`。
- **未知环境不回落**：携带 `X-Mock-Env` 但环境不存在时返回 HTTP 404，响应体 `matched=false`、`missReason=ENV_NOT_FOUND`，并记录带请求环境名的调用日志；绝不静默使用默认环境。
- **严格隔离**：请求环境 A 只匹配 `environmentId=A` 的 HTTP / 方法 / MQ 规则与缓存 key，不做默认环境兜底，也没有“所有环境生效”的全局规则。新建规则默认归属当前环境，`environmentId` 必须属于当前项目且非空。
- **存量数据**：启动时自动把 `environmentId` 为空或不属于本项目的规则（含 MQ 规则、缓存 key）迁移到项目默认环境，并补齐缺失的默认环境。
- **删除保护**：默认环境不可删除；删除其他环境前检查 HTTP / 方法 / MQ 规则与缓存 key 引用，存在引用返回 409 并给出数量，无引用才允许删除，不会留下悬空 `environmentId`。
- **探针**：方法规则只加载探针参数 `environment` 对应环境的规则；未传时使用默认环境，环境不存在时规则拉取/心跳返回明确错误。
- **MQ / 缓存**：Topic 与消息记录仍为项目级容器；自动回复规则与缓存 key 随环境隔离，同名规则/key 可在不同环境共存，未知环境 404 不回落。缓存条目唯一约束为 `(project_id, environment_id, cache_key)`。

### 1.8 按用户隔离与共享环境授权（P1）

同一项目内的多个登录用户各自拥有调试空间，同时共享环境可以按人授权。本机免登录模式（固定身份 `local`）不受影响。

- **角色**：项目 owner（`projects.owner`，隐式 OWNER）> EDITOR > VIEWER；平台 ADMIN 可跨项目读写。项目 owner 可添加/移除成员、修改成员角色，OWNER 不能通过成员 API 授予。
- **ADMIN**：完全跨项目读写，不要求是项目成员；仍不能绕过登录。
- **EDITOR / VIEWER**：`EDITOR` 默认可写本项目全部共享环境，`VIEWER` 默认只读；共享环境可对单个成员加授 `EDIT` / `VIEW`，覆盖项目角色的默认权限（可升可降）。
- **个人环境**：编码 `dev-{username}`，`visibility=PRIVATE`。项目编辑者首次列环境时懒创建；项目 owner 通过 `POST /api/projects/{id}/environments/personal` 显式创建（幂等）。其他成员在列表中看不到，直接访问返回 404；个人环境不可授权、不参与导出。项目 owner 可读写成员的个人环境，用于排障。
- **共享环境写权限**：创建共享环境、删除环境、改名、授权仅项目 owner；环境 owner 可管理自己拥有的共享环境。环境不可见 = 404，可见但权限不足 = 403，未知环境编码仍为 404 且不回落默认。
- **可观测数据**：HTTP / 方法 / MQ 规则、缓存 key、调用日志、统计、活动流、规则版本、回收站均按当前用户可见环境过滤；项目 owner 与 ADMIN 看全部。MQ Topic 与消息记录仍为项目级。
- **接入侧**：不再有项目级/环境级 Token；探针以 `project + environment` 配置声明归属，HTTP 以 `X-Mock-Env` 选环境。
- **成员 API**：`/api/projects/{id}/members`（CRUD）、`/api/projects/{id}/environments/{envId}/members`（共享环境授权 CRUD）。移除成员会同步清理其全部环境授权。
- **验收**：认证实例（含 `MOCK_USER_USER` / `MOCK_USER_PASSWORD`）上运行 `BASE_URL=http://127.0.0.1:8083 bash scripts/verify-user-isolation.sh`，覆盖允许与拒绝两类路径。

### 1.9 接入改为配置注册（无 Token）

Token 子系统已整体移除：不再生成、展示、轮换或校验 Token，也不再有 `MOCK_REQUIRE_AGENT_TOKEN` 开关。

- **探针声明**：接入方在配置文件（或启动参数/环境变量）中声明 `base_url`、`project`、`environment`、`enabled`，可选 `agentId`。平台按 `project` 定位项目、按 `environment` 落数据；未知环境编码返回 404，不回落默认。
- **无凭证**：探针请求不带 `token` 参数、不带 `X-Agent-Token`；即使配置里残留旧的 `token=...` / `agentToken=...`，探针也只是忽略并打印一次提示，不会发送。
- **HTTP Mock**：不再校验 `X-Mock-Token`；环境隔离只依赖必填的 `X-Mock-Env`（缺少返回 400 `MISSING_ENV`，不回落默认环境）。请只在可信内网暴露平台；公网访问必须在网关/反代层叠加认证。
- **身份边界**：项目/环境归属来自内网与配置声明，不是密码学凭证。不要将 `/mock/**` 与 `/api/agent/**` 直接暴露到公网。
- **存量数据**：数据库中的 `mock_token` / `agent_token` 等列保留但不再读写（`@Deprecated` + `@JsonIgnore`），未做物理删列；旧值不参与任何校验。完整清单与回滚/清理建议见 [token-removal-migration.md](token-removal-migration.md)。
- **管理台**：Token 页面、导航入口、项目/环境 Token 列与弹窗均已删除；「项目与成员」只保留项目、环境、成员与授权。

### 1.10 常驻容器形态（8081 克隆）：持久目录、部署门禁与自动回滚

本机 8081 有两种形态：`./start.sh` 起的宿主 jar，以及 trade 闭环用的容器克隆 `trade-mock-clone`（只在 docker 网络 `trade-e2e` 内有地址，宿主侧由 `scripts/mock-forward.py` 把 `127.0.0.1:8081` 转发到 `192.168.148.3:8081`）。容器形态的资产一律放在 `MOCK_CLONE_HOME`（默认 `~/data/mock-platform-clone`），**不放 `/tmp`**：macOS 的临时目录清理曾把 jar、H2 数据与 JRE 一起删掉，服务当场失去可重启性。

```
~/data/mock-platform-clone/
├── data/                 # H2：mockdb.mv.db（容器内 /app/data，读写）
├── jre/jdk-21.0.2/       # Linux x64 JDK 21（容器内 /opt/jdk，只读）
├── releases/<ts>-<sha>/  # 每次部署一份 mock.jar
├── current -> releases/… # 唯一「该跑哪个版本」的真相
├── backups/pre-<ts>-<id> # 每次部署前的数据快照（保留最近 3 份）
└── qa/                   # 失败注入用的坏 jar
```

部署与回滚都由 `scripts/deploy-clone-container.sh` 完成，顺序是「先验证再起」：

1. `cp` jar 到 `releases/<时间>-<git短 sha>/mock.jar`（先写 `.part` 再改名，运行中的容器不会看到半个文件），`current` 指向它。
2. 快照 `data/` 到 `backups/pre-…`，用它起 **候选容器**（`trade-mock-clone-candidate`，只绑随机回环端口、不占静态 IP、不碰真实数据目录）。
3. 候选必须过 `/api/ready` 与 `/api/projects`；否则删掉候选直接失败——**运行中的实例完全没被动过**。
4. 通过后：停掉旧容器（H2 正常关闭）→ 改名成 `<name>-prev` 留在原地 → 用静态 IP + 真实 `data/` 起新容器。
5. 新容器健康检查（`/api/health`+`/api/ready`）失败即自动回退：删失败容器、把 `-prev` 改回原名并 `docker start`，`current` 也回指上一个 release；只有成功才清理 `-prev`（`KEEP_PREV=1` 可留）。

常用命令：

```bash
scripts/deploy-clone-container.sh                 # 部署 backend/target/mock-platform-backend.jar
scripts/deploy-clone-container.sh --restart       # 同一版本重建（仍走候选门禁）
scripts/deploy-clone-container.sh --rollback      # 回退到上一个 release（可 --rollback <id>）
scripts/deploy-clone-container.sh --releases      # 列出版本，* 为 current
scripts/deploy-clone-container.sh --status        # 挂载、容器状态、健康、版本
scripts/deploy-clone-container.sh --migrate-data  # 一次性把 /tmp 旧数据目录与 jar 搬进来
RELEASE_JAR=/path/to.jar scripts/deploy-clone-container.sh   # 部署指定 jar（失败注入/临时验证）
```

要点：JRE 必须是 **Linux x64** 的 JDK 21（OrbStack 是 linux/amd64，宿主 macOS 的 JDK 会 `exec format error`）；脚本对 `MOCK_CLONE_HOME`/`JDK_DIR`/`DATA_DIR` 落在 `/tmp`、`/var/folders` 时直接报错（`ALLOW_TMP_PATHS=1` 才放行）；重建保持网络、静态 IP、`-w /app`、只读 jar 与 `MOCK_AUTH_ENABLED=false` 不变，因此 trade18080 侧无需改动。2026-12-21 迁移并验证：坏 jar 被候选门禁挡下（12 次连续健康探测无中断、容器 ID 未变）；用冲突 IP 让切换阶段失败后，`-prev` 自动改名重启、`/api/health` 恢复 UP；`--rollback` 双向切换各一次通过。

> `/tmp/trade-jre/jdk-21.0.2` 目前仍被 **trade18080** 容器只读挂载，删掉会让 TradeAgent 重启即挂；mock 克隆已改用 `~/data/mock-platform-clone/jre/`，该 /tmp 目录要清理需先给 trade18080 换挂载（属于 trade 侧改动）。

---

## 2. 架构、目录与请求链路

```
mock-platform/
├── pom.xml                 # Maven 聚合父工程（backend / mock-agent / mock-annotations / demo-app）
├── start.sh                # 一键启动后端 + 前端（默认 8081/5173）
├── stop.sh                 # 停止由 start.sh 启动的进程
├── scripts/
│   ├── demo-method.sh      # Java Agent 方法 Mock 演示（按配置接入，无 token）
│   ├── verify-all.sh           # 四类 Mock 端到端验收 + 前端单测 / SDK 单测与构建冒烟 / 示例工程 / 前端接入页 CDP（自动识别模式）
│   ├── verify-security.sh      # 鉴权/隔离/CORS/监听地址验收（认证模式）
│   ├── verify-local-noauth.sh  # 本机免登录模式 + 认证门禁验收（临时多端口实例）
│   ├── verify-auth-mode-policy.sh # 历史账号不触发认证 / 显式认证 / 非 loopback 拒绝验收
│   ├── verify-legacy-upgrade.sh # 旧库缺 environment_id 的补列/回填/收紧验收（临时 18086）
│   ├── verify-hardening.sh     # 强制改密 + 敏感字段脱敏验收（临时 8083）
│   ├── verify-http-completeness.sh # Body 匹配 + 多值响应头 + 规则排序验收（自动识别模式）
│   ├── verify-observability.sh # 命中原因/规则 ID/耗时/脱敏 验收（自动识别模式）
│   ├── verify-environments.sh  # 环境隔离验收（自动识别模式）
│   ├── verify-import-export.sh # 导入导出验收（需认证实例 + 普通用户）
│   ├── verify-rule-templates.sh # 规则模板版本/导出导入验收（自动识别模式）
│   ├── verify-http-outbound-e2e.sh # 出站 HTTP 拦截真实探针 E2E（隔离端口）
│   ├── verify-large-response-db-e2e.sh # H2/PG/MySQL 大响应与迁移 E2E（Docker）
│   ├── seed-trade-payment-exception-rules.sh # 重建库后补回 trade/dev 支付场景规则（/pay + X-Mock-Scenario，幂等）
│   ├── seeds/trade-payment-exception-rules.json # 上述 seed 的规则数据（启用/permanent，不覆盖同 method+path+header 的现有规则）
│   ├── verify-mq-cache-environments.sh # MQ 规则/缓存环境隔离验收（自动识别模式）
│   ├── verify-user-isolation.sh # 用户隔离/个人环境/共享环境授权验收（需认证实例 + 第二账号）
│   ├── verify-agent-status.sh  # 心跳/在线离线/规则校验验收（临时 8083）
│   ├── verify-annotation-mock.sh # @Mock 注解自动发现验收（临时 8086 + 可选 UI 冒烟）
│   ├── verify-annotation-ui.mjs # @Mock 草稿确认的 1280x800 UI 冒烟（CDP）
│   ├── ui_instance_filter_smoke.sh # 调用日志实例筛选隔离 UI 冒烟（随机端口 + 临时 H2）
│   └── verify-instance-filter-ui.mjs # 实例筛选/清空/详情实例展示的 CDP 断言
├── backend/
│   └── src/main/java/com/example/mockplatform/
│       ├── controller/     # REST 接口 + /mock 统一入口
│       ├── service/        # HTTP/方法/MQ/缓存/日志/项目等业务逻辑
│       ├── repository/     # Spring Data JPA Repository
│       ├── entity/         # JPA 实体
│       ├── dto/            # 请求/响应记录类型
│       ├── security/       # SecurityConfig、CurrentUser、ProjectGuard
│       ├── config/         # OpenAPI、演示数据初始化
│       └── common/         # 全局异常处理
├── mock-agent/             # -javaagent：拉取规则、字节码织入、返回值转换、命中上报
├── mock-annotations/       # @Mock 注解（编译/开发期依赖，运行期保留注解元数据）
├── demo-app/               # 方法 Mock 演示程序（静态/实例方法 + @Mock 注解样例）
├── frontend/               # Vue 3 管理台（含登录页、路由守卫）
│   └── src/{pages,api,store,router}
├── data/                   # H2 文件库（运行时生成）
└── logs/                   # 启动日志与 PID（运行时生成）
```

`scripts/` 下另有 `verify-active-source.sh`、`verify-emergency-restore.sh`、`verify-p09-collaboration.sh`、`verify-recycle-restore.sh`、`mock-forward.py`（8081 宿主转发器，见 §1.10）及若干 UI 冒烟脚本（`verify-*-ui.mjs`、`ui_*_smoke.sh`）。

### 请求链路

```
浏览器 (Vue @5173, 会话 cookie)
   │  /api/**、/mock/**（Vite dev proxy -> 127.0.0.1:8081）
   ▼
Spring Boot (127.0.0.1:8081)
   ├── /api/auth/**  -> 登录/登出/当前用户（session）
   ├── /api/**       -> Spring Security 鉴权 -> Controller -> ProjectGuard 归属校验
   ├── /mock/{projectCode}/** -> 公开，HttpMockService 匹配规则 -> 响应/日志
   └── /api/agent/** -> 按配置声明识别 project/environment -> 下发方法规则、接收命中上报

业务 JVM (demo-app) -- -javaagent:mock-agent.jar=server=...,projectCode=...,environment=... --> /api/agent/rules
                                                          └────> /api/agent/hits
```

---

## 3. HTTP Mock 详细规则

- 统一入口：`/mock/{projectCode}/**`，例如 `/mock/DEMO/api/users/1`。
- 环境选择：请求头 `X-Mock-Env: <环境编码>` **必填**；缺少返回 400 + `missReason=MISSING_ENV`，未知编码返回 404 + `missReason=ENV_NOT_FOUND`。
- 访问控制：平台不校验 Mock Token；环境隔离只按 `X-Mock-Env` 生效（必填，缺省不回落）。请只在可信内网暴露实例；公网访问必须叠加认证/网关。
- 路径支持：精确匹配、`*` 匹配单段、`{var}` 匹配单段、`**` 匹配任意多段。
- 请求头（`matchHeaders`）：值为 `*` 表示只要求存在；否则大小写不敏感地做“包含”匹配。
- Query（`matchQuery`）：值为 `*` 表示只要求存在；否则大小写不敏感地做等值匹配。
- 匹配条件顺序：先 path / method，再 header、query，最后 body。只有全部条件都满足才会命中。
- 命中响应会带 `X-Mock-Result: HIT`、`X-Mock-Rule-Id`、`X-Mock-Delay-Ms` 等响应头；调用日志同时记录 `ruleId` / `ruleName` / 规则 owner。
- 有效期：页面新建 HTTP 规则默认“永久”（可改 1h/1d/7d/永久）；直接调 API 新建且未传 `expiresAt` / `permanent` 时后端默认 24 小时。停用或到期后该路径返回 `404 NO_RULE`，不会回落真实接口。
- 未命中返回 404，JSON 中包含 `"matched": false` 与 `No mock rule matched this request`。

### 3.1 规则排序（同优先级不会误抢）

启用规则按以下顺序逐项比较，取第一条全部条件命中的规则：

1. `priority` 降序；
2. 带来源 IP 条件（`sourceIps` 非空）优先于不限来源；
3. 有 body 匹配（`bodyMatchType != NONE` 或 `matchBody` 非空）优先于无 body；
4. 条件数量（`matchHeaders` + `matchQuery` + `matchConditions` 条数）多者优先；
5. path 字面段数量多者优先；
6. path 通配段（`*` / `**` / `{var}`）数量少者优先；
7. `id` 升序。

因此同 path / method / priority 下，通用规则不会抢掉更具体的 IP 定向或 body 规则。日志和 `X-Mock-Rule-Id` 可直接看到实际命中的规则。

来源 IP 条件（`sourceIps`）支持单个 IPv4/IPv6、CIDR 与逗号/空格分隔的多个值，留空表示不限；匹配对象是服务端看到的 TCP 来源地址（`remoteAddr`），**不信任 `X-Forwarded-For`**（免登录模式还会直接拒绝携带该头的请求）。条件不合法时保存/导入直接报错，不做 DNS 解析。

### 3.2 Body 匹配

| 字段 | 说明 |
| --- | --- |
| `bodyMatchType` | `NONE`（默认）/ `EXACT` / `CONTAINS` / `JSON` |
| `bodyMatchValue` | 文本或 JSON 字符串；`EXACT` / `CONTAINS` / `JSON` 时不能为空，最大 1MB 字符 |

- 请求体按需读取：先读 4KB 日志预览；仅当当前环境存在 body 规则时继续读取到上限 **1MB**。超过上限时，带 body 匹配的规则不命中并记录 `BODY_TOO_LARGE`；只按 path/header/query 匹配的规则仍可命中。
- `EXACT`：请求体按 UTF-8 解码后与规则值逐字符完全相等（不做 trim、不忽略空白）。
- `CONTAINS`：请求体字符串包含规则值。
- `JSON`：请求体必须是合法 JSON，且规则 JSON 是请求 JSON 的“子集”：
  - 对象：规则中的每个字段都必须在请求中存在，并递归满足子集关系；请求可以有多余字段；
  - 数组：长度必须相等，按下标逐个递归匹配；
  - 标量：JSON 类型必须一致且值相等；数字按数值比较（`1` 与 `1.0` 视为相等）。
- 请求体不是合法 JSON（尾随多余内容也算非法）时记录 `BODY_INVALID`；合法但与规则不满足子集关系时记录 `BODY_MISMATCH`。

### 3.3 字段条件 `matchBody`（按金额/批次分流）

`bodyMatchType` 只能整体比较请求体；需要“金额 100 走小单、金额 ≥1000 走大单”时使用 `matchBody`：

```json
[
  { "path": "amount", "operator": "gte", "value": 1000 },
  { "path": "order.batchNo", "operator": "regex", "value": "B-\\d{4}" }
]
```

| 字段 | 说明 |
| --- | --- |
| `path` | 字段路径；支持嵌套对象与数组下标，如 `amount`、`order.amount`、`order.items[0].sku`；可省略开头的 `$` / `$.` |
| `operator` | `equals` / `notEquals` / `gt` / `gte` / `lt` / `lte` / `regex` / `exists` |
| `value` | 比较值；`gt/gte/lt/lte` 接受数字或数字字符串，`regex` 接受正则字符串，`exists` 省略或填 `true/false` |

- 多个条件之间、以及与其他匹配条件（method、path、`matchHeaders`、`matchQuery`、`sourceIps`）之间均为 **AND**。
- `regex` 是整串匹配；数字比较会把 `"1000.00"` 按数值处理；`equals` 对字符串/布尔类型严格比较。
- `exists` 不带 `value` 时默认要求字段存在；`exists: false` 要求字段不存在。
- `matchBody` 最多 50 条，path 最长 256，正则最长 512；保存、导入、复制项目时都会重新校验，非法操作符/路径/正则/数值直接报错。
- 请求体不是合法 JSON 时记录 `BODY_INVALID`；条件不满足记录 `BODY_MISMATCH`，日志 `diagnostics.candidates[].failedConditions[]` 会带 `type=BODY_CONDITION`、`path`、`operator`、`expected`、`actual` 与中文说明。
- **不回退**：旧规则的 body-only fallback 只适用于没有 `matchBody` 的规则；带 `matchBody` 的规则条件不满足时严格 404，避免按金额分流的规则被错误兜底。
- 旧规则不配置 `matchBody` 时行为与之前完全一致；`bodyMatchType` 与 `matchBody` 可以同时使用，两者都需满足。

```bash
# 金额 100 命中“小单”规则（规则需先按示例创建）
curl -i -X POST http://127.0.0.1:8081/mock/<project>/pay \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' -d '{"amount":100}'

# 1000.00 按数值命中“大单”规则
curl -i -X POST http://127.0.0.1:8081/mock/<project>/pay \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' -d '{"amount":"1000.00"}'

# 500 两边都不满足：404 BODY_MISMATCH，不会落回任何旧规则
curl -i -X POST http://127.0.0.1:8081/mock/<project>/pay \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' -d '{"amount":500}'
```

### 3.4 条件匹配扩展 `matchConditions`

`matchConditions` 是可选字段，用于按 Header / Query / JSON Body 字段用算子选择同一路径下的不同规则，老字段 `matchHeaders` / `matchQuery` / `bodyMatchType` 语义不变。

- **来源**：`HEADER`、`QUERY`、`BODY`。
- **字段**：Header/Query 写参数名；`BODY` 写 JSONPath 子集（`$`、点号字段、`[0]` 下标、引号字段；不支持 `..`、`[*]` 等通配）。
- **算子**：`equals`、`notEquals`、`contains`、`regex`、`exists`、`notExists`。
- 同一规则内多条条件按 AND 组合；与旧字段同时存在时也需全部满足。
- Header/Query 名称不区分大小写；`equals` / `notEquals` / `contains` 忽略大小写，多值参数任一满足即可；`regex` 使用 `Pattern.find()`。
- BODY 的 `equals` / `notEquals` 对数字字符串按 `BigDecimal` 数值等价（如 `"1000.00"` 与 `1000`）。
- 限制：最多 50 条，`field` 最长 256，正则最长 512，标量值最长 4096。
- 保存/导入时校验非法 `source`、`operator`、正则和 JSONPath，返回可读 400 错误。
- 带 `matchConditions` 的规则不满足条件时严格 404，不回落其他旧规则；日志未命中响应带 `CONDITIONS_MISMATCH`。
- 导出为 `x-mock-match-conditions` 扩展；Postman 导出/复制 curl 不包含 `matchConditions`（需手工补全）。
- 前端「HTTP Mock」新建/编辑页面支持多行条件编辑（来源 + 字段名 + 算子 + 值），可增删行。

### 3.5 兼容 fallback 与匹配模式

- 旧版 body 条件不满足时，如果存在同 method/path 且其他条件都满足的旧规则，平台可能回退到该规则，并在响应头返回 `X-Mock-Match-Mode: fallback`；完全匹配时该头为 `exact`。
- 带 `matchBody` 或 `matchConditions` 的规则不满足时严格 404；带 body 条件的旧规则自身在 body 缺失或不满足时也可能成为 fallback 候选（由 `fallbackRule` 逻辑决定）。
- 回退不改变规则优先级，只在“严格匹配为零”时发生。

### 3.6 响应头

`responseHeaders` 是 `Map<String, List<String>>`，同名头可配置多个值并按多行写出，例如多条 `Set-Cookie`：

```json
{
  "Location": ["/login"],
  "Set-Cookie": ["a=1; Path=/", "b=2; Path=/"],
  "X-Custom": ["yes"]
}
```

- `Location`、`Set-Cookie`（可多值）、`X-Custom` 以及 CORS 自定义头均会原样写入命中响应；404/未命中响应不会应用规则响应头。
- 保存时校验名称与长度，值最多 4096 字符，禁止 CR/LF 注入。
- **禁止** `Content-Length`、`Transfer-Encoding`、`Connection`、`Keep-Alive`、`Proxy-Authenticate`、`Proxy-Authorization`、`TE`、`Trailer`、`Upgrade`，提交这些头返回 400；响应阶段还会再次过滤。
- `Content-Type` 以规则顶层 `contentType` 字段为准；写在 `responseHeaders` 中的 `Content-Type` 会被忽略。
- 平台保留的 `X-Mock-*` 头（如 `X-Mock-Rule-Id` / `X-Mock-Delay-Ms`）不允许覆盖：提交后会被忽略，响应中始终是平台生成的值。

### 3.7 响应模板变量

响应体支持最小模板变量，按每次调用渲染后写入响应与日志：

| 变量 | 说明 |
| --- | --- |
| `{{random.uuid}}` | 新的 UUID v4 字符串 |
| `{{random.int:a:b}}` | `[a, b]` 闭区间随机整数（a、b 顺序不限） |
| `{{now}}` | 当前时间的 ISO-8601 UTC 字符串 |
| `{{seq}}` | 进程内自增序号，从 1 开始 |
| `{{request.method}}` | 当前请求方法（大写） |
| `{{request.path}}` | 当前请求路径，不含 query |
| `{{request.body}}` | 当前请求体原文 |
| `{{request.query.name}}` | 指定 query 参数；名称不区分大小写 |
| `{{request.header.name}}` | 指定请求头；名称不区分大小写 |
| `{{request.pathvar.name}}` | 由规则路径 `{name}` 捕获的路径变量 |

未知或格式错误的变量保持原样，不会被替换为空；请求上下文中不存在的值（如未传的 query 参数）按空字符串处理。

### 3.8 有状态响应序列

HTTP 规则可配置响应序列（`responseSequence`），同一规则按调用次序返回不同状态/响应体，用于模拟处理中 → 完成、轮询等场景。

- **模式**：`last`（默认，最后一步执行完后保持最后一步）/ `loop`（循环）/ `random`（每次命中按步骤权重随机抽一步）。
- **步骤字段**：`statusCode`、`contentType`、`responseBody`、`responseHeaders`、`delayMs`（步骤延迟优先于规则延迟）、`weight`（仅 `random` 模式生效，整数 1–1000，缺省按 1）。
- **限制**：最多 20 步；状态码 100–599；单步响应体 ≤256KB、合计 ≤1MB；Content-Type ≤128 字符；延迟 0–60000ms；权重 1–1000。
- **计数状态**：内存态按 `(environmentId, ruleId)` 保存，默认 TTL 24 小时、最多 10000 个计数器；重启或多实例不共享，重启归零。`random` 模式的状态返回 `weights` 数组、不返回 `nextStep`。
- **推进语义**：命中在延迟前消耗一步（`random` 模式按权重抽取并计数）；幂等重放不推进序列。
- **响应头**：额外返回 `X-Mock-Sequence-Step`、`X-Mock-Sequence-Total`、`X-Mock-Sequence-Calls`、`X-Mock-Sequence-Mode`（`random` 模式下为 `random`，Step 为本次抽中的步骤序号）。
- **API**：`GET /api/http-rules/{ruleId}/sequence` 查看当前计数；`POST /api/http-rules/{ruleId}/sequence/reset` 重置（保留权重配置）。
- 生产环境不能保存启用的序列规则；导出为 `x-mock-sequence` 扩展并带警告（含 `weight` 字段）。

### 3.9 延迟、故障注入、有效期与提示

- 规则 `delayMs` 模拟响应延迟；序列步骤可单独设置延迟，步骤值优先。
- 规则支持 `expiresAt`、`permanent`；到期由后台定时扫描自动停用并写活动流，匹配前也会过滤过期规则。
- 剩余 10 分钟内到期的规则在「生效中的 Mock」和概览提示续期；编辑时默认保持当前有效期。

**超时 / 断连故障注入（`faultInjection`）**

- **字段**：`HttpMockRule.faultInjection`（`{"mode":"timeout|reset|none","holdMs":1000..60000}`），与 `responseSequence` 一样以 JSON 文本存列 `fault_injection`（`FaultInjectionConverter`）。「慢响应」不新增字段，仍复用 `delayMs`，这样一个行为只有一个旋钮，运行期、控制台预设和日志说法不会分叉。
- **归一**：`FaultInjectionSupport.normalize` 是唯一入口（规则保存、批量、导入、导出包都走它）——mode 去空白转小写、`none`/空即清除、`reset` 强制清空 `holdMs`、`timeout` 缺省 15000 且限 1000–60000，非法值抛 `IllegalArgumentException` → `400`。读取侧 `FaultInjectionConverter.convertToEntityAttribute` 只认 `timeout`/`reset`，陌生 mode 或坏 JSON 一律降级成「无故障」，历史脏数据不能把真实流量打断成 500 或断连。
- **位置**：`HttpMockService.respond()` 的最末尾——序列取步、`delayMs` 睡眠、模板渲染、状态码/响应头、全部证据头都完成后才判断要不要打断，因此它不参与命中决策，也不改变 Case 选择与优先级；断开前 `X-Mock-Fault` / `X-Mock-Fault-Hold-Ms` 已随状态行发出，日志与部分响应都能证明「是 mock 故意打断的」。
- **断开方式**：`abortConnection()` 把状态码 + 证据头写进 `HttpServletResponse`，`Content-Length` 声明原始响应体长度、`Connection: close`，然后 `flushBuffer()` 提交并返回空 body 的 `ResponseEntity`，由 Tomcat 关闭 Socket。调用方因此看到「响应被截断」（curl exit 18、浏览器 `TypeError`、Java `IOException`），而不是一个干净的错误响应；`servletResponse == null` 的进程内/探针路径退化为空 body，不会挂线程。
- **日志**：`responseSummary` 以 `000 ` 开头（控制台按无状态码渲染），正文写明故障类型、未发出的响应体字节数与挂起时长，便于把「mock 注入」和「下游真挂了」分开。
- **幂等**：命中故障时不写完成记录而是 `release` 声明，带同一 `Idempotency-Key` 的重试会重新执行规则并再次断开，避免把调用方读不到的响应记成成功。
- **守卫**：写路径 `ProductionGuard.requireMockAllowed(env, "配置故障注入")`，与响应序列同形——生产环境禁止保存启用的故障规则，清空故障仍可用于收尾；`/mock/**` 在生产环境本就 403。
- **批量与导入导出**：批量创建的 `response.faultInjection` 与接口清单里每条的 `faultInjection`（单条优先、否则沿用整批）都会落到规则；`POST /http-rules/batch/response` 的 `faultInjection` 缺省即「保持不变」，显式 `{"mode":"none"}` 才清除，`mixedResponses` 的比较签名包含故障模式；OpenAPI 用 `x-mock-fault` 扩展往返，导出包（schemaVersion 2）用 `faultInjection` 字段往返，`httpEquals` 会比较它，因此重复导入不会被误判为「无变化」。
- **挂起并发护栏**：`delayMs` 与 `timeout.holdMs` 都在请求线程里 sleep，单条误配置的高频长挂起规则可能占满 Tomcat 线程池（默认 200）。`HoldConcurrencyGuard`（`mock.fault.hold-max-concurrent`，默认 64，`MOCK_FAULT_HOLD_MAX_CONCURRENT=0` 关闭）给「同时处于挂起状态」的请求数设上限：限内行为与无护栏时完全一致；超限不排队——慢响应立即完整作答、超时故障立即掐断，响应头 `X-Mock-Hold-Throttled: delay|timeout|delay+timeout` 与 `responseSummary` 的「挂起并发已达上限、未挂起直接断开 /（护栏跳过 N ms 挂起）」给出证据；故障行的 `000 ` 前缀不变，日志故障过滤仍然命中。
- **已知边界**：故障默认按规则粒度配置，响应序列的每一步可用 `faultInjection` 三态覆盖（留空跟随规则、`{"mode":"none"}` 强制正常、`timeout`/`reset` 单步生效），OpenAPI `x-mock-fault` 仍只表达规则粒度；超时挂起会占用一个请求线程（上限 60s），护栏只防误配置、不做排队削峰，高流量长挂起仍不适合真实联调。

**批量改动的回滚台账（持久化）**

- **入口**：`batch/conditions` / `batch/response` 在非 dryRun 应用后返回 `undoBatchId`；`batch/undo/preview` 给出逐条「改前 / 现在」与范围外漂移，`batch/undo` 只还原范围内字段并消耗批次（重复回滚按「不存在或已过期」拒绝，跨项目按 404 拒绝）。
- **落库**：台账行存 `mock_batch_undo_ledger`（`batch_id` 唯一、`project_id`、`scope`、`created_at`、`payload` 为 `{ruleId: 改前 HttpRuleRequest}` 的 JSON 文本），与批量改动**同一事务**提交——不会出现「改了但记不了账」；回滚消耗与还原也同事务，不会「还原了但台账还在」。服务重启后台账仍在，回滚照常可用（R12 前为进程内 deque，重启即失效）。
- **上限**：全局仅保留最近 20 批，写入时淘汰最旧；被淘汰的批次回滚返回 400 并说明「更早批次已淘汰」。
- **边界**：幂等键重放缓存仍是进程内（10 分钟 TTL），重启后同键会重新执行而非重放旧结果；台账只覆盖批量加条件/批量改响应两类，批量创建与应急全停各有既有的撤销/解除路径。

### 3.10 示例

种子数据：

```bash
# 200 + 示例 JSON + 20ms 延迟（无需登录；环境头必填）
curl -i http://localhost:8081/mock/DEMO/api/users/1 -H 'X-Mock-Env: dev'

# Query 命中 keyword=mock
curl 'http://localhost:8081/mock/DEMO/api/search?keyword=mock' -H 'X-Mock-Env: dev'

# 未命中 -> 404 明确提示
curl -i http://localhost:8081/mock/DEMO/not-exists -H 'X-Mock-Env: dev'
```

同 POST path、不同 body 的两条规则（同优先级，按 body 区分；响应头包含 Location、两条 Set-Cookie 和 X-Custom）：

```bash
curl -b "$COOKIE" -X POST http://localhost:8081/api/projects/1/http-rules \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "create order",
    "path": "/orders",
    "method": "POST",
    "bodyMatchType": "EXACT",
    "bodyMatchValue": "{\"type\":\"create\"}",
    "statusCode": 201,
    "contentType": "application/json",
    "responseBody": "{\"created\":true}",
    "responseHeaders": {
      "Location": ["/orders/100"],
      "Set-Cookie": ["session=abc; Path=/", "trace=t1; Path=/"],
      "X-Custom": ["create-order"]
    },
    "delayMs": 0,
    "priority": 10,
    "enabled": true
  }'

curl -b "$COOKIE" -X POST http://localhost:8081/api/projects/1/http-rules \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "cancel order",
    "path": "/orders",
    "method": "POST",
    "bodyMatchType": "JSON",
    "bodyMatchValue": "{\"type\":\"cancel\"}",
    "statusCode": 200,
    "contentType": "application/json",
    "responseBody": "{\"cancelled\":true}",
    "responseHeaders": {"X-Custom": ["cancel-order"]},
    "delayMs": 0,
    "priority": 10,
    "enabled": true
  }'

# 命中 create 规则，并看到 Location / 两条 Set-Cookie / X-Custom
curl -i -X POST http://localhost:8081/mock/DEMO/orders \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' \
  --data-binary '{"type":"create"}'

# 命中 cancel 规则；请求可带额外字段（JSON 子集）
curl -i -X POST http://localhost:8081/mock/DEMO/orders \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' \
  --data-binary '{"type":"cancel","reason":"user"}'
```

> 项目 id 以 `GET /api/projects` 返回为准；DEMO 首次初始化通常为 `1`。body 规则与通用规则同 priority 时，body 规则按“具体度”优先。

### 3.11 出站 HTTP 拦截（targetHost）

业务应用继续调用自己的真实下游地址；使用 `-javaagent` 启动后，探针只把**同时命中 `targetHost` 与其余规则条件**的请求改写到平台返回 Mock，其余流量原样透传。业务代码、HTTP 客户端配置和下游地址都不需要改动。

规则新增可选字段 `targetHost`（不填时该规则只通过平台入口 `/mock/{projectCode}/**` 生效，**不会**下发给探针）：

```json
{
  "name": "query user via outbound",
  "path": "/api/users/{id}",
  "method": "GET",
  "targetHost": "api.example.com:8443",
  "statusCode": 200,
  "contentType": "application/json",
  "responseBody": "{\"id\":\"1\",\"name\":\"Mocked\"}"
}
```

`targetHost` 支持：

| 写法 | 含义 |
| --- | --- |
| `api.example.com` | 匹配该主机，任意端口 |
| `api.example.com:8443` | 主机 + 有效端口（显式端口，或 http=80 / https=443） |
| `*.example.com` / `*.example.com:8443` | 匹配子域（不含裸 `example.com`），可限定端口；只匹配同后缀的 host |
| `[::1]` / `[::1]:8080` | 带方括号的 IPv6 字面量，可带端口 |

保存时统一转小写；拒绝协议、路径、空白、逗号列表、未加方括号的 IPv6、IPv6 zone id 和不合法端口（1–65535），不做 DNS 解析。匹配使用请求 URI 的 host / 有效端口；IPv6 必须带方括号。

支持的客户端（全部为反射织入，无业务侧编译依赖）：

| 客户端 | 织入点 | 实测版本 |
| --- | --- | --- |
| Spring `RestTemplate` | 具体 `ClientHttpRequestFactory.createRequest`（不织 `InterceptingClientHttpRequestFactory`） | Spring 5.3.39、6.1.14 |
| Spring `RestClient`（6.1+） | 与 RestTemplate 共用同一织入点；默认 `JdkClientHttpRequestFactory` 也是具体工厂 | Spring 6.1.14 |
| Spring `WebClient` | 默认 `ExchangeFunctions$DefaultExchangeFunction.exchange(ClientRequest)`，同步 `.block()`、`Mono` 与 `Flux` 异步订阅都经过这里 | Spring 6.1.14 + Reactor Netty |
| OkHttp | `OkHttpClient.newCall`，同步 `execute()` 与异步 `enqueue()` 都覆盖 | 3.14.9、4.12.0 |
| Apache HttpClient 4.x | `InternalHttpClient` / `MinimalHttpClient.doExecute` | 4.5.13 |
| Apache HttpClient 5.x | `InternalHttpClient` / `MinimalHttpClient.doExecute` | 5.3.1 |
| Feign | 任意具体 `feign.Client.execute(Request, Options)` | feign-core 12.1（`Client.Default` + 自定义实现） |
| JDK `java.net.http.HttpClient` | 不支持 | — |

各客户端说明：

- **RestClient** 不需要单独的织入点：它最终仍调用具体 `ClientHttpRequestFactory.createRequest`，与 RestTemplate 完全同语义。因此 `httpInterceptClients` 里关闭 `resttemplate` 会同时关闭 RestClient；自定义 `ClientHttpRequestFactory` 只要不是 `InterceptingClientHttpRequestFactory` 也会被覆盖。
- **WebClient** 织入默认 `DefaultExchangeFunction.exchange`，这是连接器真正发包前最后一个仍保留 method、URI、headers 和 body inserter 的稳定位置。同步 `.block()`、`bodyToMono().subscribe()/toFuture()` 和 `bodyToFlux()` 走同一个入口：命中时返回构造好的 `ClientResponse`，不订阅真实 exchange；未命中时原样返回/重新订阅原 `Mono`。转发是阻塞调用，统一放到 Reactor `boundedElastic`，避免占用 Netty event loop。需要 body 匹配时会重放 `ClientRequest.writeTo` 做快照，原请求仍由 WebClient 发出；body 不可安全重放时直接透传。响应同样受 4 MB 上限和流式类型回退约束。**取消语义**：订阅被 `dispose()`/`cancel()` 后不会再发出真实请求；若平台确认已经在线程池中执行，其结果会被丢弃，阻塞中的平台确认不会被强制中断（避免线程池残留中断标志）。**平台确认超时**按未命中处理，回退执行原请求；调用方自身的超时、取消仍按原客户端语义生效，不会被探针改写。
- **OkHttp** 使用独立的 `AgentBuilder` + `REDEFINE` + `Advice`：`OkHttpClient` 含有 Kotlin 生成的、不是合法 Java 标识符的 `-deprecated_dispatcher()`，ByteBuddy 在 rebase/redefine 时会校验并拒绝；关闭 `TypeValidation` 后仅改写 `newCall` 方法体即可，不改类格式。返回的 `Call` 代理同时覆盖同步 `execute()` 与异步 `enqueue()`；异步命中在探针线程池中回调，未命中直接委托原 `Call`，不会二次发包。回调方法通过反射调用时会先 `setAccessible(true)`，因此包级私有匿名回调和 lambda 也能收到结果。
- **JDK `HttpClient` 未支持（2026-12-10 复核 JDK 21.0.8 / 17.0.15）**：公开类型 `java.net.http.HttpClient` 的 `send` / `sendAsync` 是抽象方法，真正实现位于 `jdk.internal.net.http.HttpClientImpl`；该包默认不导出，构造后的请求与 publisher 不可变，也没有公开拦截器或回调点。唯一可织入的位置是 JDK 内部实现，跨 JDK 版本不稳定，因此维持不支持结论。需要 JDK 自带客户端时，请改用 RestTemplate、RestClient、WebClient 或 OkHttp，这些路径均已实测。

工作方式与回退：

- 探针从 `/api/agent/http-rules` 拉取**仅含 `targetHost`**的启用规则，在本地按 host、method、path、header、query、body 及平台相同的具体度顺序匹配；本地不匹配的请求直接透传，不会访问平台。
- 候选请求会被转发到 `{base_url}/mock/{projectCode}{原 path}`，携带原 method、query、body、headers 及配置的 `X-Mock-Env`。只有平台返回 `X-Mock-Result: HIT` 才使用 Mock 响应；平台未确认命中（404/其他状态、网络错误、超时）时，客户端执行原请求。
- 转发使用独立 JDK `HttpClient` 且有线程级转发标记；发往平台自身 origin 的请求（包括业务代码直接调用平台）永远透传，避免递归改写。
- 响应默认最多缓冲 **4 MB**（`httpInterceptMaxResponseBytes`，可配置范围 1 KB–64 MB）。平台声明 `Content-Length` 超限时在读取前直接拒绝；没有 `Content-Length` 的分块响应用 `readCapped` 读到超限立即停止；响应类型为 `text/event-stream` / `application/stream+json` / `application/x-ndjson` 时不做缓冲。以上情况都不使用该 Mock，回退执行原请求，以真实链路结果为准。平台侧规则响应体不截断：H2 旧库的 32600 字符上限已由启动迁移扩到 10 亿字符；PostgreSQL 旧 `varchar(32600)` 扩为 `text`，MySQL 旧 `TEXT` 扩为 `LONGTEXT`。2026-12-10 的真实后端 + 真实探针 E2E 已在 H2、PostgreSQL 16.16 与 MySQL 8.0.46 上保存并返回 **4,456,462 字节**的规则响应，逐字节一致；探针在 `Content-Length` 阶段拒绝并按真实下游返回。请求体在平台侧仍只读取 1 MiB 用于匹配，调用日志仍只保留摘要预览（响应摘要 1000 字符 + `...[truncated]`），与完整响应存储互不影响。
- `RestTemplateBuilder.defaultHeader(...)` 等工厂层追加的 header 在改写时可见；有应用拦截器时，拦截器先执行，再匹配并决定是否 Mock。Feign 自定义实现若底层又是已织入的 OkHttp/Apache，本地命中会短路 delegate，不会重复访问平台。
- 未覆盖：自定义 `ExchangeFunction`/自定义传输层在进入织入点前自行改写 URI、以及完全自研的 HTTP 客户端；JDK `HttpClient` 不支持（原因见上）。异步客户端（如 WebClient）命中判断虽在异步链路上执行，但平台确认本身是阻塞调用，已统一移到 `boundedElastic`。

兼容性与端到端回归命令（切换版本时必须 `clean`，避免 Spring 5/6 响应类型描述符混用）：

```bash
# 全量单元/集成测试（默认 Spring 6.1.14 + OkHttp 4.12.0）
mvn -B clean test
# 默认客户端兼容性
mvn -B -pl mock-agent -am clean test
# Spring 5.3（RestClient 测试自动跳过）
mvn -B -pl mock-agent -am clean test -Dspring.version=5.3.39
# OkHttp 3.x（不要用 -Dokhttp.version，Spring Boot BOM 会因此找不到 3.x 的 okhttp-bom）
mvn -B -pl mock-agent -am clean test -Dokhttp.compat.version=3.14.9
```

真实 `-javaagent` 端到端验证（独立 JVM + 隔离端口平台 + 本地真实下游）：

```bash
# 先构建；或先执行 mvn -DskipTests package 再省略 E2E_BUILD
E2E_BUILD=1 ./scripts/verify-http-outbound-e2e.sh
```

脚本会自行选择空闲端口启动后端（内存 H2、关闭鉴权）、Python 下游和四个业务 JVM（大于 4 MB、常规、生产门禁、分块故障），当前 **61/61** 通过。

PostgreSQL / MySQL 的 4 MB+ 存储与迁移链路使用独立脚本；它会在随机回环端口启动临时容器，先建新库、再把响应体列改回旧宽度、以 `ddl-auto=none` 重启验证迁移，然后跑保存、数据库字符长度、`/mock` 与真实探针回退：

```bash
# 需要 Docker；默认 postgres:16-alpine 与 mysql:8.0，可用 PG_IMAGE / MYSQL_IMAGE 覆盖
./scripts/verify-large-response-db-e2e.sh all     # 当前 44/44 通过
./scripts/verify-large-response-db-e2e.sh postgres
./scripts/verify-large-response-db-e2e.sh mysql
```

覆盖：

- RestTemplate、RestClient（默认 JDK 工厂）、OkHttp 同步/`enqueue()` 异步、WebClient `.block()`/`Mono`/`Flux` 的命中改写与未命中透传；Mock 命中的路径不落到下游，未命中路径恰好到达下游一次。
- 真实后端保存并返回 **4,456,462 字节**规则响应，逐字节比对一致；真实探针收到完整 `Content-Length` 后提前拒绝并回退真实下游。
- PostgreSQL 16.16 / MySQL 8.0.46 容器内同样完成旧列迁移、4,456,462 字节保存、数据库字符长度、`/mock` 逐字节返回、完整 `Content-Length` 与真实探针回退；另插入 1,000 条规则验证 `idx_http_rule_project` 查询计划。
- RestTemplate 与 WebClient 流式消费下的 `text/event-stream`、`application/x-ndjson` 回退；WebClient `bodyToFlux(String)` 会按解码后的数据内容断言。
- 分块读取超过 4 MB 的回退仍由 `scripts/e2e/fault_platform.py` 提供。2026-12-10 复核后不放开真实后端的 framing headers：`ResponseEntity<byte[]>` 总会写 `Content-Length`，规则保存阶段禁止 `Transfer-Encoding` / `Content-Length` 是为了防止响应拆分和长度欺骗；仅放开该限制并不能让 Spring/Tomcat 安全地改成无长度分块，反而会破坏协议不变量。要由真实后端产生该边界，需要新增“流式响应”规则类型或专用字段并重做响应写出模型，超出当前规则语义，因此保留故障桩仅覆盖这一条协议边界。
- 生产环境 `X-Mock-Allowed: false`，同步与异步调用都不改写，全部落到下游。

结束后清理平台、下游、故障桩和数据库容器，不影响常驻的 8081/5173。

### 3.12 生产环境禁 Mock（平台 + 探针双侧）

环境带 `production=true`（未显式设置时，编码 `prod` / `production` 自动视为生产）后：

- 管理台显示“生产环境禁止 Mock”提示，HTTP / 方法 / MQ / 缓存的新建与启用入口禁用；已存在规则可停用，不能重新启用。
- 平台拒绝生产环境的规则新建、启用与导入；直接访问 `/mock/{projectCode}/**` 也会返回 403，响应含 `"mockAllowed": false`、`"reason": "PRODUCTION_ENVIRONMENT"`，不会返回 Mock。
- 探针侧：`/api/agent/rules` 与 `/api/agent/http-rules` 返回空数组并带 `X-Mock-Allowed: false`、`X-Mock-Reason: PRODUCTION_ENVIRONMENT`；探针清空已缓存规则并用 `MockGate` 短路所有方法/出站拦截。即使规则缓存过期或平台是旧版本，也不会在生产环境执行 Mock。
- 这套门禁同时覆盖方法 Mock 与出站 HTTP 改写；生产环境业务请求全部走真实链路。

### 3.13 出站匹配性能与并发可见性

探针在规则刷新时一次性完成过滤、排序和 `List.copyOf`，之后通过 `volatile` 引用发布**不可变快照**；请求匹配只做顺序扫描与条件判断，**没有每次请求全量排序**。刷新与请求并发时，读线程要么看到旧快照，要么看到新快照，不会看到半更新的列表或两条规则集的混合。

1001 条同 host/method 规则的基准（目标规则排在最后、所有规则 path 均需比较，属于偏悲观场景；JDK 21.0.8 / i7-9750H）：

```text
[http-match-benchmark] rules=1001 iterations=20000
  p50=0.589ms p95=1.204ms p99=2.030ms
```

单次匹配 p95 约 **1.20 ms**（同一套件不同次运行在 0.4–1.3 ms 波动），低于 5 ms 目标；当前没有发现需要额外缓存的热点，因此未引入会改变语义的索引优化。数字随机器、规则形态和 JIT 状态变化，仅作为本机回归基线。并发可见性测试同时运行 6 个读线程与 1 个写线程，交替发布两套规则，断言每次匹配都来自同一套快照、快照大小稳定、源列表在 `setRules` 后被外部修改也不会影响已发布快照。WebClient 异步测试另覆盖两条生命周期语义：平台确认在途时取消订阅不会落到真实请求；平台确认超时按未命中回退真实请求（调用方自身超时仍按原语义生效）。

```bash
# 基准 + 并发可见性（约 10 秒）
mvn -B -pl mock-agent -Dtest=HttpRuleRegistryPerformanceTest,HttpRuleRegistryConcurrencyTest test
# WebClient 取消/超时/流式回退（含阻塞平台延迟）
mvn -B -pl mock-agent -Dtest=WebClientInterceptTest test
```

### 3.14 TradeAgent 支付场景示例

`trade` 项目 `dev` 环境的基础支付规则 68–71（`/pay`、`/refund`、`/query`、`/close`）与场景规则 147–150 共用真实业务路径 `/pay`，通过不同条件分流：

- **基础规则 68–71**：method + path + `bodyMatchType=JSON`。`/pay`、`/query`、`/close` 要求请求体含 `orderNo`，`/refund` 要求含 `refundNo`；值为 `"*"` 表示“字段必须存在、值不限”。字段名与响应契约不变。
- **兼容回退**：如果只有 body 条件不满足（例如老调用方不传 `orderNo`），平台用第一条满足 method/path/header/query/IP 的规则响应，并在响应头返回 `X-Mock-Match-Mode: fallback`；完全匹配时该头为 `exact`。回退不改变规则优先级，只在“严格匹配为零”时发生。
- **场景规则 147–150**：路径同样是 `/pay`，`priority=100`，各自要求 `X-Mock-Scenario` 等于 `pay-timeout` / `pay-5xx` / `pay-duplicate` / `pay-balance`。不带场景头时它们不会命中，请求落回基础规则——因此场景默认不生效，按需加头即可注入。
- **退款查询 `/refund-query`**：已启用，返回 `success` / `code` / `refundNo` / `refundStatus` / `gatewayRefundNo`，字段与 69/70 对齐。

```bash
# 基础规则：orderNo 命中（X-Mock-Match-Mode: exact）
curl -i -X POST http://127.0.0.1:8081/mock/trade/pay \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' \
  -d '{"orderNo":"ORD-1","amount":100}'

# 不带 orderNo：同一条规则回退响应（X-Mock-Match-Mode: fallback）
curl -i -X POST http://127.0.0.1:8081/mock/trade/pay \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' -d '{"amount":100}'

# 场景注入：命中 147（8s 延迟），响应头 X-Mock-Rule-Id: 147
curl -i -X POST http://127.0.0.1:8081/mock/trade/pay \
  -H 'X-Mock-Env: dev' -H 'X-Mock-Scenario: pay-timeout' \
  -d '{"orderNo":"ORD-1"}'

# 退款查询
curl -i -X POST http://127.0.0.1:8081/mock/trade/refund-query \
  -H 'X-Mock-Env: dev' -H 'Content-Type: application/json' \
  -d '{"refundNo":"RF-1"}'
```

排障时先看 `X-Mock-Rule-Id` / `X-Mock-Result` / `X-Mock-Match-Mode`，再看调用日志的候选规则失败条件。

**环境头（必填）**：`X-Mock-Env` 是必填项，省略时 `/mock/**` 返回 400、`missReason=MISSING_ENV`，并在 `availableEnvironments` 中列出可用环境编码。环境码未知返回 404 + `ENV_NOT_FOUND`；环境已知但没有规则命中返回 404 + `NO_RULE`。

**调用日志关联**：请求头 `X-Trace-Id` 会记录为客户端 Trace ID，`X-Trade-Batch` 记录为批次号；日志页可按两者筛选（Trace ID 同时匹配平台 `X-Mock-Trace-Id` 与客户端值），请求头在详情页以键值表格展示且敏感值保持脱敏。CSV 导出同样接受 `tradeBatch` 参数。

场景规则可通过 `scripts/seed-trade-payment-exception-rules.sh` 重放（已存在同 method/path/header 的规则会跳过）；基础规则与 `/refund-query` 通过 `python3 scripts/update-trade-payment-contract-rules.py --apply` 对齐，脚本会创建缺失规则并同步 matcher。

### 3.15 接口文档工具链：导入、导出、体检、覆盖率与契约校验

HTTP 规则页的「从文档导入」「规则分析」「导出」均以当前项目和环境为上下文，不引入新表，也不改变 `/mock/**` 的匹配与门禁：

- **从文档导入**：`POST /api/projects/{projectId}/http-rules/import/openapi/preview` 与 `/execute`（multipart：`file`、`environmentId`），支持 OpenAPI 3.x、Swagger 2 与 Postman Collection v2.1，JSON/YAML，文件 ≤20MB（超 413）。上传后先预览，可只导入带示例响应的操作（`onlyWithExample`）、把 query/header 示例转成匹配条件（`includeMatchConditions`）、去掉文档 basePath（`stripBasePath`），并设置统一过期时间（`expiresAt`）；执行时带 `specHash` 防止预览后文档被替换，另需 `conflictStrategy`（`skip` 默认，同名 method+path 跳过；或 `overwrite`）与 `include`。同一 method+path 只导第一条；Postman 仅取请求元数据与保存 example，忽略脚本/auth/cookie；Postman 导出集合中的平台请求头 `X-Mock-Env` 会在导入时忽略。生产环境拒绝写入；需 EDIT 权限。
- **导出 OpenAPI 3.0.3**：`GET /api/projects/{id}/http-rules/export/openapi?environment=<code>`，只读（生产可导出）。`servers` 为 `/mock/{projectCode}`；规则通配符转为 `{wildcardN}`，`ANY` 方法写入 `x-mock-any-method`，重复 method+path 放入 `x-mock-alternates`；规则 ID、优先级、启用状态、来源 IP、过期时间、匹配条件（`x-mock-match-conditions`）、响应序列（`x-mock-sequence`）、targetHost、响应头、延迟与模板体等通过 `x-mock-*` 扩展保留。存在兼容性转换时通过 `X-Mock-Warnings-Count` 与 URL 编码的 `X-Mock-Export-Warnings` 响应头返回说明。
- **导出 Postman v2.1**：`GET /api/projects/{id}/http-rules/export/postman?environment=<code>`，只读；Collection v2.1，变量 `baseUrl` 指向 `http://localhost:8081/mock/{projectCode}`，请求自动带 `X-Mock-Env`，保存的响应可直接在 Postman 中回放；有状态序列无法表达时警告忽略。
- **规则体检**：`GET /api/projects/{id}/http-rules/diagnostics?environment=<code>`，只读汇总启用/停用/已过期/24 小时内到期/从未命中（创建超过 7 天）/30 天未使用/重复 method+path+targetHost，并列出问题类型（`EXPIRED`、`EXPIRING_SOON`、`DISABLED`、`DUPLICATE`、`NEVER_HIT`、`UNUSED`）与关联规则 ID；基于 `HTTP` 调用日志。
- **OpenAPI 覆盖率**：`POST /api/projects/{id}/http-rules/coverage/openapi`（multipart：`file`、`environmentId`），只读，要求 VIEW 权限，文件 ≤20MB。逐操作输出 `covered` / `missing` / `disabled`（仅禁用规则）/ `expired`（仅过期规则）/ `unsupported`，并列出文档外的环境规则与覆盖率百分比；summary 含 operations/covered/missing/disabled/expired/unsupported/extraRules/coveragePercent；路径匹配支持 `{var}`、`*` 与 `**`，但按文档原文比较，不自动归一化 basePath。
- **契约差异一键同步**：`POST /api/projects/{id}/http-rules/contract/sync`（multipart：`file`、`environmentId`、`createMissing`（默认 true）、`updateChanged`（默认 false）、`disableExtra`（默认 false）），要求 EDIT 权限，文件 ≤20MB，整批 `@Transactional`。分类复用 `OpenApiImportService.classify`（`conflictKind` ∈ batch-duplicate/foreign/drift）+ 覆盖率同款模式匹配（`OpenApiCoverageService.methodMatches`/`pathCovers`），口径与刚看过的覆盖率报告一致：补缺失只用可被模式匹配判定为未覆盖的操作（通配规则命中即算 covered）；覆盖漂移只写同身份、`createdBy` 属于自己的启用规则，且不改启用/优先级/过期；停用文档外规则只 `setState(false)` 且保留原 `expiresAt`，绝不删除。他人规则、仅停用/过期且漂移、三个勾全空（`IMPORT_VALIDATION_FAILED`）、生产环境（`ProductionGuard` → 400「生产」）、跨项目环境都进 400 或 `pendingReview`，不会静默写入；所有写入走 `HttpRuleService`，版本历史/审计照常。返回 summary + created/updated/disabled/pendingReview 明细，前端弹窗同步成功后自动重跑只读分析。
- **响应契约校验**：`POST /api/projects/{id}/http-rules/contract/openapi`（multipart：`file`、`environmentId`），只读，要求 VIEW 权限，文件 ≤20MB。按 OpenAPI 文档中的响应 schema 校验当前环境规则的响应体配置，支持 type/required/enum/nullable/items/嵌套对象与 `date` / `date-time` / `uuid` 格式；非 JSON 响应体、空响应体、超过 512KB 或包含 `{{` 模板变量的规则跳过校验；issues 最多返回 1000 条。

---

### 3.16 场景化 Case 组合与整套切换（mock_scenarios 实体，非 X-Mock-Scenario 头）

「从单接口到业务场景」的第一段闭环：把多个接口各自选定的 Case 打包成一个「场景」（如 登录成功→下单→支付失败），按环境一键整套切换默认应答。第二段闭环（R22）把 `variables_json` 用起来：场景可定义静态变量，成员响应里的 `{{var.x}}` 占位符在命中时渲染，跨接口状态联动的地基就此打通。第三段闭环（R23）在此之上加「响应字段抽取」：上一接口 Case 命中时把响应里的标量抽进场景**动态变量**，后续接口命中即读——不再只能手写静态值。与 trade 闭环里冻结的 `X-Mock-Scenario` 请求头机制（contract/closed-loop.md §3.4）是**并存的两套机制**：场景是平台实体 + 管理页，运行时表现为对无头请求注入 `X-Mock-Case`，不改动也不替代 X-Mock-Scenario 白名单。

- **数据模型**：`mock_scenarios` 表（项目 + 环境作用域），`items_json` 存成员快照 `[{ruleId,method,path,caseName,ruleName,extract?:[{var,from}]}]`（`extract` 为 R23 抽取配置，可省略），`variables_json` 存静态变量对象 `{"name":"value"}`（保存时校验，见下）；`mock_environments` 增加可空列 `active_scenario_id`——「当前生效场景」是环境级状态，一个环境同时最多启用一个场景，不同环境互不影响。抽取产生的**动态值刻意不落库**（`ScenarioExtractionService` 内存态）：它是场景激活期间的瞬时联动状态而非用户配置，进程重启、场景停用/删除/重新启用都会清空，回到「只有静态变量」的世界——相比落库没有陈旧窗口，也不需要迁移新表。
- **API**：`GET/POST /api/projects/{projectId}/scenarios`（`?environment=<code>` / body `environmentId`）、`PUT/DELETE /api/projects/{projectId}/scenarios/{id}`、`PUT /api/projects/{projectId}/scenarios/active?environment=<code>`（body `{"scenarioId":N|null}`，返回 `{environmentId, activeScenarioId}`）。成员必须是「可切换 Case」（带 `X-Mock-Case` 标记、经 `MockCaseMarker` 读取的规则），同一接口（method+path）只能选一个 Case，同环境名称唯一，空成员拒绝——各自 400；成员的 `extract` 配置同样保存时校验（路径/变量名/条数，见 R23 段）——创建 201、删除 200（删除同时清理环境的生效引用与抽取状态）。VIEW/EDIT 权限与规则页一致。
- **运行时注入**：`HttpMockService.handle()` 只在「环境已启用场景」**且**「请求没带 `X-Mock-Case` 头」时注入：取生效场景的 Case 映射，沿既有分发顺序找到第一条 method+path 匹配的成员，用 `InjectedHeaderRequest` 包装请求注入 Case 名并重算脱敏后的 headers——因此响应头 `X-Mock-Case` 回显与调用日志证据里注入可见，hit-stats 的「请求要的 Case 有没有被认领」口径与显式头一致。带显式头的请求永远以头为准，SDK/插件手动选 Case 行为不变；成员规则被停用/过期/删除时不注入，该接口自然回落默认 Case，绝不 404。
- **SDK/config 下发**：`GET /api/mock-client/config` 新增可空 `scenario` 块 `{id,name,items:[{ruleId,method,path,case}]}`，场景声明了变量时块内再加 `variables:{name:value}`（R23 起为**当前生效值**：动态抽取值覆盖同名静态值），未启用场景时不下发（序列化 `non_null`）；旧 SDK 忽略未知字段，纯增量。
- **场景变量与占位符渲染（R22）**：变量名须匹配 `[A-Za-z_][A-Za-z0-9_.-]{0,63}`、值只支持字符串（≤2048 字符）、每场景 ≤50 个、JSON ≤64KB，违反即 400（静态变量的值形态至今只接受字符串；「从上一个接口响应抽取」由 R23 的成员 `extract` 配置承载，400 文案直接指向该入口）。渲染复用 `ResponseTemplateRenderer`，解析顺序：内置 token（`random.uuid`/`random.int:a:b`/`now`/`seq`/`request.*`）→ `{{var.<名>}}` → 裸 `{{<名>}}`（裸名最后解析，`{{now}}` 等内置语义不变）；未定义的名字保持字面，拼写错误肉眼可见。渲染点为命中响应的 Body 与自定义响应头值（含响应序列步覆盖头）；平台自身回显头在渲染循环之后写入、不受变量影响；幂等重放返回存储快照、不重新渲染。变量跟着「场景生效」走：显式 `X-Mock-Case` 头只豁免注入、不豁免变量。
- **响应字段抽取（R23）**：成员可选配 `extract:[{var,from}]`——该成员规则**命中**时，从「最终渲染后的响应体」（调用方实际看到的内容，含响应序列步的 body）按 `from` 路径抽标量，写入场景动态变量 `var`。路径语法是刻意最小的「点号字段 + 数字下标」（`data.order.id`、`items[0].sku`，`JsonPathLite.PATH_PATTERN`，≤256 字符），无过滤/通配/表达式；只能抽**标量**（字符串/数字/布尔；JSON null 视为空串），对象/数组一律算未命中。保存口径（400）：变量名同静态变量口径、路径必须匹配语法、同成员内变量名不得重复、单成员 ≤10 条、全场景 ≤50 个抽取变量。渲染时动态值**覆盖**同名静态值（config 与 diagnostics 呈现的都是合并后的当前生效值）；多个成员抽同名变量按「后命中覆盖」，不做显式步骤编排——场景步骤的整体编排/条件/循环不在本轮范围。失败语义确定且**不动旧值**：响应体不是 JSON → `fail:not-json`；路径断裂或指向非标量 → `fail:not-found`；超出 50 上限的新变量名 → `fail:limit`。抽取跟着「响应已生成」走：故障注入掐断连接时状态已推进、证据照记；幂等重放不走命中链路、因此绝不重复抽取。停用→再启用（或换一个场景启用）即清空，启用永远从干净状态开始。
- 步骤编排与成员条件（R26，backlog「场景步骤编排」）：场景新增可选 `orchestration:{mode:"free"|"ordered",loop:boolean}`（存 `mock_scenarios.orchestration_json`，缺省/落库为 null 即 free，老场景零变化）。`ordered` 时成员按 `items` 数组顺序作为步骤顺序（1..N）；运行期用进程内游标（`ScenarioFlowService`，与抽取同口径：启用/停用/删除/编辑保存即清空，重启从头开始）记录「下一步期望命中的成员下标」。请求命中某成员接口时先做单步判定：期望步且条件满足 → 注入 Case 并在**该成员规则真正应答后**推进游标（第 N 步后 `loop=true` 回到第 1 步，否则进入 done）；未轮到（`waiting`）/已走过（`passed`）/已走完（`done`）/条件不满足（`condition-false`）一律不注入、回落默认应答而**不推进游标**。显式 `X-Mock-Case` 头仍绝对优先且不推进游标、不写 step 证据；幂等重放不走 respond，不重复推进。成员可带 `when:{var,op,value?}`（`op` ∈ `equals`/`notEquals`/`exists`/`notExists`），在 free 与 ordered 两种模式下都生效，评估对象是「静态变量 + 已抽取动态变量」的合并值（因此条件可读前一步抽取结果）；`equals`/`notEquals` 必须提供字符串 `value`（≤2048），`exists`/`notExists` 不得带值；变量名口径同静态变量；违反即 400；`loop=true` 仅允许 `ordered`。回显头 `X-Mock-Scenario-Step: <序号1基>/<总数>:<outcome>` 只在 ordered 模式或该成员有条件时输出（纯自由无条件场景保持 R23 及以前的响应头不变）；日志 diagnostics 的 `scenario.step` 记录 `{index,total,expected(1 基，封顶 total),outcome,loop?}`；config 下发的 `scenario.orchestration` 在 ordered 时给出 `{mode,loop}`、成员带 `step` 序号与 `when`。控制台场景编辑器新增「步骤编排与成员条件」区：自由/按步骤顺序切换、循环开关（仅 ordered 可用）、已选成员步骤列表（上下移动）、每成员一行条件（变量名/算子/比较值），卡片/横幅展示步骤号、条件徽标与摘要。并发取舍与抽取一致：单实例内存游标，同一场景并发请求可能读到同一期望步。
- **命中回显与日志证据（R22/R23）**：场景生效期间的命中响应带 `X-Mock-Scenario-Active: <场景id>`（头值须 ASCII，故用 id 而非可能含中文的场景名）与 `X-Mock-Scenario-Vars: <变量名升序逗号分隔>`（值不进头避免噪音）；本请求作为来源步执行了抽取时再加 `X-Mock-Scenario-Extract: <var>=<ok|fail:原因>`（升序逗号分隔，值不进头）。调用日志 diagnostics 的 `scenario:{name,injectedCase?,variables?,extractedNames?}` 块（R22 引入，值来自请求开始时的快照）在来源步上追加 `extractions:[{var,from,status}]`；`extractedNames` 标出哪些变量此刻来自抽取而非静态定义。未命中/无场景时无此块。
- **生产环境**：`ScenarioService.setActive` 走 `ProductionGuard.requireMockAllowed`，生产环境拒绝启用场景（允许停用置空）。平台本就禁止在生产新建规则（`HttpRuleService.applyEnvironment` 对新规则一律校验），常规路径下生产不可能持有场景成员，该闸门是纵深防御——集成测试用 repository 直种场景行来覆盖。
- **审计**：活动记录 SCENARIO_CREATED / SCENARIO_UPDATED / SCENARIO_DELETED / SCENARIO_ACTIVATED / SCENARIO_DEACTIVATED。
- **管理台**：左侧「常用」组新增「场景切换」页（scoped 路由 `/p/{code}/e/{env}/scenarios`，legacy `/scenarios`）：场景卡片列表与生效徽标、编辑器按接口勾选 + 每接口单选一个 Case（只列有可切换 Case 的接口，纯兜底不进候选）、变量区（名称/值行编辑 + `{{var.名称}}` 占位符提示，前端同口径校验）、每个已勾选成员下的「响应字段抽取」行（目标变量名 + 来源路径，≤10 条，前端同口径拦截，R23）、生效横幅 + 成员芯片（停用/过期标黄提示「注入自然跳过」）、卡片与横幅标注「变量 N 个 / 抽取 N 个字段」、编辑回填时失效成员计数提示、生产环境「启用」禁用。纯函数在 `frontend/src/utils/scenarios.js`（vitest 覆盖选择回填/健康统计/变量行互转/抽取行校验与 items 组装）。注意 Vue 模板不能内联 `{{` 示例文本，占位符提示要走 script 常量。

---

## 4. Java 方法 Mock 与探针

### 4.1 配置规则

在管理台“方法 Mock”页或 REST 接口创建规则（需登录）：

```bash
curl -b "$COOKIE" -X POST http://localhost:8081/api/projects/1/method-rules \
  -H 'Content-Type: application/json' \
  -d '{
    "className": "com.example.demo.UserService",
    "methodName": "getUser",
    "argMatchType": "CONTAINS",
    "argMatchValue": "1",
    "returnJson": "{\"id\":\"1\",\"name\":\"Mocked Alice\",\"age\":18}",
    "priority": 10,
    "enabled": true
  }'
```

- `argMatchType`：`NONE` / `EQUALS` / `CONTAINS` / `REGEX`。
- 参数文本：单参数取 `String.valueOf(arg)`；多参数取 JSON 数组文本。
- `returnJson` 必须是合法 JSON；探针用 Jackson 转换为方法真实返回类型；转换失败回退真实方法，`void` 返回 `null`。
- 同一类/方法的所有重载都会被拦截；配置多条时按 `priority` 降序生效。
- 页面新建方法规则默认“永久”，直接调 API 未传有效期时后端默认 24 小时。

### 4.2 使用探针

```bash
cd /path/to/mock-platform
./scripts/demo-method.sh
```

脚本会使用 `MOCK_AGENT_PROJECT` / `MOCK_AGENT_ENVIRONMENT`（未设置时默认 `DEMO` / 默认环境）直接接入，不需要登录或读取任何 Token。

等价命令：

```bash
java -javaagent:mock-agent/target/mock-agent.jar=server=http://localhost:8081,projectCode=DEMO,environment=default,refreshSeconds=3 \
  -cp demo-app/target/classes com.example.demo.DemoMain
```

探针参数（`-javaagent:...=` 后以逗号分隔）：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | `false` 时探针完全 no-op：不拉规则、不织入、不上报心跳/注解/命中 |
| `base_url` / `server` | `http://localhost:8081` | 平台地址；规则拉取、心跳、注解与命中上报都走它 |
| `config` / `configFile` | `MOCK_AGENT_CONFIG` | Java `.properties` 配置文件路径；文件键名与下表一致（也可写 `base_url`/`project`） |
| `project` / `projectCode` | `DEMO` | 拉取哪个项目的规则 |
| `environment` / `env` | 默认环境 | 只加载该项目指定环境的方法规则；编码不存在时拉取/心跳明确报错 |
| `agentId` | 自动派生 | 可选的稳定接入标识；注解草稿归属使用它，未设置时按主机 + 项目 + 环境 + 主类派生 |
| `refreshSeconds` | `3` | 规则刷新周期；`0` 表示只在启动时拉取一次 |
| `heartbeatSeconds` | `10` | 心跳周期，范围 1–3600 秒；启动立即上报一次，之后按周期上报 |
| `httpIntercept` | `true` | 出站 HTTP 拦截总开关；`false` 时不织入任何 HTTP 客户端 |
| `httpInterceptClients` | `resttemplate,okhttp,apache4,apache5,feign,webclient` | 启用的客户端列表，逗号分隔；只影响启动时织入哪些客户端。RestClient 由 `resttemplate` 开关控制 |
| `httpInterceptTimeoutMs` | `3000` | 转发到 Mock 平台的超时，范围 100–60000 ms；超时按未命中透传 |
| `httpInterceptMaxResponseBytes` | `4194304`（4 MB） | Mock 响应缓冲上限，范围 1 KB–64 MB；超限或流式响应回退真实请求 |
| `recordEnabled` | `false` | 录制总开关；默认关闭时零抓取零上传，平台无法远程打开 |
| `recordMaxBodyBytes` | `262144`（256 KB） | 录制 body 上限，范围 1 KB–1 MB；超限截断标记 |
| `recordMaxEntries` | `200` | 本地录制队列上限，范围 1–5000；超限丢最旧 |

配置文件示例：

```properties
enabled=true
base_url=http://127.0.0.1:8081
project=PAY
environment=staging
agentId=pay-staging-01
refreshSeconds=3
heartbeatSeconds=10
```

```bash
java -javaagent:mock-agent/target/mock-agent.jar=config=/etc/mock-agent.properties \
  -cp demo-app/target/classes com.example.demo.DemoMain
```

**配置优先级（低 → 高）**：内置默认值 < 配置文件 < 环境变量 < `-javaagent` 启动参数。显式启动参数始终覆盖同名环境变量与文件键。支持的环境变量：`MOCK_AGENT_CONFIG`、`MOCK_AGENT_ENABLED`、`MOCK_AGENT_BASE_URL`（或 `MOCK_AGENT_SERVER`）、`MOCK_AGENT_PROJECT`（或 `MOCK_AGENT_PROJECT_CODE`）、`MOCK_AGENT_ENVIRONMENT`（或 `MOCK_AGENT_ENV`）、`MOCK_AGENT_AGENT_ID`、`MOCK_AGENT_REFRESH_SECONDS`、`MOCK_AGENT_HEARTBEAT_SECONDS`、`MOCK_AGENT_HTTP_INTERCEPT`（或 `MOCK_AGENT_HTTP_MOCK`）、`MOCK_AGENT_HTTP_INTERCEPT_CLIENTS`、`MOCK_AGENT_HTTP_INTERCEPT_TIMEOUT_MS`、`MOCK_AGENT_HTTP_INTERCEPT_MAX_RESPONSE_BYTES`、`MOCK_AGENT_RECORD_ENABLED`、`MOCK_AGENT_RECORD_MAX_BODY_BYTES`、`MOCK_AGENT_RECORD_MAX_ENTRIES`。

**访问行为矩阵**：

| 场景 | 结果 |
| --- | --- |
| `enabled=false` | 不启动任何线程、不拉规则、不上报；即使 `base_url` 不可用也不报错 |
| 任意 `base_url`（含非 loopback），未配置 token | 正常启动并上报；平台不做凭证校验 |
| 配置里残留 `token=...` / `agentToken=...` | 接受但不使用；日志提示一次，不发送任何 Token 头 |
| 未知 `environment` 编码 | 规则拉取/心跳返回 404，不回落默认环境 |
| 平台不可达 | 仅本地日志重试，不阻断业务启动 |

**从旧 `token=...` 迁移**：

1. 直接删除 `token=` / `agentToken=` 与 `MOCK_AGENT_TOKEN`；新旧代码都会忽略它们。
2. 确认 `project` / `environment` 与目标项目环境一致，这是唯一的归属声明。
3. 平台若同时升级，旧版本探针仍可带 token 接入新版平台（token 被忽略），可分批升级。

Demo 预期输出（节选）：

```
[mock-agent] loaded 2 method rule(s) from http://localhost:8081
[mock-agent] installed on classes [com.example.demo.UserService, com.example.demo.DemoUtils]
[demo] UserService#getUser("1") -> User{id='1', name='Mocked Alice', age=18}  => MOCKED
[demo] DemoUtils#greeting("agent") -> "Hello from mock platform"  => MOCKED
[demo] UserService#getUser("999") -> User{id='999', name='real-user-999', age=30}  => REAL
[demo] DemoUtils#add(2, 3) -> 5  => REAL
[demo] RESULT: PASS
```

说明：

- 静态方法、实例方法（含 `private` 实例方法与 `private static` 方法）均支持；未命中规则或返回值转换失败时回退调用原方法。
- 规则中的类名必须填方法声明所在的类，且目标类需在探针启动时已纳入织入范围（启动时规则或 `@Mock` 扫描涉及）。修改已有方法的匹配条件或返回值可按 `refreshSeconds` 热更新；新增类或给已织入类新增方法需要重启业务 JVM。
- 命中会上报 `METHOD` 类型调用日志，可在“调用日志”页查看。

探针相关 API（无需 Token，按请求体/查询参数中的 `projectCode` + `environment` 定位）：

```bash
curl 'http://localhost:8081/api/agent/rules?projectCode=DEMO&environment=default&agentId=agent-xxxxxxxxxxxx'

curl -X POST http://localhost:8081/api/agent/hits \
  -H 'Content-Type: application/json' \
  -d '{"projectCode":"DEMO","environment":"default","className":"com.example.demo.UserService","methodName":"getUser","args":"1","ruleId":1,"returned":"{...}"}'
```

`environment` 缺省为项目默认环境；未知项目 404、未知环境 404。请求即使带 `X-Agent-Token` / `?token=` 也会被忽略。

方法规则支持定向下发：`targetIps`（IP/CIDR 列表，按请求 `remoteAddr` 匹配）与/或 `targetAgentIds`（逻辑 agentId 列表）。两者都留空表示该环境全部实例；有定向条件时只返回匹配当前 `remoteAddr` + `agentId` 的规则。同优先级下定向规则排在通用规则之前，日志与命中上报按实际命中规则记录。探针下载入口：`GET /api/projects/{projectId}/agent/download`（文件名 `mock-agent.jar`）。

### 4.3 探针心跳与规则校验（P0-5）

探针启动后立即向 `POST /api/agent/heartbeat` 上报，之后按 `heartbeatSeconds` 周期上报；请求只携带配置声明的 `projectCode` 与 `environment`，无需 Token。心跳失败（网络错误、404、超时等）只写本地日志，不抛出异常、不影响业务方法返回，也不会阻断启动；心跳线程是 daemon 线程。

心跳字段：`projectCode`、`agentId`（**稳定逻辑身份**：显式配置优先，否则由 `host + projectCode + environment + 主类 + user` 哈希得到，重启不变）、`instanceId`（`host|pid|startTime`，每次进程启动唯一）、`pid`、`hostname`、`startedAt`、`lastRefreshAt`、`heartbeatSeconds`、`loadedRules`、`instrumentedClasses`、`version`、`environment`、`ruleStatuses[]`（`ruleId` / `status` / `message`）；平台同时记录 TCP 来源地址 `remoteIp`。

平台按 `(projectId, 逻辑 agentId)` upsert，因此重启只更新同一行并刷新 `instanceId`。正常停机由 shutdown hook 调用 `POST /api/agent/offline`（`projectCode` / `agentId` / `instanceId` / `environment`），匹配当前实例时立即标记离线（`offlineReason=SHUTDOWN`）；旧实例的延迟上报不会误伤新实例。崩溃或 kill -9 仍由 TTL 兜底。离线记录默认保留 7 天（`MOCK_AGENT_RETENTION_DAYS` / `mock.agent.retention-days`），每日定时清理（`mock.agent.cleanup.enabled` / `mock.agent.cleanup.cron`），只删除超过保留期的历史行，不会删除在线记录。

`GET /api/projects/{id}/agents` 返回当前项目的探针列表（需登录且校验项目 owner）：

| 字段 | 含义 |
| --- | --- |
| `agentId` / `instanceId` | 稳定逻辑身份 / 当前进程实例标识 |
| `host` / `remoteIp` / `pid` | 主机名、最近心跳的 TCP 来源地址、进程号 |
| `online` | `lastHeartbeatAt` 未超过 TTL 且未被显式标记离线时为 `true` |
| `offlineReason` | 在线为空；正常停机为 `SHUTDOWN`；超时为 `HEARTBEAT_TIMEOUT`；从未上报时为 `NEVER_REPORTED` |
| `offlineAt` / `lastHeartbeatAt` | 显式离线时间 / 最近一次心跳时间 |
| `ttlSeconds` | 默认 `3 × heartbeatSeconds`；设置 `MOCK_AGENT_OFFLINE_AFTER_SECONDS`（配置项 `mock.agent.offline-after-seconds`）为正数时覆盖 |
| `lastHeartbeatAgeSeconds` | 距最后一次心跳的秒数 |
| `loadedRules` / `instrumentedClasses` | 探针已加载的规则数 / 已实际织入的类数 |
| `version` | agent jar 版本 |
| `ruleStatuses` | 最近一次上报的逐规则校验结果 |

**在线判定**：默认 3 个心跳周期没有上报即离线（默认 10 秒周期 → 30 秒 TTL）。离线分为两种情况：从未收到任何心跳时接口返回空数组，UI 显示“未接入/从未上报”；收到过心跳但超时则返回 `offlineReason=HEARTBEAT_TIMEOUT`，UI 显示最后心跳时间和“心跳超时”。

**规则校验**：方法规则保存时平台只做格式校验（必填、正则、`returnJson` 合法性），不访问业务 classpath，也**不会因为探针离线而拒绝保存**。新规则或修改后的规则立即重置为：

- `validationStatus=UNVERIFIED`，`validationMessage=等待探针校验`，`validatedAt=null`。

在线探针在启动或每次刷新规则后，用目标 JVM 的 ClassLoader 检查类、方法是否存在，并随心跳上报；平台按 `ruleId` 回填：

| `validationStatus` | 探针 `status` | 含义 |
| --- | --- | --- |
| `VALID` | `LOADED` | 类与方法存在，规则已加载 |
| `INVALID` | `CLASS_NOT_FOUND` | 探针 classpath 中不存在该类 |
| `INVALID` | `METHOD_NOT_FOUND` | 类存在，但不存在该名字的方法 |
| `INVALID` | `ARG_TYPE_MISMATCH` | 方法存在，但没有任何重载能接受规则的参数匹配值（启发式，见下） |
| `INVALID` | `VALIDATION_ERROR` | 其他反射/链接异常 |

`ARG_TYPE_MISMATCH` 判定依据（规则参数文本与现有拦截语义一致）：

- `NONE`：只要方法名存在即可；
- `EQUALS`：匹配值若是 JSON 数组（以 `[` 开头且可解析），则要求存在参数个数等于数组长度的重载；否则要求存在 1 个参数的重载（0 参数和多参数方法无法产生该文本）；
- `CONTAINS` / `REGEX`：参数文本可能是单个参数值或多参数 JSON 数组，只要存在至少 1 个参数的重载即可；`REGEX` 额外允许仅 0 参数的重载在正则能匹配空串时通过。

校验状态在「方法 Mock」列表中显示徽标，编辑弹窗显示规则 ID、类/方法、状态、原因和最后上报时间；失败清单在「项目 / 环境」页展示类名、方法、原因、最后上报时间，支持按当前项目过滤和关键字搜索。**探针未接入或离线时，界面统一显示“未接入/离线，无法校验”，即使历史上报过 `LOADED` 也不会显示为当前通过。**

> 校验只针对启动/刷新时探针收到的启用规则。禁用规则不参与上报；重新启用或修改后会先回到 `UNVERIFIED`，由下一次刷新回填。多个探针同时连接同一项目时，`mock_method_rules` 保存最后一次上报结果，不做按探针的聚合；UI 的在线判断为“至少一个探针在线”。

### 4.4 `@Mock` 注解自动发现（草稿确认制）

业务侧只需给类或方法加 `@Mock`，探针启动时会扫描 classpath 中的注解并上报平台，平台为每个方法生成一条**未启用草稿**；人工在「方法 Mock」页确认返回值并启用后才参与命中。注解依赖位于独立模块 `mock-annotations`：

```xml
<dependency>
  <groupId>com.example</groupId>
  <artifactId>mock-annotations</artifactId>
  <version>1.0.0</version>
</dependency>
```

```java
import com.example.mockannotations.Mock;

@Mock // 标在类上：作用于该类的所有声明方法
public class UserFacade {

    @Mock // 标在方法上：只作用于该方法，可覆盖类级注解
    public User find(String id) {
        return realLookup(id);
    }

    @Mock("{\"id\":\"42\",\"name\":\"Fixed User\"}") // 可选：直接给出返回 JSON
    public User fixed() {
        return realLookup("42");
    }
}
```

**扫描与上报**

- 探针在 `premain` 阶段扫描 `java.class.path` 中的字节码（目录与 jar），只解析注解元数据，**不上传源码或方法体**；上报字段仅包含类名、方法名、签名、参数类型、返回类型、`environment`、`agentId` 和注解里可选的返回 JSON。
- `@Mock` 标在类上时，该类所有声明方法（跳过构造器、静态初始化块、桥接/抽象/原生方法）都生成草稿；方法级注解优先，注解值也以方法级为准。
- 上报接口：`POST /api/agent/annotations`，请求体中的 `projectCode` + `environment` 决定归属与检查环境；无 Token。请求体示例：

```json
{
  "projectCode": "DEMO",
  "agentId": "agent-006ba27bfc8761dd539eac85",
  "environment": "dev",
  "annotations": [{
    "className": "com.example.demo.AnnotatedDemoService",
    "methodName": "annotatedUser",
    "signature": "com.example.demo.AnnotatedDemoService#annotatedUser(java.lang.String)",
    "paramTypes": ["java.lang.String"],
    "returnType": "com.example.demo.User",
    "returnJson": ""
  }]
}
```

**草稿规则**

- 新草稿固定为 `source=ANNOTATION`、`enabled=false`、`validationStatus=UNVERIFIED`、`annotationState=ACTIVE`、`annotationConfirmed=false`，因此不参与探针规则下发，也不会命中。
- 默认返回值按返回类型生成占位：对象/未知类型 `{}`、数组与集合 `[]`、`String` `""`、`char` `" "`、`boolean` `false`、数字 `0`、`void` `null`；若注解里带了合法 JSON，则直接作为初始值并标记 `annotationValueProvided=true`。
- 唯一键：`project + environment + agent + class + method + paramTypes`（平台另有 `annotationKey` 唯一索引）。重复启动、重复扫描只刷新 `lastReportedAt`/签名/返回类型，不重复建行，也**不覆盖用户已确认或已编辑的返回值**。
- `owner` 记录的是探针身份而非登录用户：与心跳共用同一个稳定逻辑 `agentId`（显式配置优先，否则由 `host + projectCode + environment + 主类` 哈希得到，重启不变，便于识别注解移除）。每次进程启动另有 `instanceId`，不影响逻辑身份。
- 多个探针上报同一逻辑规则时合并为一行，保留最后上报者与时间；不会按探针复制规则。

**确认、启用与保护**

- UI 的「确认/编辑」弹窗会锁定环境、类名、方法名与参数匹配（均由代码决定），并展示来源 `@Mock`、探针身份、签名与“未确认草稿”提示。
- 未确认草稿不能直接启用：不传 `confirmAnnotation=true` 返回 400「注解草稿需人工确认返回值后才能启用」；确认了但仍使用生成占位值返回 400「请先填写确认后的返回值」；两者都满足后才允许 `enabled=true`。
- 保存草稿（`confirmAnnotation` 为空/false）只更新内容，不改变启用状态；确认并启用后，探针在下一次规则刷新（`refreshSeconds>0`）或重启时生效。

**注解移除（孤立规则）**

- 下一次扫描若缺少某个已上报签名，平台把对应注解规则标为 `annotationState=ORPHANED` 并记录 `orphanedAt`，**不自动删除**；UI 展示“注解已移除”，支持一键停用或删除，孤立规则禁止直接启用（400「注解已从代码移除（孤立规则）」）。
- 注解恢复后再次扫描，规则回到 `ACTIVE` 并清空 `orphanedAt`，已确认的返回值保留。

**与手工规则冲突**

- 同一 `class#method` 已存在手工规则时，不新建注解行，而是给手工规则打上 `annotationState=CONFLICT`、探针/签名/上报时间等关联信息，并保持手工规则的返回值、启用状态与匹配条件不变；UI 展示“与手工规则冲突”，提示人工决定保留手工规则还是删除后重新扫描。
- 手工规则若修改类名/方法名或环境，平台会自动清除该关联，避免指向错误方法。

**限制**

- 扫描只发生在业务 JVM 启动时：**新增或删除 `@Mock` 方法后必须重启业务 JVM** 才会被发现；平台不会热加载 classpath。
- 注解值必须是合法 JSON 且能按返回类型反序列化；非法值会回退为占位草稿，仍需人工填写确认。
- 默认稳定 `agentId` 包含主机名与主类；同一台机器上多个业务进程若主类、项目、环境都相同，会共享一个注解身份，建议显式传 `agentId=` 区分。
- 注解规则启用后与手工方法规则使用同一套匹配逻辑；参数类型以探针上报的 `paramTypes` 精确定位重载，平台不允许修改。
- 草稿只存在于平台数据库；删除项目/环境会级联清理规则，删除注解不会删除平台规则。

---

## 5. 消息 Mock（MQ）与缓存 Mock

### 5.1 消息 Mock（MQ）

内置模拟，不依赖真实 MQ。种子 Topic：`demo-topic`（任意消息自动回复 `{"ack":true,"source":"mock-mq"}`）。以下接口均需登录。

Topic 与消息记录是项目级容器；**自动回复规则按环境隔离**，遵循与 HTTP / 方法规则相同的 P0-6 严格语义：请求不带 `environment` 时使用项目默认环境，未知环境返回 404，不做回落。

```bash
# 1) 查看/创建 Topic（项目级）
curl -b "$COOKIE" http://localhost:8081/api/projects/1/mq/topics
TOPIC_ID=$(curl -s -b "$COOKIE" -X POST http://localhost:8081/api/projects/1/mq/topics \
  -H 'Content-Type: application/json' \
  -d '{"name":"order-topic","description":"demo"}' | jq -r '.id')

# 2) 创建自动回复规则（CONTAINS ping），environmentId 省略则归属默认环境
curl -b "$COOKIE" -X POST http://localhost:8081/api/mq/topics/$TOPIC_ID/rules \
  -H 'Content-Type: application/json' \
  -d '{"name":"ping reply","matchType":"CONTAINS","matchValue":"ping","replyBody":"{\"pong\":true}","delayMs":0,"enabled":true}'

# 2b) 在 dev 环境创建同名规则（允许，按环境互不影响）
curl -b "$COOKIE" -X POST http://localhost:8081/api/mq/topics/$TOPIC_ID/rules \
  -H 'Content-Type: application/json' \
  -d '{"name":"ping reply","matchType":"CONTAINS","matchValue":"ping","replyBody":"{\"pong\":true,\"env\":\"dev\"}","delayMs":0,"enabled":true,"environmentId":2}'

# 3) 按环境查看规则；不带 environment 时返回全部环境
curl -b "$COOKIE" "http://localhost:8081/api/mq/topics/$TOPIC_ID/rules?environment=dev"

# 4) 投递消息：只匹配当前环境的规则
curl -b "$COOKIE" -X POST "http://localhost:8081/api/mq/topics/$TOPIC_ID/publish?environment=dev" \
  -H 'Content-Type: application/json' \
  -d '{"content":"ping","headers":{"traceId":"t-1"}}'

# 5) 消费尚未消费的生产消息（项目级）
curl -b "$COOKIE" -X POST "http://localhost:8081/api/mq/topics/$TOPIC_ID/consume"

# 6) 消息记录（项目级，最近 200 条，含自动回复）
curl -b "$COOKIE" http://localhost:8081/api/mq/topics/$TOPIC_ID/messages
```

语义：

- 每条投递保存一条 `PRODUCED` 记录；命中第一条启用规则后生成一条 `CONSUMED` 自动回复记录（按规则 id 升序匹配）。
- 投递只匹配目标环境的启用规则；同名规则可以同时存在于多个环境。
- 未知 `environment`（查询、投递、规则引用）一律 404；非本项目 `environmentId` 返回 400。
- `consume` 将尚未消费的 `PRODUCED` 消息标记为已消费并返回。
- 投递与消费均写入 `MQ` 类型调用日志，日志环境列记录实际使用的环境编码。

### 5.2 缓存 Mock

```bash
# SET（ttlSeconds=0 表示不过期），省略 environment 使用默认环境
curl -b "$COOKIE" -X PUT http://localhost:8081/api/projects/1/cache \
  -H 'Content-Type: application/json' \
  -d '{"key":"demo:key","value":"hello-cache","ttlSeconds":0}'

# 在 dev 环境写同名 key（允许，值与默认环境互不影响）
curl -b "$COOKIE" -X PUT "http://localhost:8081/api/projects/1/cache?environment=dev" \
  -H 'Content-Type: application/json' \
  -d '{"key":"demo:key","value":"hello-dev","ttlSeconds":0}'

# GET（不存在或已过期返回 found=false）
curl -b "$COOKIE" 'http://localhost:8081/api/projects/1/cache/item?key=demo:key&environment=dev'

# 列出当前环境的缓存条目（过期项会自动清理）；不带 environment 返回全部环境
curl -b "$COOKIE" 'http://localhost:8081/api/projects/1/cache?environment=dev'

# DELETE 单个 key（当前环境）
curl -b "$COOKIE" -X DELETE 'http://localhost:8081/api/projects/1/cache/item?key=demo:key&environment=dev'

# 清空当前环境缓存（其他环境不受影响）
curl -b "$COOKIE" -X DELETE 'http://localhost:8081/api/projects/1/cache?environment=dev'
```

缓存 key 按环境隔离：同名 key 可在不同环境保存不同值；省略 `environment` 使用默认环境，未知环境返回 404。TTL 到期后读取会返回 `found=false`，并清理数据库记录；读写/删除均记录 `CACHE` 日志。

---

## 6. 管理台、日志、幂等与协作

### 6.1 管理台路由与功能

前端路由（Vite 开发服务器）：

| 页面 | 路径 |
| --- | --- |
| 概览 | `/p/:projectCode/e/:envCode/overview`（`/` 自动解析） |
| HTTP 规则 | `/p/:projectCode/e/:envCode/http-rules` |
| 方法规则 | `/p/:projectCode/e/:envCode/method-rules` |
| 规则模板 | `/p/:projectCode/e/:envCode/templates` |
| 消息 Mock | `/p/:projectCode/e/:envCode/mq` |
| 缓存 Mock | `/p/:projectCode/e/:envCode/cache` |
| 调用日志 | `/p/:projectCode/e/:envCode/logs` |
| 调试台 | `/p/:projectCode/e/:envCode/debug` |
| 探针接入 | `/p/:projectCode/e/:envCode/agent` |
| 流量录制 | `/p/:projectCode/e/:envCode/recordings` |
| 生效中的 Mock | `/p/:projectCode/e/:envCode/active-rules` |
| 活动流 | `/p/:projectCode/e/:envCode/activity` |
| 回收站 | `/p/:projectCode/e/:envCode/recycle` |
| 项目与成员 | `/projects` |
| 设置 | `/settings` |

旧扁平路由（`/http-rules`、`/method-rules`、`/mq`、`/cache`、`/logs`、`/debug`、`/templates`、`/active-rules`、`/activity`、`/recycle`、`/agent`、`/recordings`）保留兼容；`/p/:projectCode/e/:envCode/settings` 重定向 `/settings`。

功能要点：

- 本机免登录模式下 `/api/auth/me` 直接返回已认证的 `local` 身份，路由守卫不会跳到 `/login`，首屏即控制台；顶部显示“本机用户 / 本机免登录”，不提供退出按钮。认证模式下未登录访问任意页面会跳转 `/login`；临时口令（`mustChangePassword=true`）会强制进入 `/change-password`，改密成功后进入控制台。路由守卫以 `/api/auth/me` 的 `authenticated` 与 `mode` 字段为准，而不是只看 HTTP 状态。
- 免登录模式不改变危险操作二次确认：删除规则/项目/Topic/缓存仍然弹窗确认。
- 顶部切换当前项目与环境，状态存 localStorage；项目只能看到自己的。环境下拉展示名称、编码与默认标记。
- 项目支持新增/编辑/删除；项目行的「环境」按钮打开环境管理：编码不可改、显示名/描述可编辑、可切换默认、默认环境禁删、被规则引用的环境删除返回 409。项目列表不再展示任何 Token 字段。
- HTTP/方法/MQ Topic/MQ 规则/缓存均可直接在页面操作。HTTP/方法规则列表展示并可筛选环境，新建规则默认当前环境；HTTP 规则编辑支持 Body 匹配类型/值、条件匹配多行编辑、可重复响应头条目；列表展示 Body 匹配方式与响应头数量。
- 「在线调试」自动带上当前环境的 `X-Mock-Env`（编码）；MQ / 缓存页跟随当前环境，规则与 key 会自动按环境筛选。
- “在线调试”支持从规则回填 method/path/query/body（只回填旧匹配字段，不回填 `matchConditions`），手工填写任意请求体并查看真实响应头与响应体；深链支持 `path/method/body/query/headers/environment/autoSend=1`。
- “调用日志”支持按类型（HTTP/METHOD/MQ/CACHE）、命中情况（命中/未命中）、环境与实例（`instanceId`）、traceId、tradeBatch 等过滤、分页，列表展示环境、规则 ID、未命中原因与耗时；“详情”抽屉可查看请求头、请求体、请求/响应摘要。多实例共享库时，每条日志记录实际处理请求的节点。
- “在线调试”可直接向 `/mock/{projectCode}/...` 发请求并查看状态码、耗时、响应头、响应体；区分未命中 404 与规则故意返回 404（看 `X-Mock-Result: HIT`）。
- 前端不提供登录表单，也不做 401 跳转；本机免登录模式直接进入控制台。认证模式未登录时由接口返回 401，页面保留在原处并提示。
- HTTP 规则页支持「新建规则」「从调用日志生成规则」「从文档导入」「规则分析」（规则体检/OpenAPI 覆盖率/响应契约校验）「导出」，详见 §3.15；「复制 curl」必含 `X-Mock-Env`，非 GET/HEAD 自动 Content-Type，带旧 matchHeaders/query/body，有 `targetHost` 时注释出站拦截目标。
- 顶部提供「生效中的 Mock」「活动流」「回收站」；项目编辑可配置协作 Webhook。

### 6.2 日志模型与排障

四类 Mock 共用一张 `invocation_logs` 表，关键字段：

| 字段 | 说明 |
| --- | --- |
| `environment` | 本次请求解析出的环境编码（未知环境记录请求值）；MQ / CACHE 记录当时选定的环境 |
| `instanceId` | 实际处理请求的实例/节点；取 `MOCK_INSTANCE_ID`，未设置时回退为 `host:port`；旧数据为空。`GET /api/projects/{id}/logs?instanceId=...` 可过滤，未传保持原有行为 |
| `ruleId` / `ruleName` | 实际命中的规则；未命中或无规则的场景为空 |
| `missReason` | 未命中原因，`matched=false` 时必填 |
| `requestHeaders` | HTTP 请求头（按行）；METHOD/MQ/CACHE 可为空 |
| `requestBody` | 请求体 / 方法参数 / 消息内容 / 缓存写入值，最多 4KB |
| `durationMs` | 该次 Mock 的实际处理耗时（HTTP 含延迟；最小 1ms） |

`matched` 统一语义：**只有真正返回 Mock 结果才为 `true`**。项目不存在、无规则、参数不匹配、转换失败、缓存未命中/过期等一律为 `false` 且带 `missReason`：

- HTTP：`PROJECT_NOT_FOUND`、`NO_RULE`、`HEADERS_MISMATCH`、`QUERY_MISMATCH`、`BODY_MISMATCH`、`BODY_INVALID`、`BODY_TOO_LARGE`、`CONDITIONS_MISMATCH`、`DELAY_INTERRUPTED`
- METHOD：`NO_RULE`、`ARGS_MISMATCH`、`CONVERSION_FAILED`
- MQ：`NO_RULE`、`NO_RULE_MATCH`、`NO_MESSAGE`
- CACHE：`KEY_NOT_FOUND`、`EXPIRED`

安全约定：

- `Authorization`、`Cookie` 等请求头，以及 JSON/表单中 `password`、`token`、`secret`、`apiKey` 等字段统一写成 `***`；登录密码不会进入调用日志。
- 请求体按 UTF-8 截断到 4KB；`multipart/*`、`application/octet-stream`、图片/音视频/压缩包等二进制内容只记录 `[binary omitted: ...]`。
- 日志写入使用独立事务并吞掉异常：日志失败只打后端 `WARN`，不会把正常 Mock 响应变成 500。
- METHOD 未命中上报做节流：同一 `类#方法 + 原因` 每 5 秒最多一条，避免高频透传调用刷爆日志。
- HTTP 请求体按需读取：默认只读 4KB 日志预览；当前环境存在 body 规则时在同一 buffer 上追加读取到 1MB + 1 字节用于匹配与超限判断，不会二次打开输入流；超过 1MB 的 body 规则记录 `BODY_TOO_LARGE`。

日志查询与导出：`GET /api/projects/{id}/logs` 支持 `type`、`matched`、`environment`、`instanceId`、`traceId`、`tradeBatch`、`headerName`、`headerValue`、`ruleId`、`path`、`page`、`size`；`GET /api/projects/{id}/logs/export` 复用筛选、不分页，`text` 或 `csv` 附件，最多 10000 行，响应头 `X-Export-Count` / `X-Export-Truncated`。CSV 带 UTF-8 BOM，不包含请求体，以 `= + - @` 开头的单元格加单引号防公式注入。`GET /api/projects/{id}/logs/{logId}` 查看详情。

### 6.3 请求级幂等（opt-in）

HTTP Mock 支持可选的请求级幂等，**只有显式携带 `Idempotency-Key` 的请求才启用**；不带该头的请求完全走原有路径，响应、日志与性能契约不变。

| 配置项 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `mock.idempotency.ttl-hours` | `MOCK_IDEMPOTENCY_TTL_HOURS` | `24` | claim 与已完成响应的重放有效期 |
| `mock.idempotency.wait-seconds` | `MOCK_IDEMPOTENCY_WAIT_SECONDS` | `5` | 同键请求等待在途执行完成的最长时间，超时返回 `409 IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1` |
| `mock.idempotency.lease-seconds` | `MOCK_IDEMPOTENCY_LEASE_SECONDS` | `90` | 执行租约；进程崩溃后到期可被同键请求接管 |
| `mock.idempotency.heartbeat-seconds` | `MOCK_IDEMPOTENCY_HEARTBEAT_SECONDS` | `30` | 持租约线程的续租间隔 |

- 作用域：`(project_id, environment, idem_key)`，数据库唯一约束 `uq_request_idempotency_scope`；环境取必填的 `X-Mock-Env` 解析结果（缺少该头时请求在入口已被 400 `MISSING_ENV` 拒绝）。键最长 200 字符，包含控制字符时返回 `400 IDEMPOTENCY_KEY_INVALID`。
- 指纹：`method + 相对路径 + 原始 query + Content-Type + 声明 Content-Length + body` 的 SHA-256；同键不同指纹返回 `409 IDEMPOTENCY_KEY_REUSED`。
- 执行与重放：首个请求先落 `request_idempotency` claim 再执行；完成后保存 status/headers/body。重复请求直接重放，响应头带 `X-Mock-Idempotent-Replay: true` 与 `X-Mock-Idempotency-Attempt`。租约过期后同键请求用条件更新原地接管，`attempt` 递增。
- 日志：实际执行只写一条调用日志；重放、冲突、进行中均不写日志。完成标记与调用日志在同一事务提交：日志写失败会回滚完成标记并释放 claim，避免“已记日志但未完成”，也不会出现“已完成但缺日志”。
- 边界：claim 在项目/环境存在且非 production 后建立；只覆盖 `/mock/**` HTTP 入口，METHOD/MQ/CACHE 不适用。规则匹配与 `delayMs` 在事务外执行，等待期间由租约心跳维持 claim，不占用数据库连接；完成后用短事务同时提交完成标记与调用日志。延迟仍占用请求线程，超长等待建议改用异步调度。
- 清理：每日日志清理同时按 `expires_at <= now` 分批删除过期 claim（包含已完成与未完成行）；在途租约与可重放响应的 `expires_at` 始终在将来，不会被删除。审计写入同一条 `log_retention_runs`（新增 TTL、cutoff、删除条数与批次数）。
- 已验证：MySQL 8 与 PostgreSQL 16 各起两个共享同库实例，同键并发只执行一次、接管 `attempt=2`、完成后重复请求无第二次副作用；H2 默认路径 `scripts/verify-all.sh` 28/28；四种运行库（H2 / PostgreSQL 16 / SQLite / MySQL 8）均实测 40000 字符响应与幂等重放完整一致。

### 6.4 日志保留与清理

默认按 90 天保留 `invocation_logs`：

| 配置项 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `mock.logs.retention-days` | `MOCK_LOG_RETENTION_DAYS` | `90` | 只删除 `created_at < now - N 天` 的日志；恰好 N 天整保留到下一次运行 |
| `mock.logs.cleanup.enabled` | `MOCK_LOG_CLEANUP_ENABLED` | `true` | 是否启用每日自动清理；关闭后管理端手动清理仍可用 |
| `mock.logs.cleanup.cron` | `MOCK_LOG_CLEANUP_CRON` | `0 30 3 * * *` | 自动清理时间，默认每天 03:30 |
| `mock.logs.cleanup.batch-size` | `MOCK_LOG_CLEANUP_BATCH_SIZE` | `1000` | 每批最多选择/删除的日志数，每批独立事务 |

清理行为：

- 每批先用 JPQL 选出 `id`，再用 `delete from InvocationLog where id in (:ids)` 删除；不依赖 `DELETE ... LIMIT`，H2 / PostgreSQL / SQLite / MySQL 均可执行同一 JPQL。`invocation_logs(created_at)` 补了索引（旧库由 `SchemaMigrations` 幂等补建）。
- 同一轮清理随后处理 `request_idempotency`：按 `expires_at <= now` 选 id，再带 `expires_at <= cutoff` 条件批量删除，避免误删刚被接管/续期的行；没有可删行即停止。审计字段与日志清理共用一行记录。
- 清理只作用于 `invocation_logs`。规则、项目、规则版本、回收站和 `activity_events` 均不在删除范围；活动流仍是审计数据，只随项目删除。
- 每次执行（含 0 条）写一条 `log_retention_runs` 审计：触发方式、保留天数、批次大小、cutoff、删除条数、批次数、开始/结束时间与失败原因。重复执行幂等：没有过期日志时删除 0 条、0 批。
- 管理端接口（`ADMIN`；本机免登录模式即 `local`）：`GET /api/maintenance/logs/retention` 查看配置与最近 20 次审计，`POST /api/maintenance/logs/cleanup` 立即执行一次。

### 6.5 协作、版本与生效管理（P0-9）

**有效期与语义**

- HTTP / 方法规则支持 `expiresAt`、`permanent`。管理台页面新建 HTTP 规则和方法规则默认“永久”，直接调 API 新建且未传有效期时后端默认 24 小时；均可改为 1 小时 / 1 天 / 7 天 / 永久，编辑默认“保持当前有效期”。MQ 规则同样按环境生效，默认永久，也可显式设置。
- 到期由后台每分钟扫描一次自动停用并写活动流；同时规则匹配前会过滤已过期规则，不存在“过期后最多再服务 60 秒”的窗口。
- 剩余 10 分钟内到期的规则在「生效中的 Mock」和概览上提示续期。
- **HTTP 停用/到期**：命中该路径返回 `404 NO_RULE`，**不会回落真实接口**；恢复默认同样是无规则，不代理。
- **方法停用/到期**：探针放行真实方法；没有规则时同样调用真实方法。
- 删除单条 HTTP/方法/MQ 规则进入回收站保留 30 天；删除与停用都会弹出 5 秒撤销通知。

**身份字段（认证 / 免登录共用）**

- 项目 `owner`、规则 `createdBy`/`updatedBy`、版本与活动流 `actor`、回收站 `deletedBy` 共用同一身份来源，字段结构不因运行模式改变。
- 开启认证时写真实登录用户名；免登录模式写固定本机身份 `local`，界面统一显示“本机用户”，**不写 null**。
- 活动流按操作人筛选时，输入 `local` 或 `本机用户` 等价。

**协作可见性**

- 概览提示“当前环境有 N 条生效 Mock，其中 M 条不是你创建的”；「生效中的 Mock」展示规则名、owner、创建/更新时间、最近命中与剩余有效期。
- 环境应急全停：确认弹窗显示影响条数，执行后逐条停用并写活动流（项目级总闸不提供）。解除全停只恢复最近一次全停停用的规则，已恢复、已删除、已过期或已手动启用的规则不会被改动；批量解除前会再次确认恢复条数。升级前的历史全停记录没有规则明细，「解除全停」会列出候选（仍在停用、最晚改动不晚于全停时间的规则，含停用前已被本人停掉的，需自行取舍），由用户勾选确认后仅恢复勾选项；候选预览每类至多 50 条，弹窗显示「已列 X / 共 Y」并可用 `GET /emergency-restore/candidates` 分页加载其余，已加载行的勾选状态在合并时保持不变；不带确认清单的调用保持旧行为（不恢复任何规则）。
- 调用日志与调试面板展示命中规则 owner；日志详情提供「查看规则」「停用这条规则」「临时开启 1 小时」「申请停用」。停用申请写入活动流。
- 保存时若同环境存在 **他人** 创建的同方法/同 path+method 规则，返回 409 并列出 owner，可选择「查看」或「仍然创建」（`?force=true`）。
- 活动流记录新增、修改、启用/续期、停用、到期、删除、恢复、回滚、停用申请、应急全停、解除全停；可按时间范围、环境、操作人、操作类型、资源类型筛选。列表点击记录在右侧/≤1100 抽屉查看摘要、操作人、时间、资源与关联规则，并可从详情直达对应 HTTP / 方法 / MQ 规则（MQ 同时带 `topicId` 与规则 `id`）；选中事件 `id` 写入 URL，刷新或浏览器回退恢复，Esc / 关闭清除 URL。
- 活动流支持导出审计 CSV（`GET /api/projects/{id}/activity/export`，同样支持筛选与时间范围，最多最近 10000 条）。导出带 UTF-8 BOM、公式注入防护和 `X-Export-Count` / `X-Export-Truncated` 响应头；详情列按行截断到 4000 字符，避免审计包过大。
- 项目可配置 Webhook；规则变更在事务提交后异步 POST `event=rule-change`，失败不影响保存。

**规则模板（项目共享）**

- HTTP / 方法 Mock 的新建或编辑弹窗均可「存为模板」「从模板填充」，也可以通过侧边栏「规则模板」页或 `/templates` 统一管理：新建、搜索、编辑、查看版本、删除，以及一键「新建规则」带入对应编辑器。
- 模板页的应用入口会带上 `templateId` 打开新建表单；应用后仍需确认环境和有效期再保存，不会绕过原有冲突检查。
- 模板保存规则字段（HTTP：路径、方法、匹配条件、响应、优先级；方法：类名、方法名、参数匹配、返回 JSON、优先级），不含环境、有效期与凭据；应用后仍需选择环境并保存。
- 模板为项目级共享，删除项目时一并清理；同名模板返回 409；模板类型创建后不可修改，需要时新建。
- 每次创建、编辑或导入覆盖都会生成不可变版本（摘要、操作人、时间），可在「版本」中回看历史内容。
- 模板包导出/导入（管理员）：`GET /rule-templates/export`、`POST /rule-templates/import/dry-run`、`POST /rule-templates/import/execute`。导入先 dry-run 预览新增/覆盖数量与同名冲突；execute 支持 `merge`（覆盖同名并生成新版本）和 `copy`（同名自动改名「(副本)」）；非法包整包校验失败、不写入任何模板。

**版本与回收站**

- 每次 HTTP/方法/MQ 规则保存生成版本快照（变更摘要、操作人、时间），可对比任意相邻版本并回滚；回滚本身生成新版本。
- 快照与回收站不保存账号、密码等敏感信息；MQ Topic 删除不进入规则回收站。回收站列表展示删除人、保留天数与规则来源（手工 / 注解，注解含 annotationKey 与 agentId）。
- HTTP 规则快照按全字段序列化与恢复：`matchBody` / `responseSequence` / `matchConditions` / `faultInjection` 在删除 → 恢复（含过期规则自动停用路径）后逐字段保持一致，恢复出的规则再次删除也不丢失（`RuleRecycleRestoreTest` 钉住）。
- REST 入口统一在 `/api/projects/{projectId}` 下：`/active-rules`、`/emergency-stop`、`/activity`、`/recycle`、`/rules/{resourceType}/{ruleId}/versions|versions/{versionId}/diff|rollback`。

### 6.6 项目导入导出包（P0-7）

- 项目导入导出包包含 `schemaVersion` / `exportedAt` / `platformVersion` 以及项目、环境、HTTP/方法规则、MQ Topic 与回复规则；不含账号/审计字段、缓存值、MQ 消息与日志；规则通过环境 code 引用。
- 当前导出为 `schemaVersion: 2`，新增 `httpRules[].sourceIps`、`methodRules[].targetIps` / `targetAgentIds`，以及方法规则注解保真字段（`source` / `agentId` / `paramTypes` / `methodSignature` / `returnType` / `annotationState` / `annotationConfirmed` / `annotationValueProvided` / `annotationKey` / `lastReportedAt` / `orphanedAt`）；`schemaVersion: 1` 的旧包仍可导入，IP 定向与注解字段按空值处理并在导入说明中提示；不支持的版本返回 400 `UNSUPPORTED_SCHEMA_VERSION`（当前支持 1–2）。
- HTTP 规则可选字段持续向后兼容（加字段不升 schema）：`faultInjection`、`matchConditions`、`matchBody` 与 `responseSequence`（mode + 每步状态码 / Content-Type / 响应体 / 响应头 / delayMs / weight / 单步 faultInjection）随包导出，导入复用编辑器同一套 `ResponseSequenceSupport.normalize` 校验（步数 ≤20、单步 ≤256KB、总量 ≤1MB、单步故障同规则级取值域等），坏值在 dry-run 里逐条报中文错误而不是悄悄入库；`httpEquals` 的变化比较包含 `responseSequence`，重复导入不误报「无变化」；缺少这些字段的旧包按「无序列 / 各步跟随规则」导入。项目克隆走同一条链路，序列与故障（含单步故障）一并带走（`ResponseSequencePortabilityTest` 钉住往返、旧包、坏值、克隆四类行为）。
- 仅管理员可导出与导入；dry-run 与 execute 的新增/覆盖/跳过数量一致。
- 同名项目合并按「环境 code + 规则 name + method/path（方法规则为类名+方法名+参数匹配）」匹配，二次导入全部跳过；新建副本自动生成 `-2` 后缀并标记 `(副本)`。
- 导入只会新增或覆盖文件内出现的配置，**绝不会删除目标项目中不在文件里的规则、环境或 Topic**；不存在双向同步或镜像语义。
- 默认环境冲突时保留目标项目现有默认环境，并在预览冲突与结果说明中注明；超过 20MB 返回结构化 413 `IMPORT_FILE_TOO_LARGE`，非法 JSON 返回 400。
- 导入导出保留方法规则的注解来源与关联字段（`source` / `agentId` / `paramTypes` / `methodSignature` / `returnType` / `annotationState` / 确认标记 / 上报与孤立时间）；跨项目导入与项目克隆后仍为 `source=ANNOTATION`，不会降级成手工规则。`annotationKey` 含项目/环境 ID 且全局唯一，导入时会按目标项目与环境重新绑定，不沿用源项目 key；旧版 `schemaVersion` 包缺少来源字段时仍按手工规则导入。重载方法按 `paramTypes` 区分匹配与去重。

---

## 7. 流量录制与回放

### 7.1 开启录制的“两把钥匙”

- 探针侧：显式 `recordEnabled=true`（默认 `false`）。关闭时探针零抓取、零上传；平台无法远程开启未 opt-in 的探针。
- 平台侧按环境开关：`PUT /api/projects/{projectId}/recording-settings?environment=<code>`，body `{"enabled":true}`。探针下一次心跳（约 10 秒）生效；平台只能暂停/恢复已 opt-in 的探针。
- 生产环境永远关闭录制。

### 7.2 能录到什么

- 探针记录**成功完成的真实出站调用**（Mock HIT 不改写录制），本地队列上限 `recordMaxEntries`，超限丢最旧；每批 ≤20 条上传 `POST /api/agent/recordings`，失败重排队；shutdown 最多 flush 3 批。
- 平台每批 ≤100 条；默认 `mock.recording.max-body-bytes=262144`（clamp 1KB–1MB）、`mock.recording.max-entries=200`（1–5000）、`mock.recording.retention-seconds=3600`（min 60）；每条 path ≤1024、query ≤2048；超 body 截断标记；二进制/已知二进制类型 skipped。
- 平台响应头保存时删除 `content-length`、`transfer-encoding`、`connection`、`keep-alive`、`content-encoding`、`set-cookie`；每环境超 `maxEntries` 裁最旧；每 5 分钟清理到期录制。

### 7.3 脱敏范围与限制

- 两处脱敏（探针 Redactor + 平台 `RecordingSanitizer`）：敏感头 `authorization`、`proxyauthorization`、`cookie`、`set-cookie`、`x-api-key`、`apikey`、`x-auth-token`、`x-access-token`、`x-csrf-token`、`x-xsrf-token`、`x-amz-security-token` 及任何包含 `token` / `apikey` 的头。
- 结构化 JSON/form/query 中敏感字段（`password`、`passwd`、`pwd`、`secret`、`clientSecret`、`token`、`access_token`、`refresh_token`、`id_token`、`auth_token`、`security_token`、`authorization`、`cookie`、`set_cookie`、`apikey`、`x-api-key`、`credential`/`credentials`、`private_key` 以及后缀 `password`/`secret`/`token`/`apikey`）统一写成 `***`。
- 限制：纯文本 body **不脱敏**；不录制二进制/已知二进制类型响应体；录制只覆盖探针支持的出站客户端；不跨实例共享。

### 7.4 录制 API、生成草稿规则与清理

- `GET /api/projects/{projectId}/recording-settings?environment=<code>` / `PUT ...` 查看/切换环境录制开关。
- `GET /api/projects/{projectId}/recordings?environment=<code>` 返回 `items` + `settings`。
- `DELETE /api/recordings/{recordingId}` 删除单条；`DELETE /api/projects/{projectId}/recordings?environment=<code>` 清空当前环境。
- `POST /api/recordings/{recordingId}/generate-rule?allowDuplicate=false` 生成草稿规则：规则名 `录制 {METHOD} {path}`、`enabled=false`，拷贝响应状态/Content-Type/响应体/响应头/targetHost/环境，不拷贝请求匹配条件；同 method+path+targetHost 重复时返回 hint，UI 确认后传 `allowDuplicate=true`。

### 7.5 录制批量转规则与值级脱敏（R24）

单条 `generate-rule` 之外，批量端点把「真实录制」直接变成可审阅的规则草稿（backlog #1 / R24）。

- 端点：`POST /api/projects/{projectId}/recordings/to-rules/preview`（dry-run，保证零写入）与 `POST /api/projects/{projectId}/recordings/to-rules`（同一事务提交，失败整体回滚）。body `RecordingsToRulesRequest{environmentId, recordingIds?, selector?, conflictStrategy}`。
- 来源二选一：`recordingIds`（勾选模式，≤200 条，Bean Validation 直接拒绝超限）或 `selector{path, method, from, to, limit}`（按条件批量选，命中最新优先）。selector 至少要含一个真实条件才算「提供了 selector」，空对象会得到「需要提供至少一个过滤条件」的可自解释 400；两者并存同样 400。
- 守卫：控制器按 `requireRequestedEnvironment(projectId, environmentId, EDIT)` 校验环境与权限；服务层 preview/commit 都执行 `ProductionGuard.requireMockAllowed(environment, "录制批量转规则")`——生产环境连预检都拒绝（400 含「生产环境禁止」），且零读取规则写入。
- 冲突身份 = `method`（忽略大小写）+ 脱敏泛化后的 `path` + 归一化 `targetHost`（null==null 视为相等）。三种策略：
  - `skip`（默认）：已有同身份规则时不生成也不改动，跳过行报 `EXISTING_RULE`；重跑稳定不新增。
  - `overwrite`（合并）：只替换已有规则的 statusCode/Content-Type/响应体/响应头，名称、匹配条件、优先级、启用状态保持不变；带响应序列或故障注入的复杂规则拒绝覆盖并报 `EXISTING_COMPLEX`。
  - `duplicate`：保留已有规则，在旁再生成一条停用草稿，候选标注 `create-duplicate` 并回指 `existingRuleId`。
- 值级脱敏（`SensitiveValueMasker`，与 §7.3 的入库按名脱敏互补）：占位符 `<REDACTED:kind>`，kind ∈ phone/idcard/card/email/jwt/token/key。手机号、身份证、邮箱按整段/边界正则识别；卡号需通过 Luhn 校验（13–19 位，允许数字间分隔符），不满足的长数字不脱敏；JWT 与 `Bearer`/`Basic` 凭证整体替换。JSON 体递归改写：敏感字段名（`LogSanitizer.isSensitiveName` 口径）→ `<REDACTED:key>`，字符串值与数值节点按模式替换，已是 `***` 或占位符的值幂等跳过；非 JSON 体退化为自由文本模式替换。路径中整段敏感值泛化为单段 `*` 通配（如 `/users/13800138000/orders` → `/users/*/orders`）；响应头过滤掉敏感名、`***` 与值命中敏感模式的头。注意录制定口径：请求/响应头与 body 在**入库时**已按字段名写成 `***`，所以 `key` 类命中多出现在历史数据与值模式补漏上。
- 行语义：跳过原因码 ∈ `NOT_AVAILABLE` / `BATCH_DUPLICATE`（与本批内更新的录制重复，保留最新并回指 `keptRecordingId`）/ `RESPONSE_SKIPPED` / `RESPONSE_BINARY` / `INVALID_PATH` / `EXISTING_RULE` / `EXISTING_COMPLEX` / `CANDIDATE_INVALID`。响应形状 `{environmentId, environmentCode, conflictStrategy, dryRun, stats{requested,scanned,candidates,creates,updates,skipped,maskedKinds}, candidates[], skipped[], warnings[], results[], message}`；`results` 按扫描顺序（最新在前）返回。**预览与跳过行的路径回显均已脱敏，整个响应不含敏感明文**；新规则一律 `enabled=false`、不设过期，需要人工确认后启用。
- 控制台：录制页「批量转规则」进入多选（勾选 ≤200、超限告警、全选当前列表/清除勾选/按条件批量选），向导三步「选择范围与策略 → 预检（不落库）→ 生成结果」；预检页展示扫描/将新建/将覆盖响应/跳过计数与脱敏汇总，无可写入项时「确认生成」禁用；结果页可一键跳规则页逐条检查（`?editRuleId=`）。
- 提交幂等键（R25）：`RecordingsToRulesRequest.idempotencyKey`（可选，1–128 位 `[A-Za-z0-9._:-]`，违规 400）只作用于提交端点；预检忽略该字段、不占用键。首次带键提交在同一事务里写规则 + 落 `to_rules_idempotency` 快照行（项目+环境+键唯一），响应带 `idempotencyKey` 与 `idempotentReplay:false`。同键重跑且请求指纹（环境 id + 冲突策略 + 实际来源：勾选 id 去重排序或 selector 的 path/method/from/to/limit）一致时直接回放快照（`idempotentReplay:true`，`results` 为上次的规则 id，不重复生成——`duplicate` 策略重跑安全，文案「幂等命中」）；同键不同指纹返回 409，不覆盖首次快照。并发同键由唯一约束兜底：失败一方整批回滚后重读快照回放。键按环境隔离，不同键各算各的；不带键保持旧行为。控制台在每次「预检」时生成一个新键，提交失败重试复用同键，重新预检换新键，结果页对回放给出「幂等命中」提示。
- 当轮边界（取舍）：批量转换源只用 MockRecording（InvocationLog 日志无响应体，无法生成可服务规则，弃用）；HAR/mock.config.json 等流量文件导入、录制转方法规则两个切片留 backlog。
- 共享内核（R27）：录制与 HAR 两条入口的转换/脱敏/冲突判定/覆盖合并全部收敛到 `TrafficRuleDraftSupport`（纯计算，不落库），`RecordingsToRulesService` 与 `HarImportService` 各自负责选源、策略与事务。

### 7.6 HAR 流量文件导入（R27）

浏览器 DevTools / 抓包工具导出的 HAR（`log.entries`）可直接变成停用规则草稿，与录制批量转规则共用 `TrafficRuleDraftSupport` 的脱敏、冲突与合并语义。

- 端点：`POST /api/projects/{projectId}/recordings/har/preview`（预检零写入）与 `POST /api/projects/{projectId}/recordings/har/import`（单事务写入）；body `{environmentId, har, conflictStrategy?}`，`har` 为完整 HAR JSON 对象（含 `log.entries` 数组）。
- 校验与上限：`har` 非对象 / 缺 `log` / 缺 `log.entries` 数组 / 空数组各自 400 文案（「HAR 文件格式不合法…」「HAR 里没有可导入的请求记录（log.entries 为空）」）；一次最多 200 条（400「一次最多导入 200 条 HAR 记录（当前 N 条）」）；`conflictStrategy` 只收 `skip`/`overwrite`/`duplicate`（缺省 skip，非法 400）；`ProductionGuard.requireMockAllowed(env, "HAR 导入转规则")`——生产环境预检与提交都 400 且零写入。
- 逐条解析（脏条目只跳过自身，不毁整包）：`INVALID_ENTRY`（非对象 / 缺 `request.url`）、`UNSUPPORTED_URL`（URL 非法或非 http/https，如 wss）、`NO_RESPONSE`（缺响应或 status≤0）、`RESPONSE_SKIPPED`（缺 `response.content`）、`RESPONSE_BINARY`（`content.encoding=base64` 或 mime 命中二进制特征）、`RESPONSE_TOO_LARGE`（响应文本 > 2MB）。跳过项进 `skipped[{entryIndex, reasonCode, reason, ...}]`。
- 去重与转换：HAR 内同 method+原始 path+目标服务按时间顺序保留**最后一条**（其余 `BATCH_DUPLICATE` 带 `keptEntryIndex`）；经共享内核脱敏（值级占位、路径敏感段泛化 `*`、敏感响应头丢弃）后若与本次已生成候选再次撞 identity，再以 `BATCH_DUPLICATE` 跳过只留一条；命中既有规则按 `conflictStrategy`：skip → `EXISTING_RULE`（带 `existingRuleId/Name`）、overwrite 撞带响应序列/故障注入的复杂规则 → `EXISTING_COMPLEX`、overwrite 合并未过校验 → `CANDIDATE_INVALID`、均通过后写入。`targetHost` 取 URL host；规则名口径 `HAR <METHOD> <path>`（超 128 截断）；新规则一律 `enabled=false` 且永久有效（`permanent=true`）。
- 响应：`{source:"har", environmentId, environmentCode, conflictStrategy, dryRun, stats:{requested,scanned,candidates,creates,updates,skipped,maskedKinds}, candidates[{entryIndex,action,name,method,path,statusCode,contentType,responseChars,maskings,existingRuleId?,existingRuleName?}], skipped[], warnings[]}`；提交追加 `results[{action:"created"|"updated",ruleId,name,method,path,enabled,entryIndex,maskings}]` 与 `message`（全跳过时为「没有可写入的 HAR 记录（全部被跳过），已有规则未被改动」）。预览与提交响应均不含敏感明文。
- 控制台：流量录制页新增「导入 HAR」按钮（生产禁用）→ `HarImportDialog.vue` 三步向导：选择 .har 文件或粘贴 JSON（本地即时报 JSON 格式/空条目/超 200 条错误并显示识别条数）→ 冲突策略（同批量转规则）→ 预检（扫描/新建/覆盖/跳过统计、候选与已有规则、跳过原因中文解释、脱敏徽标、泛化警示）→ 确认写入 → 结果页可跳规则页。纯函数与文案在 `frontend/src/utils/harImport.js`。


---

### 7.7 命中追踪：未命中候选提示与请求级追踪解释（R28）

未命中不再「静默 404」：`/mock/**` 未命中（`dispatch` 的 NO_RULE 路径）除了原因码外，还在响应体与响应头里给出最接近的候选与可读提示；同时新增只读追踪端点，按追踪号还原一次请求「命中了哪条 / 为何没命中」。

- 未命中响应体新增字段：`candidates`（按失败条件数升序、同数保持优先级次序取前 3 条，每条 `{ruleId, ruleName, method, path, failedCount, failedConditions[≤3]{type,key?,message,expected?,actual?}, firstFailure?}`）、`candidateTotal`（环境内规则总数）、`fallbackToReal: true`（说明会回退真实服务）、`hint`（中文提示，点名最接近候选与首条失败原因；环境无规则时提示「没有生效规则」）；原有 `matched / missReason / environment / message / project / method / path / traceId` 保持不变。
- 未命中响应头：新增 `X-Mock-Miss-Reason`、`X-Mock-Candidate-Count`（已在 CORS `exposedHeaders` 暴露），与既有 `X-Mock-Result: MISS`、`X-Mock-Trace-Id` 一起让调用方无需读 body 也能判断是否回退。
- 追踪端点：`GET /api/projects/{projectId}/trace/{traceId}`（`RequestTraceController` → `RequestTraceService`）。`traceId` 既接受平台生成的 `X-Mock-Trace-Id`，也接受调用方 `X-Trace-Id`（`clientTraceId`），取该项目最新一条匹配日志；受项目-环境读权限约束（受限账号只能看到可读环境的日志）；空白 400「追踪号不能为空」、超 128 字符 400、查无记录 404「未找到追踪号…」。只读：不重放请求、不写新日志。
- 追踪响应：`{projectId, traceId, requestedTraceId, clientTraceId, logId, type, environment, method, path, query, matched, outcome:"HIT"|"MISS", ruleId, ruleName, ruleOwner, missReason, missReasonLabel, responseSummary, durationMs, createdAt, candidatesTotal, candidates[], scenario?, fallbackToReal, explanation:{outcome, title, detail, nearest[{ruleId,ruleName,method,path,failedCount,firstFailure?,shadowedBy?,shadowedByName?}]}}`。`explanation.title/detail` 是服务端生成的中文结论：命中时点明规则与请求，未命中时给原因码中文解释并点名最接近候选与它差的条件（`nearest` 仅未命中时非空）；`candidates` 为日志 diagnostics 的原样候选清单（含 `matched`、`failedConditions`、`shadowedBy` 等）；`missReasonLabel` 覆盖 `NO_RULE`/`QUERY_MISMATCH`/`HEADERS_MISMATCH`/`MISSING_ENV`/`ENV_NOT_FOUND`/`PRODUCTION_ENVIRONMENT` 等；`MISSING_ENV`/`ENV_NOT_FOUND` 等前置拒绝日志同样可追踪。
- 控制台：调试台未命中卡片展示 `hint`、最接近候选（规则、差几个条件、首条失败原因）与「追踪解释」按钮，命中/未命中工具条也提供「追踪解释」入口；调用日志页头部新增「追踪解释」按钮（自动带入当前追踪号筛选）。`TraceExplainDialog.vue` 支持输入追踪号（空/超 128 前端拦截）、展示结论、请求信息、未命中原因、生效场景、最接近候选、全量候选与逐条失败条件，命中时列出命中规则与责任人；纯函数与文案在 `frontend/src/utils/requestTrace.js`。

### 7.8 npx 一键接入脚手架、框架代理模板与 SDK 升级提示（R29）

面向业务前端项目的「一条命令接入」：`mock-frontend-sdk` 包内新增零依赖 CLI（`bin/cli.mjs`，`package.json` 声明 `bin.mock-frontend-sdk`，版本 1.2.0），并新增公开的版本声明端点与接入页卡片。

- CLI 命令：`npx mock-frontend-sdk init [dir] --project <code> --env <code> [--framework vite|next|webpack] [--route sdk|plugin] [--platform URL] [--paths a,b] [--token T] [--offline] [--force] [--json]`；`npx mock-frontend-sdk check [dir] [--platform URL] [--sdk-version x.y.z] [--offline] [--strict] [--config FILE] [--json]`；另有 `--help` / `--version`。
- `init`：平台可达时按 `GET /api/mock-client/config` 的真实 `paths`+`patterns` 生成 `mock.config.json`（合并去重、剔除根级通配 `/**` 等；只读 token 经 `X-Mock-Client-Token` 透传并写入 `configToken`）；平台不可达或 `enabled=false` 时回退 `--paths`（缺省 `/api/**`），并在输出 `warnings` 中说明；平台 401/403 直接退出码 2 并带 `code/hint`，不落盘任何文件。生成物：`mock.config.json` + 框架模板——Vite `mock.vite.config.mjs`（`--route sdk` 带 `proxyRulePaths:false`，`plugin` 不带）、Next.js `mock.proxy.mjs` + `mock.next.config.mjs`（rewrites 代理 `/mock/:path*` 与 `/api/mock-client/:path*`）、Webpack `mock.webpack.proxy.cjs`（`devServer.proxy` 函数）。已有同名且内容不同的文件默认跳过（`skipped`），加 `--force` 才覆盖（`overwritten`）；内容一致为 `unchanged`。非 Vite 传 `--route plugin` 提示只对 Vite 生效。
- `check`：调用 SDK 自身的 `validateConfig` 校验 `mock.config.json`（非法 JSON / 根级通配 / 缺 `projectCode`/`envCode` 一律退出码 1）；提示 `package.json` 缺 `"type":"module"` 时改 `vite.config.mjs`、`paths` 为空但 `refreshIntervalMs>0`、`configToken` 已写入需忽略提交；从 `node_modules/mock-frontend-sdk/package.json`（向上最多 4 层）或 `--sdk-version` 读取已装版本，与 `GET /api/mock-client/sdk` 的 `latestVersion`/`minimumVersion` 比较给出 `up-to-date`/`outdated`/`unsupported`/`missing`/`unknown`（平台不可达或离线时为 `unknown`，绝不误报最新）；`--strict` 在 `outdated`/`unsupported` 时以退出码 1 结束，适合 CI。
- 平台端点：`GET /api/mock-client/sdk`（`MockClientConfigController.sdk`，`MockClientSdkView`）公开可读（不受 `configToken` 约束，便于接入前判断版本），`Cache-Control: no-store`，返回 `{packageName, latestVersion, minimumVersion, cliCommand, installCommand, upgradeCommand, generatedFiles[], features[{version,title,detail}]}`。`SDK_LATEST_VERSION`/`SDK_MINIMUM_VERSION` 常量与 `mock-frontend-sdk/package.json`、`src/version.js` 的 `SDK_VERSION` 同版本发版（`verify-sdk-scaffold.sh` 交叉校验）。
- 控制台：前端接入页新增「一键接入与 SDK 版本」卡片（`frontend/src/pages/FrontendOnboardView.vue`，纯函数在 `frontend/src/utils/frontendOnboard.js`）——框架切换（Vite / Next.js / Webpack）实时改写 `npx mock-frontend-sdk init` 命令与模板文件名并可复制；展示平台最新/最低支持版本、升级命令与变更说明；输入本地已装版本即时给出「未填写本地版本 / 建议升级 / 低于最低支持版本 / 已是最新」及对应命令；`derive` 逻辑与 SDK `src/sdk-version.js` 同规则。
- 测试与门禁：`MockClientSdkIntegrationTest`（认证 + token 配置下 `/api/mock-client/sdk` 仍 200、字段与 `Cache-Control` 正确，`/api/mock-client/config` 仍 401）；`mock-frontend-sdk/tests/scaffold.test.js` 12 项（路径合并/配置字段/模板内容/semver 与 `classifySdkVersion`/CLI init 离线与在线/鉴权 401/enabled=false/skip-force/check 成败与 `--strict`）；`scripts/verify-sdk-scaffold.sh` 97 项隔离验收（本地平台替身 `scripts/sdk-platform-fixture.mjs` 驱动在线路径、token 透传、401、生产 `enabled=false`、升级提示三态与各类坏配置）；`ui_frontend_onboard_smoke.sh` 的 CDP 断言扩到 34 项（新增卡片、框架切换、版本对比文案）。脚本已登记 `scripts/verify-all.sh`。
- 已知边界：SDK 仍未发布公共 npm（`npx mock-frontend-sdk` 需包可解析，如已 `file:` 安装或内部私服；未安装时可直接 `node <repo>/mock-frontend-sdk/bin/cli.mjs`）；Next/Webpack 模板只代理 `/mock` 与 `/api/mock-client`（业务路径由浏览器 SDK 改写，真实后端代理仍由项目自己维护）；模板文件生成后不自动合并进用户现有构建配置。

### 7.9 规则影响范围：谁在依赖这条规则（R30）

停用 / 修改 / 删除一条 HTTP 规则前，先回答「谁在依赖这条规则」。只读聚合三类依赖，不写日志、不改规则。

- 后端：`HttpRuleImpactService`（`GET /api/projects/{projectId}/http-rules/{ruleId}/impact?hours=24`，`HttpRuleDiagnosticsController` 暴露端点，`hours` 1–168，越界 400「hours 必须在 1 到 168 之间」；规则不存在或跨项目 404「不存在或不属于该项目」）。
  - 场景引用：同环境场景 `MockScenario.itemsJson` 含该 `ruleId` 的条目，标出是否为当前生效场景（`current`、`currentScenario`）。
  - 同接口竞争 / 接管：同环境同 `method + path + targetHost` 的其他规则，按平台真实匹配次序（`priority desc, id asc`）逐条标 `evaluatedBefore`（生效且排在前面的规则才为 true），`nextActive` 取排在其后的第一条生效规则。
  - 近期流量：来自既有 `InvocationLog`（`type=HTTP, matched=true`，按环境隔离），近 N 小时命中次数、故障注入次数、最近命中时间与最近 3 条 trace 证据（`logId/traceId/clientTraceId/createdAt/method/path/query/responseSummary`）；新增仓库查询 `InvocationLogRepository.countHitsForRule`、`recentHitsForRule`。
  - 风险等级（确定性口径）：未生效（停用 / 过期 / 模板）= `NONE`「无流量影响」；生效且近期有命中或被当前生效场景引用 = `HIGH`「影响较高」；生效但只有其他场景引用或存在同接口竞争规则 = `MEDIUM`「有一定影响」；其余生效规则 = `LOW`「影响较低」。
  - 响应：`checkedAt/projectId/ruleId/ruleName/method/path/targetHost/environmentId/environment/enabled/expiresAt/active/riskLevel/riskLabel/summary/traffic{windowHours,hits,faultHits,lastHitAt,recent[]}/scenarios[{id,name,current,description}]/currentScenario/competitors[{ruleId,ruleName,priority,enabled,active,evaluatedBefore,expiresAt}]/nextActive/warnings[]`；`summary` 与 `warnings` 用中文直接说明接管规则或「同接口没有后续生效规则可接管，未命中时回落真实服务（/mock 入口返回 404）」。
- 前端：
  - `frontend/src/api/httpRules.js` 新增 `getHttpRuleImpact(projectId, ruleId, hours)`；纯函数 `frontend/src/utils/ruleImpact.js`（风险徽标映射、标题状态、流量文案、竞争规则关系标注「先于它匹配 / 停用后接管 / 排在后面 / 已停用 / 已过期」、场景引用、最近命中与接管文案）。
  - `frontend/src/components/RuleImpactDialog.vue`：标题「影响范围」，展示规则状态与风险徽标、结论、统计窗口切换（近 1 小时 / 近 24 小时 / 近 7 天，切换后重新拉取）、近期流量与停用后接管说明、需要留意清单、场景引用、同接口其他规则、最近命中证据与只读口径说明。
  - 入口三个：按接口工作台 Case 行的「影响范围」与 Case 侧栏的「影响范围」（`EndpointCasesWorkbench` `open-impact` 事件）、按规则列表行菜单「影响范围」、编辑器「更多」→「影响范围」，三者共用同一弹窗（`HttpRulesView.openImpact`）。
- 测试与门禁：`HttpRuleImpactIntegrationTest`（HIGH/MEDIUM/LOW/NONE 四档、场景引用与过期场景、`evaluatedBefore` 与 `nextActive`、`hours` 回显与 400、未知/跨项目 404、只读校验）；`frontend/src/utils/ruleImpact.test.js` 9 项；`scripts/verify-rule-impact.sh` 68 项隔离验收；`scripts/ui_frontend_rule_impact_smoke.sh` + `scripts/verify-frontend-rule-impact-ui.mjs` 47 项 CDP 断言。脚本均已登记 `scripts/verify-all.sh`。
- 已知边界：只聚合同环境的场景引用与同接口规则（不跨环境推断）；「同接口」按 `method + path + targetHost` 精确相等（不做通配路径重叠推断）；命中次数来自已落库调用日志，关闭日志记录时只能看到场景与竞争规则依赖；影响范围不预判修改响应体后的下游影响。

### 7.10 规则责任人 + 过期提醒（R31）

给每条 HTTP 规则一个「找谁」的责任人，并把快到期 / 刚过期的规则集中提醒，避免规则到期悄悄停止应答后没人知道。

- 规则责任人：`HttpMockRule.owner`（列 `rule_owner`，最长 64 字符，实体直接随规则列表 / 详情返回，空值按全局 Jackson 口径省略）。写入走独立端点 `PUT /api/http-rules/{ruleId}/owner`（body `{"owner":"alice"}`，`HttpRuleOwnerRequest`）→ `HttpRuleService.setOwner`：去首尾空白、空串/null 清除、超过 64 字符 400、未知规则 404、同值重复设置不产生新活动记录；需该环境 EDIT 权限（`projectGuard.requireHttpRule`），生产环境也允许维护（责任人不是 Mock 行为）。责任人属于治理元数据：不进版本快照（`HttpRuleRequest` 无该字段，回滚不会覆盖责任人），只在活动日志留痕（`ACTION_UPDATED`，detail 记 `previousOwner`/`owner`）；普通 `PUT /api/http-rules/{id}` 更新保留责任人；`clone` 复制责任人（副本默认停用）。
- 过期提醒：`GET /api/projects/{projectId}/http-rules/expiry-reminders?environment=dev&days=7`（`HttpRuleExpiryReminderService`，`days` 默认 7、范围 1–90，越界 400「days 必须在 1 到 90 之间」；缺 `environment` 400；环境需 VIEW 权限）。口径与自动停用调度器解耦：`expiresAt` 距今在窗口内的已过期规则（无论是否已被调度器停用，`state=EXPIRED`）与启用中且窗口内即将到期的规则（`state=UPCOMING`）都会列出；停用中且尚未到期的规则、永久规则、过期超过窗口的不列（在规则体检里看）。责任人解析链：规则责任人（`RULE`）→ 环境责任人（`ENVIRONMENT`）→ 项目负责人（`PROJECT`）→ 未指定（`NONE`）。响应 `{checkedAt, projectId, environment, windowDays, summary{total,expired,upcoming,withoutOwner}, byOwner[{owner,ownerSource,total,expired,upcoming,ruleIds[]}], items[{ruleId,ruleName,method,path,environment,environmentName,expiresAt,hoursLeft,state,owner,ownerSource}]}`；`items` 按 `expiresAt` 升序（同刻按 id 升序），`byOwner` 按责任人是否为空、条数降序排列。只读，不写调用日志。
- 前端：
  - `frontend/src/api/httpRules.js` 新增 `setHttpRuleOwner(ruleId, owner)`、`getExpiryReminders(projectId, environment, days)`；纯函数 `frontend/src/utils/ruleOwnership.js`（`normalizeRuleOwner`/`ruleOwnerError`/`ownerSourceLabel`/`reminderOwnerText`/`expiryStateMeta`/`expiryRemainingText`/`reminderSummaryText`/`reminderOwnerGroups`、`EXPIRY_WINDOW_OPTIONS` 1/7/30 天）。
  - 规则编辑器基础信息区新增「责任人（可选）」输入（`data-testid="rule-owner-input"`，maxlength 64，说明留空回退环境 / 项目责任人、改责任人不写版本）；保存时先保存规则本体，再比对 `form.owner` 与接口返回的责任人，有差异时调用 `setHttpRuleOwner`（失败给黄色提示但不回滚规则保存）。规则列表行在责任人非空时显示「责 xxx」徽标。
  - 规则页「规则分析」下拉新增「到期提醒」→ `ExpiryReminderDialog.vue`：窗口切换（1/7/30 天）、汇总（共 N 条 · 已过期 X · 即将到期 Y · 未指定责任人 Z）、按责任人分组、待处理规则列表（规则名、method/path、状态徽标、剩余/已过期时长、到期时间、责任人（来源）、「打开规则」跳编辑器）。
- 测试与门禁：`HttpRuleExpiryReminderIntegrationTest`（责任人裁剪 / 清除 / 幂等 / 超长 / 404 / 更新保留 / 克隆继承；默认 7 天、1 天、30 天窗口；过期规则、停用规则、永久规则、环境与项目责任人回退、参数与 404 边界）；`frontend/src/utils/ruleOwnership.test.js` 9 项；`scripts/verify-rule-owner-expiry.sh` 62 项隔离验收；`scripts/ui_frontend_expiry_reminder_smoke.sh` + `scripts/verify-frontend-expiry-reminder-ui.mjs` 29 项 CDP 断言。脚本已登记 `scripts/verify-all.sh`。
- 已知边界：责任人只覆盖 HTTP 规则（方法 / MQ 规则未加）；项目导出导入与回收站恢复按 `HttpRuleRequest` 快照流转，不含责任人（恢复后需重填或等回退到环境责任人）；提醒只按到期时间触发，不做站内推送 / 邮件通知（需主动打开「到期提醒」或调用接口）；环境责任人目前等于环境创建人，没有单独编辑入口。

### 7.11 mock.config.json 校验导入向导（R32）

接入者手里常已有一份从别处拷来的 `mock.config.json`，或从旧项目带过来改了项目/环境编码；此前页面只能生成，不能判断「我这份能不能用、和平台当前下发对得上吗」。本轮在「前端接入」页加一个只读校验与对齐向导：不写平台任何数据，纯前端校验 + 复用现有 `GET /api/mock-client/config` 做对齐。

- 校验口径对齐 SDK（`mock-frontend-sdk/src/config.js` 的 `normalizeConfig` + `validateConfig`），差别是 SDK 遇到第一个错误就抛，向导一次把全部问题列出来。三级口径：`error` 阻塞（SDK 会拒绝启动，或会静默产生与意图相反的行为，例如 `enabled:"false"` 会被 SDK 当成 `true`、`paths` 缺 `projectCode`/`envCode`、根级通配 `*`/`**`/`{var}`、启用状态下 `paths` 为空且 `refreshIntervalMs<=0`、非法 `caseName`/`cases` 值、`paths` 不是数组）；`warn` 提醒（未知字段、配置里带 `configToken`、`devGuards=false`、`forwardSensitiveHeaders=true`、`waitForPlatform=false`、`readyTimeoutMs` 被截到 10000、`refreshIntervalMs` 非正、非布尔开关、坏 `platformBase`/`allowedOrigins`、空白或重复的 Case 键、空值 Case 覆盖、`fallbackOn404=false` 走 `info`）；`info` 说明（补前导斜杠、去重、首尾空白裁剪等规范化结果，以及 `enabled=false` 的「本地不拦截」）。
- 与平台对齐（`diffMockConfig`）：用校验后的规范化配置与平台答案比对 —— 作用域一致（项目 / 环境编码是否与本页当前选中一致）、平台是否开启（`enabled=false` 时提示生产环境 / 未下发原因，本地写 `enabled=true` 也没用）、平台 `paths + patterns` 合并后的每条路径是否被配置的 `paths` 覆盖（支持通配：`/api/pay/**`、`/api/*/orders`、`/api/{tenant}/pay`）。未覆盖的平台路径在 `refreshIntervalMs>0` 时是 `warn`（启动瞬间可能漏拦，答案到达后刷新），在 `refreshIntervalMs<=0` 时升级为 `error`（刷新已关闭，这些接口永远不会被 mock 拦截）；配置里多出来、平台当前没有对应规则的路径记为 `info`（请求会被拦但平台回 MISS，靠 `fallbackOn404` 回退）。对齐结论 `aligned` / `attention` / `blocked` 与校验结论合成一个徽标：`校验通过` / `可导入，有提醒` / `与平台不一致` / `校验未通过` / `不是合法配置` / `待校验`。作用域或平台答案变化（切项目 / 切环境 / 重新拉平台答案）时对齐结果自动重算，无需重新点校验。
- 前端：`frontend/src/utils/mockConfigImport.js`（`validateMockConfigText`、`diffMockConfig`、`configPathCovers`、`isRootCatchAll`、`importSummary`、`formatNormalizedConfig`）；`FrontendOnboardView.vue` 新卡片 `data-testid="config-import-card"`：粘贴文本域（`config-import-text`）、选择文件（`config-import-file`，`accept=".json,application/json"`，读取文本后走同一校验）、「填入本页生成的配置」（`config-import-sample`）、「校验并对齐」（`config-import-validate`）、「清空」（`config-import-clear`）；结果区为汇总徽标与一句话、问题清单（`config-import-issue`，按 `data-level` 着色并显示错误码）、与平台对齐行（`config-import-diff-row`，`data-key` 为规则码）、未被覆盖 / 多出的路径芯片、规范化后的配置预览（`config-import-normalized`，与 SDK 实际读取的值一致）与复制。所有处理只在浏览器内完成，不上传 token、不修改平台数据。
- 不做后端校验端点的取舍：校验规则已经以 SDK 为唯一事实来源，后端再写一份 Java 版只会产生双份口径漂移；对齐所需的数据全部来自既有的 `/api/mock-client/config`。本轮的 API 门禁因此改为锁住该端点与向导对齐逻辑之间的契约（字面量 / 通配分流、停用与生产不下发、未知目标同一文案、规则增删改停实时反映）。
- 测试与门禁：`frontend/src/utils/mockConfigImport.test.js` 13 项（三级问题、`enabled` 非布尔、路径数组类型、Case 规范化、对齐与阻塞分级、通配覆盖）；`scripts/verify-config-import.sh` 40 项隔离验收；`scripts/ui_frontend_config_import_smoke.sh` + `scripts/verify-frontend-config-import-ui.mjs` CDP 断言（初始态、样例行对齐、非法 JSON、多错误清单、缺路径阻塞、通配覆盖、文件选择规范化、复制反馈、清空重置、`enabled=false` 说明）。脚本均已登记 `scripts/verify-all.sh`。
- 已知边界：向导校验与对齐不替代 `npx mock-frontend-sdk check` 的在线自检；配置里的 `configToken` 只做风险提醒，不会向平台验证 token 是否有效；路径覆盖只做模式语义比较（`**` 前缀通吃、`*` 与 `{var}` 单段），不做规则优先级、方法、条件匹配的推断；对齐比较以本页当前环境对应的平台答案为准，若配置写的是另一个环境会先报作用域不一致，切换到那个环境后再看覆盖结论。

### 7.12 重复规则检测（R33）

同接口下多条规则并存是常态（兜底 + Case + 条件分流），但「两条规则条件一模一样」「一条宽规则把后面更严的规则全遮住」「复制规则后忘了改响应」在列表里看不出来，只会表现为「配了但永远不命中」。本轮在规则体检（只按 method+path+targetHost 标 DUPLICATE）之外，增加逐对判定的重复 / 遮蔽 / 同响应检测。

- 后端：`GET /api/projects/{projectId}/http-rules/duplicates?environment=<code>`（`HttpRuleDuplicateService`，只读，需环境 VIEW 权限；缺 `environment` 400、未知环境 404）。只分析当前环境「启用且未过期」的规则，按 `method + path + targetHost` 分组，组内按真实匹配优先级 `priority desc, id asc` 排序后逐对比较（`winner` 为排在前面的规则）：
  - `IDENTICAL`：匹配条件签名完全相同（见下）——`winner` 总是先命中，`target` 永远不会被选中。
  - `SHADOWED`：条件签名不同，但 `winner` 没有任何请求体 / 字段条件 / 条件表达式 / 来源 IP 约束，其请求头与查询参数约束是 `target` 的子集，且至少多一条约束在 `target` 上（即 `target` 更严）——满足 `target` 的请求必然先被 `winner` 匹配。
  - `SAME_RESPONSE`：前两种之外，两条规则的响应签名完全相同（状态码、Content-Type、响应体 JSON 树、响应头、延迟、故障注入、响应序列），提醒确认是否漏改响应（`level=info`，其余两类为 `warn`；`SAME_RESPONSE` 不与 `IDENTICAL`/`SHADOWED` 重复报）。
  - 条件签名：请求头名小写比较、查询参数名区分大小写、值去首尾空白；`bodyMatchType=JSON` 的请求体与 `matchBody`/`matchConditions` JSON 按字段排序后比较；`bodyMatchType` 为空视为 `NONE`；`matchHeaders`/`matchQuery` 非法 JSON 按空处理。响应体同样是 JSON 树比较（字段顺序不同视为相同）。响应签名额外包含 `faultInjection` 与 `responseSequence` 的规范化树。
  - 响应：`{checkedAt, projectId, environment, summary{rules,active,inactive,groups,identical,shadowed,sameResponse,findings,clean}, groups[{method,path,targetHost,ruleCount,rules[ruleBrief],findings[{type,level,winner{ruleId,ruleName,priority,enabled,owner,expiresAt,conditionSummary,responseBrief},target{...},reason,suggestion}]}]}`；`groups` 按 `method|path|targetHost` 字典序，组内 `rules` 同时按优先级列出；没有问题的分组不返回。
- 前端：`frontend/src/api/httpRules.js` 新增 `getDuplicateRules(projectId, environment)`；纯函数 `frontend/src/utils/duplicateRules.js`（类型元数据、级别文案、分组标题、汇总徽标与一句话、发现标题、按类型计数）；`frontend/src/components/DuplicateRulesDialog.vue` 弹窗（`data-testid`：`duplicate-state/duplicate-summary/duplicate-clean/duplicate-groups/duplicate-group/duplicate-group-title/duplicate-finding/duplicate-finding-type/duplicate-finding-headline/duplicate-finding-winner/duplicate-finding-target/duplicate-finding-reason/duplicate-finding-suggestion/duplicate-open-winner/duplicate-open-target/duplicate-refresh/duplicate-error`）。入口：规则页「规则分析」→「重复规则检测」（`HttpRulesView.openDuplicates`）；每条发现展示先命中 / 更宽规则与被遮蔽 / 副本的名称、优先级、条件摘要、响应摘要与「打开规则」按钮（复用 `openDiagnosticRule` 带规则进编辑器）。
- 测试与门禁：`HttpRuleDuplicateIntegrationTest`（13 条规则覆盖三类问题、大小写与 JSON 字段顺序不敏感、停用不参与、环境隔离、400/404、只读）；`frontend/src/utils/duplicateRules.test.js` 5 项；`scripts/verify-duplicate-rules.sh` 50 项隔离验收；`scripts/ui_frontend_duplicate_rules_smoke.sh` + `scripts/verify-frontend-duplicate-rules-ui.mjs` 25 项 CDP 断言。脚本均已登记 `scripts/verify-all.sh`。
- 已知边界：只做保守的「约束子集」推断——不解析 `matchConditions`/`matchBody` 的算子（正则、大小比较等）与区间重叠，不判断通配路径重叠（`/api/**` 与 `/api/pay` 分属不同分组），也不计算「同一接口多条规则」的优先级冲突（交给规则体检与冲突提示）；`targetHost` 精确（忽略大小写）分组；条件相同但其中一条为响应序列时仍按 `IDENTICAL` 报告（先命中者吃掉全部请求，结论不变）；仅分析当前环境，不跨环境推断。

### 7.13 示例项目（R34）

新接入的人面对空平台要自己编规则、猜模板语法、凑场景；本轮提供「示例项目」一键生成器，点一下得到一个能直接演示的「电商下单链路」项目，并把动态模板、多 Case、通配、路径变量、延迟与场景一次展示全。

- 后端：`POST /api/projects/sample`（`SampleProjectService`，`@Transactional`，本机 / 登录用户同 `POST /api/projects` 权限）。项目编码取 `sample-shop`，已存在时依次尝试 `sample-shop-2`…（不改动已有项目，每次调用都新建）。在项目默认环境（`default`）创建 9 条 HTTP 规则：
  1. `POST /api/auth/login`「登录成功」优先级 10，响应体带 `{{random.uuid}}` 与 `{{now}}` 模板；
  2. `GET /api/products`「商品列表」优先级 5；
  3. `POST /api/orders`「创建订单」优先级 10，响应带 `ORD-{{seq}}` 递增序号；
  4. `GET /api/orders/{orderId}`「查询订单」优先级 10，演示路径变量；
  5. `POST /api/pay`「支付成功（Case success）」优先级 10，`matchHeaders {"X-Mock-Case":"success"}`；
  6. `POST /api/pay`「支付失败（Case declined）」优先级 9，`matchHeaders {"X-Mock-Case":"declined"}`；
  7. `POST /api/pay`「支付默认兜底」优先级 1，无额外条件；
  8. `GET /api/recommend/**`「推荐位（通配）」优先级 5；
  9. `GET /api/coupons`「优惠券（延迟 300ms）」优先级 5，`delayMs=300`。
  另建 1 个未启用场景「下单支付成功」（成员为 Case success 规则，变量 `orderId=ORD-1001`）。规则用 `ObjectNode → HttpRuleRequest` 构造并经 `HttpRuleService.create(projectId, request, true, "示例项目：…")` 落库，活动日志逐条记录。刻意保证规则分析「重复规则检测」结果为 `clean=true`（支付三条：两个 Case 头值不同、兜底优先级更低不遮蔽）。返回 `{project, environment{id,code,name}, counts{rules:9,caseRules:2,scenarios:1}, rules[{ruleId,name,method,path,priority,highlight}], scenario{id,name,active,ruleId}, entry{mockBase:"/mock/sample-shop",envHeader:"X-Mock-Env: default",caseHeader:"X-Mock-Case: success"}, nextSteps[5]}`，201。
- 前端：`frontend/src/api/projects.js` 新增 `createSampleProject(config)`；`ProjectsView.vue` 页头新增「创建示例项目」按钮（`data-testid="create-sample-project"`，带 loading 防重复点击，悬停提示说明将生成 9 条规则与 1 个场景）。点击后调用接口 → `refreshProjects()` → `store.selectProject(project.id)` → 成功提示「示例项目「…」已创建：9 条规则、1 个场景」→ 跳转 `/`（自动落到示例项目默认环境概览）；失败用 `describeApiError` 提示。
- 测试与门禁：`SampleProjectIntegrationTest`（创建返回结构、9 条规则内容与支付优先级 10/9/1、场景成员、动态模板与多 Case 与通配 / 延迟真实 `/mock` 命中、重复规则检测 clean、二次创建新编码且旧项目不变）；`scripts/verify-sample-project.sh` 45 项隔离验收；`scripts/ui_frontend_sample_project_smoke.sh` + `scripts/verify-frontend-sample-project-ui.mjs` 13 项 CDP 断言。脚本均已登记 `scripts/verify-all.sh`。
- 已知边界：示例项目只生成 HTTP 规则 + 1 个场景，不包含方法级 / MQ 规则、录制、缓存或探针；场景默认不启用（避免一进项目就改变 `/api/pay` 默认响应）；规则统一 `statusCode=200`、`contentType=application/json`，未演示故障注入 / 响应序列 / 条件算子（这些在文档与模板页有示例）；示例项目只是普通项目，可改可删可导出。

### 7.14 契约漂移主动提示（R35）

契约同步只在上传那一刻发现漂移；之后规则被手改、被删、文档换了版本，没人再上传文档就永远不知道已经漂了。本轮给契约同步加「快照 + 主动复查」：每次同步成功都保存最近一份 OpenAPI/Swagger 原文，之后随时一键比对「快照契约 vs 当前环境规则」。

- 后端：新实体 `OpenApiContractSnapshot`（一个项目 + 环境保留最新一份，`uk_contract_snapshot_target` 唯一约束；存原始文档、checksum、来源文件名、操作数、同步人与时间）。`OpenApiContractSyncService.sync` 事务内成功后调用 `OpenApiContractDriftService.saveSnapshot` 落快照——同步失败不会保存，快照始终对应最近一次成功同步。新端点 `GET /api/projects/{projectId}/http-rules/contract/status?environment=<code>`（`OpenApiContractDriftService.status`，只读，环境 VIEW 权限；缺 `environment` 400、未知环境 404）：用 `OpenApiImportService.preview` 同口径解析快照并分类——`missing`（契约有、当前环境没有规则能覆盖）、`drift`（同身份规则存在但响应内容与契约不一致，带 `ruleId` 可直接打开）、`ok`（一致）、`unsupported`（文档里平台无法模拟的操作）；文档外启用规则用与同步一致的 `methodMatches + pathCovers` 口径另算（限 50 条）。返回 `{hasSnapshot, snapshot{uploadedAt,uploadedBy,sourceName,checksum,operationCount}, summary{contractOperations,missing,drift,ok,unsupported,extra,clean}, missing[], drift[], extra[], checkedAt}`；无快照环境返回 `hasSnapshot=false` 与引导文案，不报错。
- 前端：`frontend/src/api/httpRules.js` 新增 `getContractDriftStatus`；`frontend/src/components/ContractDriftDialog.vue`（`data-testid`：`drift-state/drift-summary/drift-refresh/drift-error/drift-empty/drift-snapshot/drift-missing/drift-missing-row/drift-drift/drift-drift-row/drift-extra/drift-extra-row/drift-open-rule/drift-open-extra/drift-clean`）。入口：规则页「规则分析」→「契约漂移检查」（`analyze-contract-drift`）；徽标 `契约一致` / `发现漂移：缺失 N · 不一致 N · 文档外 N` / `暂无契约快照`，每行可「打开规则」复用 `openDiagnosticRule` 进编辑器。
- 测试与门禁：`ContractDriftIntegrationTest`（无快照引导、同步后 clean、改响应 / 删规则 / 加文档外后三类各 1、400/404、只读）；`scripts/verify-contract-drift.sh` 33 项隔离验收（multipart 同步 + status 全分支）；`scripts/ui_frontend_contract_drift_smoke.sh` + `scripts/verify-frontend-contract-drift-ui.mjs` 14 项 CDP 断言。脚本均已登记 `scripts/verify-all.sh`。
- 已知边界：漂移只覆盖「文档里有的操作」的覆盖与响应内容，不做方法级规则、条件匹配或故障注入的比对；快照每个项目 + 环境只保留最新一份（重新同步即替换），不存历史；`extra` 只统计启用中的规则（停用 / 过期不算漂移）；生产环境沿用契约同步的生产门禁。

### 7.15 自监控端点（R36）

此前的健康检查只有 `/api/health`（项目数）与 `/api/ready`（启动就绪），运维轮询看不到「数据库读得到吗、最近有没有流量、版本库多大、回收站堆积多少」。本轮补一个结构化自检端点。

- 后端：`GET /api/self-check`（`SelfMonitorService` + `SelfCheckController`，免登录——已加入 `SecurityConfig` 放行名单，与 `/api/health`、`/api/ready` 同级；只读）。四项检查独立容错，单项抛错时该项标记 `status=fail` 并带 `error` 文案，整体状态从 `UP` 降级为 `DEGRADED`，不会让端点本身 500：
  - `database`：projects / environments / httpRules 计数；
  - `invocationLog`：总数、`lastHour`（最近 60 分钟条数，新派生查询 `countByCreatedAtAfter`）、`lastHourUnmatched`（最近 60 分钟未命中条数 `countByCreatedAtAfterAndMatchedFalse`）；
  - `ruleVersions`：版本快照总数；
  - `recycleBin`：回收站条数。
  返回 `{status, service, checkedAt, checks{...}}`。未命中计数同时是「无命中候选提示」的运维视角补充：`lastHourUnmatched` 持续偏高说明规则覆盖跟不上真实流量。
- 测试与门禁：`SelfCheckIntegrationTest`（结构、UP、真实 /mock 命中 + 未命中后 `lastHour` ≥ +2 且 `lastHourUnmatched` ≥ +1）；`scripts/verify-self-monitor.sh` 13 项隔离验收（免登录 200、四项检查 ok、基线 → 流量 → 计数增长）。脚本已登记 `scripts/verify-all.sh`。
- 已知边界：不探测 mock-frontend-sdk 与 mock-agent（各自健康由各自部署保证）；不做历史趋势存储（趋势看 Overview 的 hit-trend）；建议运维侧按 30–60s 轮询并在连续 2 次 `DEGRADED` 时告警。

### 7.16 备份恢复演练（R37）

导出 / 导入功能早已存在（P0-7 的 `verify-import-export.sh` 锁功能正确性），但「真出事时能不能恢复」没有演练过：存档放哪、校验和怎么算、恢复到哪、恢复后怎么证明数据没丢。本轮提供一个可直接对线上实例跑的演练脚本。

- 演练脚本：`scripts/backup-restore-drill.sh`（对运行实例只读）——
  1. 管理员登录源实例（`AUTH_DISABLED=1` 可跳过，隔离演练用）；`GET /api/projects` 列出全部项目；
  2. 逐个 `GET /api/projects/{id}/export` 存档到 `backups/mock-drill-<时间戳>/<项目编码>.json`，生成 `SHA256SUMS` 校验和文件（可异地保存）；
  3. 校验每份存档：JSON 可解析、含项目编码、统计 `project.environments` / `project.httpRules` 数量并打印；
  4. 起一个**隔离的一次性恢复实例**（随机端口 + 临时 file db），对每份存档 `POST /api/import/dry-run` 预览 + `POST /api/import/execute?mode=copy` 真实导入；
  5. 一致性核对：对比源实例与恢复实例每个项目的规则数，全部一致才算通过；全程不写源实例。
- 门禁包装：`scripts/verify-backup-restore-drill.sh`——自己起隔离源实例（auth 关闭）、种 2 个示例项目（各 9 条规则 + 1 个场景），再以上述 drill 对它演练，保证门禁不依赖常驻 8081。已登记 `scripts/verify-all.sh`（`logs/verify-backup-restore-drill.log`）。
- 已知边界：演练只核对规则数（环境 / 场景 / 活动日志等不做逐字段比对——字段级 round-trip 已由 `verify-import-export.sh` 锁定）；`mode=copy` 在恢复实例上生成新编码（源项目编码被占时会带后缀），不影响核对；存档目录 `backups/` 由演练创建，是否纳入 git 与异地备份策略由部署方决定（默认已被 .gitignore 排除时请自行保留）。

### 7.17 动态占位符一键插入（R39）

响应模板占位符（`random.uuid` / `random.int:a:b` / `now` / `seq` / `request.*`）早已支持且编辑器里有速查文案，但文案是纯文本，写的时候仍要靠手敲。本轮在创建 / 编辑向导第 2 步（配返回）的速查文案下加一排可点击 chips：`{{random.uuid}}`、`{{random.int:1:100}}`、`{{now}}`、`{{seq}}`、`{{request.method}}`、`{{request.path}}`、`{{request.header.X-Demo}}`、`{{request.body}}`，点击插入到响应体光标位置（无光标时追加到末尾），`mousedown.prevent` 保证输入框焦点不丢失。

- 前端：`HttpRulesView.vue` 新增 `TOKEN_CHIPS` 常量与 `insertToken(token)`（读取 textarea `selectionStart/End` 插入，`nextTick` 后恢复焦点与光标）；`data-testid`：`token-chips` / `token-chip`（`data-token` 标明占位符）。
- 门禁：`scripts/ui_frontend_template_tokens_smoke.sh` + `scripts/verify-frontend-template-tokens-ui.mjs` 4 项 CDP 断言——新建规则向导走第 1 步（填路径 `.path-input input`）→ 点「配返回」进入第 2 步 → 速查文案覆盖随机 / 时间 / 序号 / 请求上下文 → chips 共 8 个 → 点 `{{random.uuid}}` 与 `{{seq}}` 后响应体包含 `{{random.uuid}}{{seq}}`。已登记 `scripts/verify-all.sh`。
- 无后端改动：渲染语义不变，`ResponseTemplateRenderer` 的占位符解析与「未知占位符保持字面量」行为不受影响。

### 7.18 录制转方法级规则（R40）

R24 留下的 backlog 切片：一条探针录制（HTTP 出站流量）可以直接变成一条 JVM 方法级规则草稿，让目标 Java 方法直接返回录制到的响应，而不必等真实出站调用发出。类名/方法名/参数匹配由用户在向导里指定（录制只有 HTTP 语义，平台无法推断调用点），响应体取自录制（入库时已脱敏）。

- 端点：`POST /api/projects/{projectId}/recordings/{recordingId}/method-rule/preview`（预检零写入）与 `POST /api/projects/{projectId}/recordings/{recordingId}/method-rule`（单事务提交）。body `RecordingToMethodRuleRequest{environmentId, className, methodName, argMatchType(NONE|EQUALS|CONTAINS|REGEX), argMatchValue?, paramTypes?, priority?, idempotencyKey?}`。
- 守卫：控制器 `requireRequestedEnvironment(EDIT)` + `recordingService.require`（不存在 404）；服务层 `ProductionGuard.requireMockAllowed`（生产环境预检与提交都 400）；录制必须属于项目 + 请求环境（否则 400「不属于」）；录制无响应体（responseSkipped 或空）400「没有可用响应体」；响应体不是合法 JSON 400（方法规则要求 returnJson 为合法 JSON）。
- 生成语义：走 `MethodRuleService.createImported`，`source=RECORDING`（新增常量，`applyOrigin` 放行）、`enabled=false`、`validationStatus=UNVERIFIED`、`annotationConfirmed=true`、`agentId` 取录制的来源探针；冲突语义沿用方法规则既有口径（同环境同 class#method 同 paramTypes 且创建者不同 → 409）。预检返回 `draft{...}` 与 `conflict{conflict, existingRuleId, existingRuleName}`（按 class#method+argMatchType+argMatchValue 匹配，大小写不敏感）。
- 幂等键（R25 同语义）：`idempotencyKey`（1–128 位 `[A-Za-z0-9._:-]`）只作用于提交端点，复用 `to_rules_idempotency` 存储；首次提交同事务落快照；同键同指纹（kind=method-rule + project/env/recording/class/method/argMatch/paramTypes/priority）回放 `idempotentReplay:true`；同键不同指纹 409；并发同键由唯一约束兜底。
- 控制台：流量录制页详情新增「转方法规则」按钮（无响应体或生产环境禁用）→ `RecordingMethodRuleDialog.vue` 三步向导（类名/方法名/参数匹配/参数类型/优先级 → 预检展示草稿与冲突提示、响应体预览 → 提交成功后关闭弹窗并跳转方法规则页 `?editRuleId=`）。
- 门禁：`scripts/verify-recording-method-rule.sh` 35 项（预检零写入、守卫四类 400/404、提交生成、幂等回放/指纹 409/非法键 400、生产拒绝零写入、规则内容核对）；`scripts/ui_frontend_recording_method_rule_smoke.sh` + `scripts/verify-frontend-recording-method-rule-ui.mjs` 26 项 CDP（选中录制 → 填类名/方法名 → 预检 → 生成跳转方法规则页 → API 复核 source/returnJson/归属 → 无响应体与生产环境按钮禁用）。集成测试 `RecordingToMethodRuleIntegrationTest` 6 组。均已登记 `scripts/verify-all.sh`。
- 已知边界：一条录制只转一条方法规则（批量场景用 R24 的 HTTP 批量转规则）；录制响应体是 HTTP 语义的 JSON，与 JVM 方法返回值是否同构由使用者判断，规则默认停用等待人工确认。

### 7.19 GraphQL mock 支持（R41）

GraphQL 请求（POST `/graphql`，body `{query, operationName?, variables?}`，或 GET `?operationName=&query=`）不需要独立端点：新条件源 `GRAPHQL_OPERATION` 让任意 HTTP 规则按「GraphQL 操作名」选规则，复用既有的方法/路径/优先级/兜底/诊断全套语义。

- 操作名解析（`MatchConditionMatcher.graphqlOperation`）：POST 走体 JSON（`operationName` 字段优先，其次解析 `query` 文本里的 `query|mutation|subscription 名称`）；GET 走查询参数（`operationName` 参数优先，其次 `query` 参数文本）。匿名操作（`query { ... }` / `{ ... }`）解析为空串；两者都不是（非 JSON 体、无 query）返回 null 即「不是 GraphQL 请求」。
- 条件语义：`equals/notEquals/contains/regex` 作用于解析出的操作名（大小写不敏感）；`exists` = 是 GraphQL 请求（含匿名）；`notExists` = 非 GraphQL 请求时命中、是 GraphQL 时失败。字段名不参与比较（`normalizeField` 对该来源返回 null）。
- 匹配接线（`HttpMockService`）：条件集含 `GRAPHQL_OPERATION` 时仍解析请求体但**不**要求 JSON（`needsGraphql` 与 `needsBody` 分开），body 为 null 时由解析器回退查询参数——GET GraphQL 只带参数即可命中；BODY 条件的严格 JSON 要求不变。未命中诊断（trace/候选解释）同样传入 body，失败消息给出解析出的操作名（如「GraphQL 操作名「CancelOrder」不满足 equals 条件」）。
- 控制台：规则向导第 1 步「条件匹配（逐项填）」来源下拉新增「GraphQL 操作」；选中后字段输入框被「操作名自动解析」替代，落库条件 `field=null`。
- 门禁：`GraphqlMockIntegrationTest` 6 组（POST 字段优先/query 文本、匿名 equals ""、GET 参数两种、notEquals/contains/regex、非 GraphQL notExists、诊断含操作名且不回落、normalize 校验）；`scripts/verify-graphql-mock.sh` 25 项隔离验收（含未知来源保存 400）；`scripts/ui_frontend_graphql_condition_smoke.sh` + `scripts/verify-frontend-graphql-condition-ui.mjs` 20 项 CDP（条件源下拉、自动解析、保存落库 field=null、GET operationName/query 文本与 POST 孪生规则真实命中）。均已登记 `scripts/verify-all.sh`。
- 已知边界：`subscription` 操作名可被解析与匹配，但平台返回的是一次性 HTTP 响应（无事件流）；多操作文档请求须带 `operationName`，否则按 query 文本里第一个命名操作匹配。

### 7.20 SSE 流式 mock（R42）

规则的 Content-Type 配成 `text/event-stream` 即成为 SSE 流式应答：渲染前的响应体按「空行分隔」切成事件帧模板，平台逐帧渲染（`{{seq}}` / `{{now}}` / 场景变量每帧重新取值）、逐帧 `flush`，真实分块推给调用方，最后一帧发出后由服务端收尾（不保活）。

- 配置（走规则的自定义响应头，`ResponseHeaderPolicy` 对这对头显式放行——其余 `X-Mock-*` 仍归平台独占）：`X-Mock-Sse-Count` 总事件数（缺省 = 体里的帧数，上限 1000，帧模板循环取模复用）；`X-Mock-Sse-Interval` 事件间隔毫秒（缺省 200，上限 5000）。生效值作为证据头回显（`X-Mock-Sse-Count` / `X-Mock-Sse-Interval`），无配置时也能看到实际值。
- 帧格式：块内已有 `data:` / `event:` / `id:` / `retry:` / `:` 前缀的原样保留；裸块整块包成 `data: <行>` 帧并保证帧尾空行。`delayMs` / 响应序列 / 场景变量 / 抽取在进入流之前照常生效。
- 优先级与降级：故障注入优先于流（命中断连走 R21 既有路径）；无真实 servlet 通道的调用方（探针内部转发 `handle(projectCode, request)` 两参形态）退化为单帧折叠应答并回显 `X-Mock-Sse-Folded: true`。流式期间客户端断开按已发出帧数记账，不抛 500。
- 日志：调用日志 responseSummary 记「200 SSE 流：N/总数 个事件，间隔 X ms，流式耗时 Y ms，首帧：…」；`X-Mock-Trace-Id` 写在流上。
- 门禁：`SseMockIntegrationTest` 4 组（count 循环取模 + interval 计时 + data: 包装 + seq 逐帧递增、默认块数/间隔与已有字段不重包、非 SSE 不进流、无 servlet 折叠）；`scripts/verify-sse-mock.sh` 19 项隔离验收（curl -N 真读流，帧数 / 回显头 / 帧间递增 / 耗时下限 / 非 SSE / 404）。已登记 `scripts/verify-all.sh`。本轮无 UI 改动（向导原本即可配 text/event-stream 与自定义响应头）。
- 已知边界：平台在最后一帧后关闭连接，不实现无限保活流；HTTP/1.1 分块语义由容器处理；`subscription` 类 GraphQL 订阅建议用本能力循环帧替代。

### 7.21 WebSocket mock 支持（R43）

WebSocket 端点挂在独立路径族 `/mock-ws/**` 上，不新增 Maven 依赖：`spring-boot-starter-web` 已带 `tomcat-embed-websocket`，由 `WebSocketMockConfig` 在容器就绪后从 `ServletContext` 取 `ServerContainer` 动态注册端点（容器默认 8KB 文本缓冲在注册时调到 128KB，让 64KB 上限由 mock 自己判定并返回明确原因）。

- 连接方式：`ws://host:8081/mock-ws/{projectCode}/{env}?path=/room/1`。WS 握手带不了自定义头，环境编码走 URL 段（与 `/mock` 的 `X-Mock-Env` 对应）；mock 路径走 `path` 查询参数（WS 的 `@ServerEndpoint` 路径模板不支持跨斜杠段）。
- 打开守卫：按项目编码找项目 → 找环境 → 拒绝生产环境；任一不满足由服务端以关闭码 1003 关闭并在原因码给出 `MOCK_PROJECT_NOT_FOUND` / `MOCK_ENV_NOT_FOUND` / `PRODUCTION_ENVIRONMENT`。
- 消息语义：每条文本消息找「METHOD 为 ANY 或 GET + 路径匹配（通配支持与 HTTP 规则同口径）、启用且未过期、优先级序」的规则。命中则把规则响应体当消息模板渲染并回发（`{{request.body}}` 是收到的消息原文、`{{request.path}}` 是 path 参数（已补前导斜杠）、`{{request.method}}` 固定为 `WS`），写调用日志 `type=WS`、`matched=true`、`httpMethod=WS`、`requestPath=path`、`responseSummary=WS 回复：「…」`；未命中则原样回显（echo）并记 `missReason=NO_RULE`。POST 等其它方法规则不在 WS 生效（避免误消费 HTTP 规则）。
- 边界：单条文本消息 UTF-8 超过 64KB → 以 1009 关闭、原因 `MOCK_MESSAGE_TOO_LARGE`，且无回复；二进制消息原样回显不做模板；没有场景变量 / 延迟 / 序列等 HTTP 专属能力（一条消息一次回复，无服务端主动推送）；生产环境的连接在打开阶段就被拒绝，不会处理任何消息。
- 门禁：`WebSocketMockIntegrationTest` 3 组（RANDOM_PORT + JDK HttpClient WebSocket：模板命中与未命中回显、通配子路径、未知项目/未知环境/生产环境关闭）；`scripts/verify-websocket-mock.sh` + `scripts/ws-probe.mjs` 26 项隔离验收（Node 22 内建 WebSocket 客户端：echo、连续两条消息独立渲染、`{{request.method}}/{{request.path}}/{{request.body}}` 上下文、通配 `/room/**`、POST 规则不生效、未知项目/环境/生产关闭码 1003 与原因码、7 万字节消息 1009 无回复、调用日志命中/未命中字段核对）。已登记 `scripts/verify-all.sh`。
- 已知边界：本轮无控制台改动（规则本来就能配 ANY/GET 与 text/plain 响应体）；gRPC 见 7.22。

### 7.22 gRPC mock 支持（R44）

gRPC 走独立端口（默认 9091），**默认关闭**（`mock.grpc.enabled=false`）：启用时在启动参数里加 `--mock.grpc.enabled=true --mock.grpc.port=9091`（或同名环境变量 `MOCK_GRPC_ENABLED` / `MOCK_GRPC_PORT`，或写进外部配置）。它不引入 proto 编译：用自建的字节编组（`byte[]` 原样进出）unary handler，把 HTTP 规则表里路径形如 `/pkg.Service/Method` 的规则注册成对应的 gRPC 方法。

- 依赖与兼容：`grpc-netty` + `grpc-stub` 1.65.1（Spring Boot 3.3.5 管理的 netty 4.1.114，Java 21 实测可跑；此前 m2 里的 grpc 1.21.0 与 netty 4.1.114 的 `Http2Headers` 不兼容已弃用）。
- 规则映射：路径 `/pkg.Service/Method`（服务名必须含至少一个点号，避免把 `/api/search` 这类普通两段 HTTP 规则误注册为 gRPC）；方法 `POST` 或 `ANY`（GET 等其它方法不服务 gRPC）；按「启用 + 未过期 + 优先级降序 + id 升序」取第一条。规则创建/更新/删除后服务/方法集合一变就重建 gRPC 服务端（后台每秒比对签名，急用可 `POST /api/grpc-mock/refresh`）；响应体/开关/优先级改动不用重建，每次调用实时查库。
- 调用方元数据：gRPC metadata `x-mock-project`（必填，项目编码）与 `x-mock-env`（缺省 `default`）。守卫状态码：缺项目头 `INVALID_ARGUMENT(3) MOCK_GRPC_PROJECT_REQUIRED`；未知项目/环境 `NOT_FOUND(5) MOCK_PROJECT_NOT_FOUND`/`MOCK_ENV_NOT_FOUND`；生产环境 `PERMISSION_DENIED(7) PRODUCTION_ENVIRONMENT`；未注册或未命中规则 `UNIMPLEMENTED(12) MOCK_GRPC_NO_RULE /pkg.Service/Method`。
- 响应体：`responseBody` 原样按 UTF-8 作为回答消息字节；前缀 `base64:` 时解码为原始二进制（protobuf 等二进制载荷）；空串 = 零字节消息；非法 base64 返回 `INTERNAL(13) MOCK_GRPC_BAD_BASE64`。错误响应：规则响应头 `grpc-status`（非 0 数字）与 `grpc-message`（可选，缺省 `MOCK_GRPC_ERROR`）直接作为 gRPC 错误状态返回。
- 日志：命中/未命中的 unary 调用都写调用日志 `type=GRPC`、`httpMethod=GRPC`、`requestPath=/pkg.Service/Method`、`target=GRPC /pkg.Service/Method`；命中记 `responseSummary=gRPC 回复 N 字节（规则 X）` 或 `gRPC 错误 status=N（规则 X）`，未命中记 `missReason=NO_RULE`。
- 运维端点：`GET /api/grpc-mock/status`（enabled/running/port/configuredPort/services[{service,methods}]/serviceCount/methodCount）、`POST /api/grpc-mock/refresh`（立即比对并重建）。
- 门禁：`GrpcMockIntegrationTest` 6 组（RANDOM_PORT + grpc 客户端：文本/base64 响应、grpc-status 错误、优先级/方法过滤/精确路径、停用/坏 base64/未注册、项目/环境/生产守卫、删除后刷新）；`scripts/verify-grpc-mock.sh` + `scripts/grpc-probe.mjs`（Node 内建 http2 客户端，无额外依赖）46 项隔离验收。已登记 `scripts/verify-all.sh`。
- 已知边界：只支持 unary（不支持 stream-stream / server-streaming / client-streaming）；规则按路径精确匹配、不做通配；不解析 proto 描述符，响应字节由使用者自行编码（文本或 base64）；gRPC 服务端端口对所有项目共享，项目/环境靠 metadata 区分；规则内容里的场景变量 / 延迟 / 故障注入 / 响应序列等 HTTP 专属能力暂未接到 gRPC 通道；本轮无控制台改动（规则照常在 HTTP 规则页建，路径写 `/pkg.Service/Method`）。

## 8. 测试、构建与验收

### 8.1 构建验证

```bash
cd /path/to/mock-platform
~/tools/apache-maven-3.9.11/bin/mvn -B -s ~/tools/maven-settings-aliyun.xml package -DskipTests
cd frontend && npm ci && npm test && npm run build
```

### 8.2 四类 Mock 验收

先启动后端，然后：

```bash
cd /path/to/mock-platform
./scripts/verify-all.sh
```

脚本会先读取 `/api/auth/me`：本机免登录模式（`mode=local`）直接以 `local` 身份运行，认证模式则用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` 登录。两种模式覆盖同样的 28 项后端检查，并在末尾运行前端 `npm test`（Vitest）：

- 健康检查、DEMO 项目存在；
- HTTP：创建规则、`createdBy`（`local` 或登录用户）、更新后 `updatedBy`、状态码、响应体、延迟、`X-Mock-Rule-Id`、请求头+Query 匹配、缺失请求头 404、未命中提示；
- 缓存：SET/GET、TTL 到期、删除、删除后未命中；
- MQ：Topic/规则创建、自动回复、消费、未命中不回复、消息记录持久化；
- Java Agent：实例方法 Mock、静态方法 Mock、`RESULT: PASS`；
- 调用日志包含 HTTP/METHOD/MQ/CACHE 四类。

脚本会自动删除本次创建的 HTTP 规则、MQ Topic，不影响已有数据。

> 认证模式下若使用临时口令，必须先改密。若脚本提示 `mustChangePassword=true`，请先在 UI 完成改密，或使用独立临时实例并设置 `MOCK_SKIP_PASSWORD_CHANGE=true`。所有脚本都支持 `BASE_URL` 与 `MOCK_ADMIN_*` / `MOCK_USER_*` 覆盖。

### 8.3 安全与认证验收

```bash
MOCK_ADMIN_USER=admin MOCK_ADMIN_PASSWORD='change-me' \
MOCK_USER_USER=user1 MOCK_USER_PASSWORD=user1pass \
MOCK_SKIP_PASSWORD_CHANGE=true \
./start.sh

./scripts/verify-security.sh
```

`MOCK_SKIP_PASSWORD_CHANGE=true` 仅用于临时验收实例；正常实例请先改密，不要保留该开关。检查项：

- 未登录访问 `/api/projects` → 401；
- 匿名访问 `/swagger-ui/index.html` 被拒，H2 控制台不可用；
- 错误密码 → 401，正确登录 → 200，会话 `/api/auth/me` 可用且 `mode=authenticated`；
- 第二账号无法读取/修改他人项目的规则、统计（403/404）；
- `createdBy` / `updatedBy` 记录真实操作人（项目、规则）；
- 探针接入：无 Token 请求（心跳、规则拉取、注解、命中）均 200；按 `environment` 正确落数据；未知环境 404；请求里残留 `X-Agent-Token` 不会改变归属；
- `/mock/**` 不再要求 `X-Mock-Token`；必填的 `X-Mock-Env` 决定环境，缺少 400 `MISSING_ENV`、未知环境 404；
- 非法 Origin 的 CORS 预检被拒，`http://localhost:5173` 被允许；
- 后端只监听 `127.0.0.1`，不监听 `*`。

本机免登录与认证门禁：

```bash
./scripts/verify-local-noauth.sh
```

脚本使用 8095-8098 独立端口和临时 H2，不触碰 8081。覆盖：`mode=local` / `username=local` / `displayName=本机用户`；新建项目/规则的 `owner`、`createdBy`、`updatedBy` 均为 `local`；任意项目均可读取；伪造 `Host: evil.example` 或携带 `X-Forwarded-For` → 403 `LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED`；跨站 `Origin` POST → 403 `CSRF_ORIGIN_REJECTED`；`/api/auth/login` 与改密接口返回 400 `AUTH_DISABLED`；非 loopback 无账号启动失败、`MOCK_AUTH_ENABLED=true` 无密码时临时口令 + 强制改密、配置密码必须登录且不强制改密；`/api/**` 与 `/mock/**` 响应不会附带 `JSESSIONID`，多值 `Set-Cookie` 不被污染。

历史账号与认证开关：

```bash
./scripts/verify-auth-mode-policy.sh
```

脚本使用独立临时端口（默认 18091）与临时 H2，验证：配置密码后账号落库 → 停止后不带任何认证配置重启同一库，实例回到 `local`、`/api/auth/login` 返回 400 `AUTH_DISABLED`、数据仍可读写；再加 `MOCK_AUTH_ENABLED=true` 重启，历史账号仍可登录；非 loopback 且无认证配置时启动仍被拒绝。历史账号不会被删除或重置。

旧库升级：

```bash
./scripts/verify-legacy-upgrade.sh
```

脚本使用独立临时端口（默认 18086）与临时 H2：先正常建库并写入种子数据，停库后删掉 `mock_http_rules` / `mock_method_rules` / `mq_rules` / `cache_entries` 的 `environment_id` 列，模拟“有数据但缺列”的旧库；再次启动后校验四列被重新添加、行数不变、全部回填到默认环境并收紧为 `NOT NULL`。常驻 8081/5173 不受影响。

`verify-all.sh`、`verify-environments.sh`、`verify-http-completeness.sh`、`verify-observability.sh` 会读取 `/api/auth/me` 自动选择身份，两种模式均可直接运行；`verify-security.sh` 与 `verify-import-export.sh` 依赖多用户边界，只适用于认证实例。

### 8.4 日志与排障验收

```bash
./scripts/verify-observability.sh
```

脚本只依赖 `bash` + `curl`，JSON 断言优先用 `jq`，没有 `jq` 时自动改用 `python3`；不使用 GNU `date`，可直接在 macOS 运行。覆盖：

- HTTP：命中时 `ruleId`/`ruleName`/耗时（含 delay）、请求头与请求体脱敏；未命中 `NO_RULE`；请求头不匹配 `HEADERS_MISMATCH`；
- METHOD：探针命中上报 `ruleId`/`ruleName`/耗时；`getUser("999")` 产生 `ARGS_MISMATCH`；临时规则返回不可反序列化的 JSON 时记录 `CONVERSION_FAILED` 且仍回退真实方法；
- MQ：有规则自动回复时记录 `ruleId`/耗时；无规则命中记录 `NO_RULE_MATCH`；消费记录耗时；
- CACHE：SET/GET 耗时非 0；缺失 `KEY_NOT_FOUND`、过期 `EXPIRED`；
- Logs API 的 `type`、`matched` 过滤与新字段返回；日志中不出现 `Authorization`、`password` 明文。

调用日志实例筛选 UI 冒烟：

```bash
mvn -DskipTests package
cd frontend && npm ci && npm run build && cd ..
UI_SHOT_DIR=/tmp/instance-filter-shots ./scripts/ui_instance_filter_smoke.sh
```

脚本用随机回环端口启动临时 H2 后端，先以 `ui-node-a` 写入 2 条未命中日志，再以 `ui-node-b` 重启同一库写入 1 条；随后用 `vite preview` 提供 `frontend/dist`，通过独立 Chrome profile 和 CDP 断言：初始 3 条、按实例分别筛出 2/1 条、未知实例空态、清空恢复 3 条、详情展示 `ui-node-b`。不触碰 5173/8081/8000/8765，结束后删除临时库、日志和浏览器 profile。没有 Chrome/Chromium 或 CDP 启动失败时打印 `SKIP` 并退出 0，便于接入 best-effort CI；可用 `UI_EXPECT_BROWSER_VERSION`、`UI_REQUIRE_BROWSER=1`、`UI_CDP_START_ATTEMPTS=3`、`UI_CDP_START_TIMEOUT_SECONDS=30`、`UI_CDP_RETRY_DELAY_SECONDS=2` 收紧失败条件。

### 8.5 密码与敏感信息加固验收

```bash
./scripts/verify-hardening.sh
```

脚本在 `127.0.0.1:8083` 启动独立 H2 临时实例（不影响 8081），覆盖：首次登录 `mustChangePassword=true`；改密前 `/api/projects` 返回 403 `PASSWORD_CHANGE_REQUIRED`，`/api/auth/me` 可用；弱密码、默认密码 `admin123`、错误的旧密码均返回 400；改密成功后旧密码 401、新密码 200 且不再要求改密；项目/环境响应中不出现任何 Token 字段或完整敏感值；密码不出现在调用日志或后端日志文件。

Token 相关验收（已移除）：Token 功能已整体移除，`verify-environment-tokens.sh` 已删除；无 Token 接入改由 `verify-security.sh`、`verify-agent-status.sh`、`verify-environments.sh` 等脚本覆盖。

### 8.6 HTTP 完整性验收

```bash
BASE_URL=http://127.0.0.1:8083 ./scripts/verify-http-completeness.sh
```

脚本需要一个已完成首次改密的账号；临时验收实例可用 `MOCK_SKIP_PASSWORD_CHANGE=true` 启动。脚本覆盖：

- 同 POST path / 同 priority 下，EXACT 不同 body 分别命中；通用规则 + body 规则同优先级时 body 规则优先；
- CONTAINS、JSON 子集（嵌套对象允许额外字段、数组长度/下标、类型一致）命中与不命中；
- 非法 JSON 规则保存 400；请求非法 JSON 记录 `BODY_INVALID`；body 不匹配 `BODY_MISMATCH`；超过 1MB `BODY_TOO_LARGE`；
- 命中响应真实返回 `Location`、两条 `Set-Cookie`、`X-Custom`；`Content-Length` 等 hop-by-hop 头保存返回 400；
- `responseHeaders` 中的 `X-Mock-Rule-Id` 被忽略，平台值不被覆盖；`Content-Type` 以顶层字段为准；
- 404 响应不带规则响应头；日志含命中 `ruleId` 与未命中 `missReason`。

### 8.7 探针状态与规则校验验收

```bash
./scripts/verify-agent-status.sh
```

脚本自动在 `127.0.0.1:8083` 启动独立 H2 临时实例（`MOCK_SKIP_PASSWORD_CHANGE=true`，`mock.agent.offline-after-seconds=4`），启动长驻 demo 探针，结束后清理，不影响 8081。覆盖：

- 启动前 `GET /api/projects/{id}/agents` 为空（从未上报）；启动后在线、PID 与 JVM 一致、hostname/version、`loadedRules` 与 `instrumentedClasses` 正确；
- 心跳无 Token：正常 200；未知 `projectCode` → 404；未知 `environment` → 404；
- 种子规则 → `VALID/LOADED`；错误类名 → `CLASS_NOT_FOUND`；错误方法名 → `METHOD_NOT_FOUND`；`EQUALS [1,2]` 打到单参数方法 → `ARG_TYPE_MISMATCH`；
- 修改规则立即返回 `UNVERIFIED` 且清空旧结果，下一个心跳恢复 `VALID/LOADED`；
- 停止探针后按 TTL 变为离线，`offlineReason=HEARTBEAT_TIMEOUT`，最后心跳时间与规则状态仍保留。

### 8.8 环境隔离验收

```bash
BASE_URL=http://127.0.0.1:8085 ./scripts/verify-environments.sh
```

脚本针对隔离实例执行 64 项检查（默认不指向常驻 8081），覆盖：项目创建后自动且仅有一个默认环境；环境编码重复 400；未指定环境的新规则归属默认环境；`X-Mock-Env` 只认编码；dev/prod 严格隔离，prod 无规则时不会命中 dev 规则；未带 `X-Mock-Env` 返回 400 `MISSING_ENV`，不回落默认环境；未知环境 404 + `matched=false` + `missReason=ENV_NOT_FOUND`；跨项目 `environmentId` 被拒绝；环境改名后编码与规则引用不变；默认切换、默认环境删除 409、被引用环境删除 409 且带数量、无引用环境可删；方法规则/`/api/agent/rules` 按环境过滤，未知环境 404；心跳记录环境；日志按环境筛选并记录 `ENV_NOT_FOUND`；统计带环境且 MQ 保持项目级；所有 HTTP / 方法规则 `environmentId` 非空。

MQ / 缓存环境隔离：

```bash
BASE_URL=http://127.0.0.1:8085 ./scripts/verify-mq-cache-environments.sh
```

脚本执行 67 项检查（默认不指向常驻 8081），覆盖：MQ 规则省略 `environmentId` 归属默认环境、同名规则可在默认/dev 并存；规则列表不带环境返回全部、带环境只返回该环境，未知环境 404，非本项目 `environmentId` 400；投递只匹配目标环境规则（同名规则按环境返回不同回复），未知环境 404，默认环境不会命中 dev 规则；缓存同名 key 在默认/dev 保存不同值，读取、列表、删除、清空均按环境作用，未知环境 404，清空 dev 不影响默认环境；统计 `cacheEntries` 随环境计数，`mqTopics` 保持项目级；被 MQ 规则或缓存 key 引用的环境删除返回 409 并带数量；导出 MQ 规则携带环境 code；旧导出包（无 `environment` 字段）可导入并归入默认环境；包内未知环境整包 400 不落库；存量数据迁移：启动时把 `environment_id` 为空的 MQ 规则/缓存 key 回填到默认环境并恢复非空约束。

### 8.9 导入导出验收（P0-7）

```bash
BASE_URL=http://127.0.0.1:8084 ./scripts/verify-import-export.sh
```

脚本要求在隔离的**认证模式**实例运行（`MOCK_ADMIN_PASSWORD` + `MOCK_SKIP_PASSWORD_CHANGE=true`，并设置 `MOCK_USER_USER=user1 MOCK_USER_PASSWORD=user1pass` 以验证管理员限制）。本机免登录模式缺少第二用户与权限边界，脚本会直接退出并提示。覆盖 96 项检查：导出字段与排除项（不含账号/审计字段、缓存值、MQ 消息与日志；规则通过环境 code 引用）；当前导出 `schemaVersion: 2`，新增 `sourceIps`、`targetIps` / `targetAgentIds`，`schemaVersion: 1` 旧包仍可导入；仅管理员可导出与导入，普通用户 403；缺失/不支持 `schemaVersion` 返回 400 `UNSUPPORTED_SCHEMA_VERSION`（支持 1–2），任一字段非法整包 400 返回明细且不落库；dry-run 与 execute 数量一致；同名项目合并按「环境 code + 规则 name + method/path」匹配，二次导入全部跳过，新建副本自动生成 `-2` 后缀并标记 `(副本)`；导入只新增/覆盖不删除目标项目不在文件里的配置；合并/导入后立即可用，接入方无需更换任何 Token；默认环境冲突保留目标项目现有默认环境并注明；超过 20MB 返回结构化 413 `IMPORT_FILE_TOO_LARGE`，非法 JSON 返回 400。

### 8.10 `@Mock` 注解自动发现验收

```bash
# 默认启动隔离后端（8086，临时 H2）并跑 API 验收
./scripts/verify-annotation-mock.sh

# 同时构建/预览前端、启动无头 Chrome，验证 1280x800 下的草稿确认流程
RUN_UI_SMOKE=1 ./scripts/verify-annotation-mock.sh
```

脚本不读取 `BASE_URL`，始终使用临时实例，覆盖 101 项检查：探针启动扫描 7 个注解方法生成 7 条 `source=ANNOTATION` 草稿（全部 `enabled=false`、`UNVERIFIED`、`ACTIVE`，带稳定 `agentId` 与 `annotationKey`）；占位值按返回类型生成，注解提供的 JSON 原样保留并标记 `annotationValueProvided=true`；上报/规则 JSON 不含源码或方法体；`GET /api/agent/rules` 不返回禁用草稿；未确认启用、确认但仍用占位值均返回 400，编辑并确认后启用成功，探针下一次刷新即命中；重载方法按 `paramTypes` 只 mock 被确认的 `overloaded(int)`；类级注解只命中已确认方法；重启幂等（`created=0`、`refreshed=7`、规则数不变、已确认返回值不被覆盖）；第二个探针上报同批规则合并、不重复建行；手工规则同 `class#method` 标记 `CONFLICT`、不新建重复行、不覆盖手工返回值；`environment=dev` 扫描只落在 dev；无 Token 上报 200、未知项目 404、空注解列表 400；真实编译“删除一个 `@Mock`”的类并重启探针后规则变 `ORPHANED` 且禁止启用，恢复注解后回到 `ACTIVE` 并清空 `orphanedAt`；可选 UI 冒烟在 1280x800 下打开 `classLevelNumber` 草稿，验证 6 个只读字段、草稿警告、占位值确认拦截、填写 `42` 后确认启用并观察业务 JVM 输出 `classNumber=42`。

### 8.11 其他验收脚本与速查命令

`scripts/` 中还有：

- `verify-active-source.sh`：生效规则来源/权限相关验收。
- `verify-emergency-restore.sh`：应急全停与解除恢复验收。
- `verify-p09-collaboration.sh`：协作/版本/生效管理验收。
- `verify-recycle-restore.sh`：回收站恢复验收。
- `verify-log-replay.sh`：日志重放常备门禁（隔离临时后端）——HTTP 实时重放、故障重放措辞、MQ 重发、METHOD dry-run、批量混合与上限校验。
- `ui_frontend_trend_smoke.sh` + `verify-frontend-trend-ui.mjs`：趋势弹窗五档窗口（1 小时/6 小时/24 小时/7 天/30 天）CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP）。
- `verify-hit-trend-windows.sh`：命中趋势多档窗口隔离门禁（随机端口 + 临时 file db，H2 CLI 跨真实重启把两条命中回填到 -2d/-8d）——小时档长窗、`granularity=day` 的 UTC 自然日折叠、桶和恒等于 totals、7d/30d 窗口边缘、下钻过滤与非法参数 400。
- `verify-method-rule-evaluate.sh`：方法规则「试推演」端点隔离门禁（随机端口 + 临时 file db）——`POST /api/projects/{id}/method-rules/evaluate` 命中字段与行形状（与日志重放行同构）、停用/参数不符候选按优先级给失败原因、NO_RULE 时保持朴素回答、按环境隔离 + 未知环境 404、越界参数 400、全程零日志、改规则状态后答案跟随。
- `ui_frontend_method_evaluate_smoke.sh` + `verify-frontend-method-evaluate-ui.mjs`：方法规则页试推演入口 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP）——「更多」菜单入口、按规则预填参数/环境、命中与暂不命中答案渲染、候选原因、跑完仍零日志。
- `verify-cache-replay-alternative.sh`：CACHE 日志替代验证路径隔离门禁（随机端口 + 临时 file db）——`POST /logs/replay` 的 CACHE 分支：get 记录按当前环境真实重读（留下 1 条新日志、回显 key/原始记录→现在/当前值/到期）、TTL 到点回答 `EXPIRED`、缺失键回答 `KEY_NOT_FOUND`、set/delete/flush 拒绝但带 key 现状（存在性/值摘要/到期）与下一步、旧格式目标给 `CACHE_UNKNOWN_TARGET`、环境转生产后 get 单独拒绝 `CACHE_PRODUCTION` 且不写日志、批量混排保持行序且只有 get 行产生日志。
- `ui_frontend_cache_replay_smoke.sh` + `verify-frontend-cache-replay-ui.mjs`：CACHE 替代验证 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP）——get 行按钮「重放读取」重读后列表日志 +1、结果行渲染「原始记录 → 现在」、深链跳缓存工作台且地址栏带 `?key=` 并预填搜索框、set 行「为何不能重放」拒绝行带「缓存当前状态」且零写入。
- `ui_frontend_overview_trend_smoke.sh` + `verify-frontend-overview-trend-ui.mjs`：概览页趋势改走 hit-trend 端点的 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP）——种下命中 3 + reset 故障 1 + 未命中 2 后，Overview 图例数字与 hour 档端点 totals 逐项相等（含「其中故障注入」图例）、24h/7d 两档渲染 24/7 根柱、「近 1 小时命中率」卡等于分钟档 4/6≈67%、tooltip 带「含 N 次被故障注入」、旧「基于最近 N 次调用」文案消失、新流量刷新后图上 +1。
- `verify-contract-sync.sh`：OpenAPI 契约差异一键同步的 API 隔离门禁（随机端口 + 临时 file db）——v1 补齐缺失 created=2 且新规则真实命中 /mock、重跑幂等、v2 漂移未勾选时进 pendingReview（旧响应仍在服务）勾选后 updated=1 指回同一规则、文档外规则只停用不删除且再同步不重复停用、三勾全空/残缺文档/生产环境/跨项目环境各自 400。
- `ui_frontend_contract_sync_smoke.sh` + `verify-frontend-contract-sync-ui.mjs`：覆盖率弹窗「一键同步契约差异」CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP）——深链规则页 hover 打开「规则分析」下拉、弹窗注入文档分析后动作区计数与端点报告一致、默认只开补缺失、纯补缺失不弹确认直接同步且 alert 数字正确、同步后自动重算缺失归零、新规则真实可命中、勾「停用文档外规则」必须二次确认、确认后文档外规则停用但仍在列表、三勾全空前端直接拦截。
- `verify-scenarios.sh`：场景化 Case 组合与变量/抽取的 API 隔离门禁（随机端口 + 临时 file db，R23 后 87 项）——兜底规则不能当成员/空场景/同接口两个 Case/同环境重名/非法变量名/对象值变量各自 400、跨接口建场景 201 且场景变量保存回读、列表行同步标注生效中、启用前显式命中占位符保持字面、启用后无头请求真实按场景应答并回显 `X-Mock-Case`、变量渲染进 Body（未知变量留字面）且回显头带场景 id 与变量名清单、场景没选到的接口也按场景选 Case、显式头永远优先且只豁免注入不豁免变量、其他环境不受影响、config 下发 scenario 成员指回规则并带变量、生产环境连停用态新规则都拒绝且 dev 场景不能在生产启用（停用允许）、停用场景后 config 不再带 scenario 且不再回显场景头、成员被停用后命中回落兜底而非 404、删除场景回到兜底、跨项目隔离；R23 追加：坏抽取路径/坏变量名/同成员重名/单成员超 10 条各自 400、抽取配置随场景持久化回读、启用前抽取完全不生效、来源步回显 `X-Mock-Scenario-Extract: orderId=ok,sku=ok`、消费步动态值覆盖同名静态值且裸点号可读、断裂路径 `fail:not-found` 与非 JSON `fail:not-json` 均保留旧值、config 下发当前生效值、日志 diagnostics 记 extractions/extractedNames、重新启用即清空、抽取场景可正常删除。
- `ui_frontend_scenario_flow_smoke.sh` + `verify-frontend-scenario-flow-ui.mjs`：场景步骤编排与成员条件 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R26，42 项）——新建场景勾选两接口后编排区默认自由且循环禁用、切「按步骤顺序」出现步骤列表并按勾选顺序 1→2、下移/上移改写步骤顺序、勾循环可点、给 /api/sc 填条件 tier=vip、保存后卡片标注「顺序编排 · 循环」「条件 1 个」与条件徽标；启用后条件不满足回显 1/2:condition-false 并回落兜底、未轮到第 2 步回显 2/2:waiting；编辑回填编排/循环/条件不变，补变量 tier=vip 保存后真实命中 fast→quick→循环回 fast（1/2:injected、2/2:injected、1/2:injected）。
- `ui_frontend_scenarios_smoke.sh` + `verify-frontend-scenarios-ui.mjs`：「场景切换」页 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R23 后 49 项）——导航入口与 scoped 直达路由、空态引导与「显式头优先」说明文案、编辑器纯兜底接口不进候选、空名提交被拦、勾选两个接口默认各选首个可切换 Case、变量区可添加 orderId 行、按 ruleId 定位来源步行添加「抽取 orderNo ← data.orderNo」、创建后卡片未生效且标注「变量 1 个 / 抽取 1 个字段」、启用即出现横幅且芯片展示接口→Case、无头请求真实命中 fast 且变量渲染进 Body、回显头为场景 id + 变量名清单并入抽取变量 + `X-Mock-Scenario-Extract: orderNo=ok`、后续步 /api/pay 渲染前一步抽取值 EX-9527（R23 主路径端到端）、显式未知 Case 照旧回落未被场景劫持、编辑回填不报失效且带回变量行与抽取行、停用后回到兜底、API 停用成员后横幅可见「已停用」且命中兜底非 404、删除清空生效引用、生产页提示「生产环境不允许启用场景」。
- `verify-scenario-flow.sh`：场景步骤编排 API 隔离门禁（随机端口 + 临时 file db，R26，82 项）——非法编排/循环组合/坏条件变量名/坏算子/缺比较值/exists 带值各自 400、默认编排规范化 free/false、有序场景回读成员顺序、未轮到 waiting 回落兜底、按序 injected、重复 passed、跳过 waiting、最后一步后循环回第 1 步、显式头优先且不推进游标、日志 diagnostics `scenario.step` 的 outcome/index/expected/loop 与注入成员 injectedCase、停用再启用与编辑保存清空游标、不循环走完 done、成员条件 equals/notExists 门控与 condition-false 头、条件读取前一步抽取动态值驱动第 2 步注入。
- `verify-recordings-to-rules.sh`：录制批量转规则的 API 隔离门禁（随机端口 + 临时 file db，R24，63 项）——校验类 400（缺来源/二选一/非法策略/缺环境/201 条超限）、预览零写入且手机号/身份证/卡号/邮箱按值脱敏、路径段泛化 `/users/*/orders`、批内重复指向最新、二进制拒绝、提交生成停用草稿后落库体无明文且 /mock 命中返回占位符、重跑 skip 不新增、overwrite 只并响应保留名称与匹配、duplicate 标注 create-duplicate、selector 按路径/方法过滤、生产环境预览与提交各自 400 且零写入。
- `verify-to-rules-idempotency.sh`：录制批量转规则提交端点幂等键 API 隔离门禁（随机端口 + 临时 file db，R25，30 项）——无键 duplicate 重跑仍重复的旧基线、非法/超长幂等键 400、预检携带幂等键零写入且不占用键、首次带键提交 `idempotentReplay=false` 落快照、同键二/三次重跑回放同一批规则 id 且不新增规则、同键换策略/换来源 409 且零写入、冲突后原键仍回放、新键视为新提交、另一环境同键独立。
- `verify-sdk-scaffold.sh`：npx 一键接入脚手架 / 框架代理模板 / SDK 升级提示隔离门禁（纯 Node，无后端无浏览器，R29，97 项）——版本一致性（package.json / src/version.js / 后端 `SDK_LATEST_VERSION`）、离线 init 生成与 `validateConfig` 通过、重复 init 已是最新、改过的模板不加 `--force` 跳过加 `--force` 覆盖、参数/目录/framework/route 校验、平台不可达回退默认 `/api/**`、根级通配剔除、Next/Webpack 模板内容、本地平台替身下的在线取路径+token 透传+401 不落盘+`enabled=false` 回退、`check` 的 outdated/up-to-date/unsupported/missing/unknown 与 `--strict` 退出码、node_modules 版本自动读取、package.json ESM 提示、非法 JSON/根级通配/缺字段/缺文件退出码 1。
- `ui_frontend_onboard_smoke.sh` 的 CDP 门禁（R29 扩到 34 项）追加：前端接入页「一键接入与 SDK 版本」卡片加载平台最新/最低版本与升级命令、脚手架命令带项目/环境/框架/路线、切换 Next.js/Webpack 改写命令与模板名、本地版本 1.1.0 提示「建议升级」并带升级命令、等于最新版本提示「已是最新」。
- `verify-sdk-mock-frontend-sdk` 不单独存在：脚手架单测由 `verify-all.sh` 的 `Frontend SDK unit tests` 统一跑 `mock-frontend-sdk` 的 `node --test`（含 `tests/scaffold.test.js`）。
- `ui_frontend_recordings_to_rules_smoke.sh` + `verify-frontend-recordings-to-rules-ui.mjs`：录制页「批量转规则」向导 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R24，61 项）——批量模式入口与「已勾选 n / 200」计数、勾选三条打开向导后范围/策略/脱敏说明齐备、预检计数「扫描 3 / 将新建 1 / 跳过 2」且弹窗内无敏感明文、API 复核预检零写入、确认生成后仅新增 1 条停用草稿且落库体脱敏、敏感响应头 X-Trace 丢弃而 X-Page 保留、重跑冲突录制默认 skip 时「确认生成」禁用、改「覆盖响应（合并）」只并响应体保留名称/优先级、selector 填 /report 命中 1 条且非 JSON 体脱敏为「call <REDACTED:phone> or mail <REDACTED:email> done」、API 启用草稿后原敏感路径请求真实命中通配规则并回显规则 id、生产环境列表非空仍禁用入口并给禁用口径说明。
- `verify-har-import.sh`：HAR 流量文件导入 API 隔离门禁（随机端口 + 临时 file db，R27，89 项）——形状/空数组/超 200 条/非法策略/缺环境各自 400、预检零写入且 11 条混合条目得到 2 条候选（路径泛化 `/users/*/orders`、批内重复保留最后一条、`INVALID_ENTRY`/`UNSUPPORTED_URL`/`NO_RESPONSE`/`RESPONSE_BINARY`/`RESPONSE_SKIPPED`/`INVALID_PATH`/`BATCH_DUPLICATE` 原因码齐备）、预览与提交响应无手机号/邮箱/卡号明文、提交生成 2 条默认停用草稿且落库体为占位符、敏感响应头 `Set-Cookie`/`X-Trace` 丢弃而 `X-Page` 保留、目标服务写入 `targetHost`、启用后 `/mock` 通配路径命中并回显规则 id、重跑默认 skip 全部 `EXISTING_RULE` 且规则数不变、带响应序列的复杂规则 overwrite 报 `EXISTING_COMPLEX` 并保持原样、overwrite 只并响应体/状态码且保留名称与启用状态、duplicate 标注 `create-duplicate` 并旁路新建停用副本、生产环境预检与提交各自 400 且零写入。
- `ui_frontend_har_import_smoke.sh` + `verify-frontend-har-import-ui.mjs`：流量录制页「导入 HAR 生成规则」向导 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R27，52 项）——无录制也能入口可用、非法 JSON 即时提示、粘贴 7 条混合 HAR 显示「已识别 7 条记录（上限 200）」、预检统计「扫描 7 条 · 新建 2 条 · 跳过 5 条」且弹窗内无敏感明文、API 复核预检零写入、确认写入后落库 2 条停用草稿（`HAR GET /users/*/orders`、`targetHost=api.example.com`、响应体含 `<REDACTED:phone>`/`<REDACTED:email>`/`<REDACTED:card>`、敏感头丢弃无害头保留）、重跑同 HAR 全部命中已有规则且「确认写入」禁用、返回调整选「覆盖响应（合并）」只并响应体与状态码并保留名称、API 启用草稿后原敏感路径 `/mock` 命中返回占位符并回显规则 id、生产环境「导入 HAR」禁用。
- `verify-backup-restore-drill.sh`：备份恢复演练隔离门禁（双层隔离：源实例与恢复实例都是临时 file db，R37，包装层 4 项 + drill 20 项）——隔离源种 2 个示例项目后逐项目导出 HTTP 200、存档可解析且含项目编码、打印 environments/httpRules 计数、生成 SHA256SUMS；隔离恢复实例 dry-run + `mode=copy` 导入全部成功；源与恢复实例规则数逐项目一致（2/9/9）、无一致性偏差；存档目录含校验和文件。
- `verify-self-monitor.sh`：自监控端点 API 隔离门禁（随机端口 + 临时 file db，R36，13 项）——免登录 200、`status=UP`、`service=mock-platform`、`checkedAt` 非空；`database`/`invocationLog`/`ruleVersions`/`recycleBin` 四项检查 `status=ok` 且计数可读；建立项目 + 规则后一次 `/api/ping` 命中与一次 `/api/nothing-here` 未命中，`lastHour` 增加 ≥2、`lastHourUnmatched` 增加 ≥1，整体仍 `UP`。
- `verify-contract-drift.sh`：契约漂移主动提示 API 隔离门禁（随机端口 + 临时 file db，R35，33 项）——无快照环境 `hasSnapshot=false` 与引导文案；multipart 契约同步成功补 2 条规则并保存快照（来源名 / 操作数 / checksum）；status 全一致 `clean=true`；改响应 / 删规则 / 加文档外规则后 missing=1（指向 /api/orders）、drift=1（指向 /api/pets 且带规则 id 与原因）、extra=1（/api/extra）、`clean=false`；缺 environment 400、未知环境 404；检查只读。
- `ui_frontend_template_tokens_smoke.sh` + `verify-frontend-template-tokens-ui.mjs`：动态占位符一键插入 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R39，4 项）——新建规则向导第 1 步填 `/api/demo` 后点「配返回」进入第 2 步；速查文案含 `{{random.uuid}}` / `{{request.header.X-Demo}}` / `{{request.body}}`；插入 chips 共 8 个；点击 `{{random.uuid}}` 插入响应体、再点 `{{seq}}` 追加为 `{{random.uuid}}{{seq}}`。
- `ui_frontend_contract_drift_smoke.sh` + `verify-frontend-contract-drift-ui.mjs`：契约漂移检查弹窗 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R35，14 项）——规则分析打开弹窗后「契约一致」、汇总列契约操作 2 个、快照信息含来源与操作数、无问题行；经 API 改响应 / 删规则 / 加文档外规则后弹窗内「重新检查」徽标分列三类计数、三张清单各 1 行、不一致行带「打开规则」；点击后关闭弹窗并带出编辑器。
- `verify-sample-project.sh`：示例项目 API 隔离门禁（随机端口 + 临时 file db，R34，45 项）——`POST /api/projects/sample` 201 且返回 `sample-shop`、9 条规则 / 2 条 Case / 1 个未启用场景、`entry.envHeader`、5 条上手步骤；规则列表 9 条、`/api/pay` 优先级 10/9/1 且两条带 `X-Mock-Case`、`/api/recommend/**`、`/api/orders/{orderId}`、`/api/coupons` `delayMs=300`、登录响应体含 `random.uuid`；真实 `/mock` 命中登录模板已渲染、商品 2 条、创建订单 `ORD-` 序号、支付 success/declined/无头兜底三种结果、通配推荐位、延迟优惠券；场景成员指向 `/api/pay` 的 `success` 与变量 `orderId`；重复规则检测 `findings=0` 且 `clean=true`；二次创建编码 `sample-shop-2` 且第一个项目规则仍为 9 条、项目列表出现 2 个示例系列项目。
- `ui_frontend_sample_project_smoke.sh` + `verify-frontend-sample-project-ui.mjs`：示例项目 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R34，13 项）——项目页有「创建示例项目」按钮；点击后自动进入 `/p/sample-shop/e/default/` 且提示条含项目名与 9 条规则 / 1 个场景；平台侧项目、9 条规则、1 个「下单支付成功」场景存在；规则页切「按规则」视图后 `.rule-item` 共 9 条并展示两个支付 Case、兜底与延迟示例规则；场景页展示「下单支付成功」；真实 `/mock` 请求按 `X-Mock-Case` 返回 SUCCESS / 1001 余额不足 / 兜底 PENDING，登录 token 非模板字面量。
- `verify-duplicate-rules.sh`：重复规则检测 API 隔离门禁（随机端口 + 临时 file db，R33，50 项）——dev 13 条规则（含 1 条停用）汇总 rules/active/inactive/groups/identical/shadowed/sameResponse/findings/clean；`/dup` 分组只报 1 条 IDENTICAL 且 winner 为高优先级 R1、target 为 R2、`targetHost` 缺省不输出空串；`/shadow` 报 SHADOWED 且窄规则条件摘要含 `x-flag`、建议提示优先级；`/same` 报 info 级 SAME_RESPONSE；`/case` 与 `/body` 分别因请求头名大小写与 JSON 字段顺序不同判为 IDENTICAL；`/clean` 不进入分组；ops 环境仅统计自身 1 条且 clean=true；缺 environment 400、未知环境 404；检测后规则数量与被遮蔽规则启用 / 优先级不变。
- `ui_frontend_duplicate_rules_smoke.sh` + `verify-frontend-duplicate-rules-ui.mjs`：重复规则检测弹窗 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R33，25 项）——规则分析 → 重复规则检测打开弹窗，徽标「发现 3 处可优化」与汇总（生效 8 条、3 组、三类各 1、停用 1 条未参与）；`/api/clean` 不出现；`/api/dup` 展示 IDENTICAL 双卡片与原因 / 建议；`/api/shadow` 展示 SHADOWED、宽规则无条件与窄规则 `Header {x-flag=1}`；`/api/same` 展示 info 级「可优化」SAME_RESPONSE；重新检测结果不变；点被遮蔽规则的「打开规则」关闭弹窗并带出编辑器。
- `verify-config-import.sh`：mock.config.json 校验导入向导的对齐源 API 隔离门禁（随机端口 + 临时 file db，R32，40 项）——dev 生效字面量进 `paths`、通配进 `patterns`、停用规则不下发、`interfaces` 列出生效接口；空环境 `enabled=true` 且两组路径为空数组；生产环境 `enabled=false`、带原因、不泄露遗留规则；未知项目 / 环境同一套文案且不枚举；新增 / 编辑 / 停用 / 重新启用 / 删除规则后平台答案实时反映，无通配时 `patterns` 仍是空数组。
- `ui_frontend_config_import_smoke.sh` + `verify-frontend-config-import-ui.mjs`：配置导入向导 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R32）——初始「待校验」无结果区；「填入本页生成的配置」后徽标「校验通过」、对齐行显示作用域一致与平台路径全部覆盖、规范化预览为 SDK 实际读取值；坏 JSON 徽标「不是合法配置」且只列 `INVALID_JSON`、不显示预览；多错误配置一次列出 `UNKNOWN_FIELD`/`CATCH_ALL_PATH`/`MISSING_SCOPE`/`INVALID_CASE_NAME`/`CONFIG_TOKEN_PRESENT` 且汇总含错误 / 提醒 / 说明计数；项目写错且刷新关闭时徽标「与平台不一致」、对齐行含项目不一致 / 缺失路径阻塞 / 多出路径、两个路径清单分别列出 `/api/onboard/dev-only` 与 `/api/onboard/other/**`；`/api/onboard/**` 通配覆盖后恢复「校验通过」且多出路径保持说明级；文件选择同一文件后校验并规范化（重复路径去重、`excludePaths` 补前导斜杠）；复制给出反馈；清空重置回「待校验」；`enabled=false` 校验通过并说明本地不拦截。
- `verify-rule-owner-expiry.sh`：规则责任人 + 过期提醒 API 隔离门禁（随机端口 + 临时 file db，R31，62 项）——`PUT /api/http-rules/{id}/owner` 裁剪空白、幂等、空白/空串清除为 null、重新设置、65 字符 400、未知规则 404；普通更新保留责任人、克隆继承责任人且默认停用（不进入提醒）；过期提醒默认 7 天共 3 条（已过期 + 3 小时后 + 5 天后）按到期时间升序，`state=EXPIRED/UPCOMING`、`hoursLeft` 正负、无显式责任人回退环境责任人（`ownerSource=ENVIRONMENT`）、alice/bob 走 `RULE`、停用与永久规则不列、`byOwner` 分组排序与 `ruleIds`；1 天窗口 2 条、30 天窗口 4 条含 bob；`days=0/91` 400、缺 `environment` 400、未知环境 404；提醒查询后规则责任人与调用日志总数不变。
- `ui_frontend_expiry_reminder_smoke.sh` + `verify-frontend-expiry-reminder-ui.mjs`：过期提醒弹窗 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R31，29 项）——规则页面 hover「规则分析」点「到期提醒」；默认 7 天汇总（环境、窗口、共 3 条 · 已过期 1 · 即将到期 2）、3 条规则按到期时间升序且已过期/即将到期徽标、已过期与剩余时长文案、环境责任人与规则责任人回退文案、分组 2 组（环境责任人 2 条在前、alice 1 条）、20 天后与永久规则不出现；切 1 天 2 条、切 30 天 4 条并纳入 20 天后规则与 bob 分组；点「打开规则」弹窗关闭且编辑器责任人输入框带出 alice；改为 carol 点「保存并试跑」后接口责任人变为 carol；重新打开弹窗条目与分组显示 carol（alice 不再出现）。
- `verify-rule-impact.sh`：规则影响范围 API 隔离门禁（随机端口 + 临时 file db，R30，68 项）——造 5 条 /pay 规则（Case / 兜底 / 低优先级 / 停用高优先级 / 独立接口）与引用 Case 规则的生效场景并真实命中，校验 Case 规则 `riskLevel=HIGH`、`summary` 带场景引用与 24h 命中次数及接管规则、`traffic.recent` 2 条 trace、`scenarios[0].current=true`、`competitors` 3 条按 `priority desc, id asc` 排列且停用规则不算 `evaluatedBefore`、`nextActive` 指向兜底；兜底规则 HIGH 且被 Case 先匹配（`evaluatedBefore=true`）、停用后由低优先级接管；低优先级 MEDIUM 且无 `nextActive`、`warnings` 点名 2 条更高优先级规则；停用规则 NONE 与「规则已停用」；独立接口 LOW 且提示同环境没有同接口规则；`hours=1/168` 回显且 `summary` 随窗口改写、`hours=0/169` 400、未知与跨项目规则 404；影响范围查询前后调用日志总数不变。
- `ui_frontend_rule_impact_smoke.sh` + `verify-frontend-rule-impact-ui.mjs`：规则影响范围 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R30，47 项）——按接口视图 `/pay` Case 行「影响范围」入口打开同一弹窗；按规则视图行菜单「影响范围」展示「影响较高」徽标、当前生效状态、含场景与接管规则的结论、24h 命中次数与最近命中时间、接管说明、需要留意清单（含停用后果）、1 个当前生效场景、3 条同接口规则（已停用 / 停用后接管 / 排在后面）与 2 条 trace 证据；切「近 1 小时」重算命中并刷新保持结果；低优先级规则显示「有一定影响」、0 命中、无后续规则可接管、2 条更高优先级规则提示与空场景说明；停用规则显示「无流量影响 / 已停用 / 当前未生效」；独立接口显示「影响较低」与空同接口/空命中说明；编辑器「更多」→「影响范围」打开的是当前编辑规则。
- `verify-grpc-mock.sh` + `grpc-probe.mjs`：gRPC mock API 隔离门禁（随机端口 + 临时 file db + 随机 gRPC 端口，`--mock.grpc.enabled=true`，R44，46 项）——建 8 条 `/demo.Greeter/*` 规则 → `POST /api/grpc-mock/refresh` 校验 status（enabled/running/port/serviceCount=1/methodCount=7）→ 真实 gRPC 调用：SayHello 文本响应 `hello-grpc`、Binary `base64:AAECAw==` 解出 `AAECAw==`、Fail 返回 `grpc-status=5` + `order not found`、Pick 高优先级 `high`、GET 规则/停用规则/未注册方法均 `UNIMPLEMENTED(12)`（含 `MOCK_GRPC_NO_RULE`）、非法 base64 `INTERNAL(13) MOCK_GRPC_BAD_BASE64`、缺项目头 `INVALID_ARGUMENT(3)`、未知项目/环境 `NOT_FOUND(5)`、生产环境 `PERMISSION_DENIED(7)`；删除 Pick 两条规则后 refresh 方法数 6 且调用 UNIMPLEMENTED；调用日志 `type=GRPC` 命中 `grpc-sayhello` 与目标 `GRPC /demo.Greeter/SayHello`、摘要含「gRPC 回复 10 字节」、未命中 `NO_RULE`。
- `verify-websocket-mock.sh` + `ws-probe.mjs`：WebSocket mock API 隔离门禁（随机端口 + 临时 file db，R43，26 项）——`ws://.../mock-ws/{project}/{env}?path=/chat` 真实 WS 会话：未命中路径原样回显；命中 ANY 规则渲染 `reply:{"echo":{{request.body}}}` 且同会话第二条消息独立渲染；`/json` 上下文模板输出 `{"method":"WS","path":"/json","body":"abc"}`；GET `/room/**` 通配覆盖 `/room/1`；POST 规则在 WS 不生效回显；未知项目 / 未知环境 / 生产环境均被关闭（1003，原因 `MOCK_PROJECT_NOT_FOUND` / `MOCK_ENV_NOT_FOUND` / `PRODUCTION_ENVIRONMENT`）；70000 字节消息关闭 1009 原因 `MOCK_MESSAGE_TOO_LARGE` 且无回复；调用日志 `type=WS` 命中含 `ws-chat` 与目标 `WS /chat`、未命中 `NO_RULE` 且 `ruleId` 为空。
- `verify-sse-mock.sh`：SSE 流式 mock API 隔离门禁（随机端口 + 临时 file db，R42，19 项）——`text/event-stream` 规则 curl -N 真读流：`X-Mock-Sse-Count/Interval` 回显、帧数 4（3 帧模板循环取模）、裸块包成 `data:` 帧、`{{seq}}` 帧间连续递增、流式总耗时 ≥ 2 次间隔；缺省规则事件数 = 块数 2、间隔 200、已有 `event:`/`id:` 字段的块不重包、耗时 ≥ 1 次间隔；普通 JSON 规则单帧应答且空行原样；未命中 404 不受影响。
- `verify-graphql-mock.sh`：GraphQL mock API 隔离门禁（随机端口 + 临时 file db，R41，25 项）——`GRAPHQL_OPERATION` equals 规则（无字段名）创建、匿名空名规则、notExists 规则与未知来源 `GQL` 保存 400；POST /mock 操作名选规则（体 `operationName` 字段优先、无字段时解析 query 文本的 mutation/query 命名操作）；匿名 `{ orders { id } }` 命中空名规则；非 GraphQL JSON 与非 JSON 体命中 notExists；GET `?operationName=` 与 `?query=`（URL 编码）命中 GET 规则；`mutation CancelOrder` 不满足时 404 `CONDITIONS_MISMATCH` 且诊断含解析出的操作名与最接近候选 gql-create。
- `ui_frontend_graphql_condition_smoke.sh` + `verify-frontend-graphql-condition-ui.mjs`：GraphQL 操作条件 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R41，20 项）——新建规则向导第 1 步展开「匹配条件」→「条件匹配（逐项填）」+ 添加 → 来源下拉选「GraphQL 操作」→ 字段输入被「操作名自动解析」取代 → 填比较值与规则名 → 第 2 步填响应体 → 第 3 步保存并试跑 → API 复核 `matchConditions[0]` source=GRAPHQL_OPERATION、field 缺省、value=QueryOrders → GET `?operationName=` 与 `?query=`（文本参数）真实命中 UI 建的规则、API 建的 POST 孪生规则命中 POST 体 query 文本。
- `verify-recording-method-rule.sh`：录制转方法级规则 API 隔离门禁（随机端口 + 临时 file db，R40，35 项）——预检正常草稿（dryRun、draft 类名/停用/RECORDING、响应体长度 28、无冲突）且零写入；无响应体 / 非 JSON 响应体 400、不存在的录制 404；提交生成 source=RECORDING 停用 UNVERIFIED 规则并带幂等键；同键同指纹回放 `idempotentReplay=true` 不重复生成、同键不同指纹 409、非法键 400 且零写入；生产环境预检与提交均 400「生产环境禁止」且零写入；规则 returnJson 等于录制响应体、paramTypes 取请求值。
- `ui_frontend_recording_method_rule_smoke.sh` + `verify-frontend-recording-method-rule-ui.mjs`：录制转方法规则对话框 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R40，26 项）——选中 `/orders/A1` 录制 → 详情「转方法规则」可用并打开向导 → 填类名 `com.demo.OrderService` 与方法名 `queryOrder` → 预检展示目标方法 / 响应体 28 字符 / 停用草稿说明 → 确认生成后弹窗关闭并跳转方法规则页 → API 复核 source=RECORDING、enabled=false、UNVERIFIED、returnJson 与录制一致、environmentId 正确；无响应体录制与生产环境的按钮均禁用。
- `verify-request-trace.sh`：命中追踪 API 隔离门禁（随机端口 + 临时 file db，R28，74 项）——未命中 404 仍带 `X-Mock-Result: MISS`/`X-Mock-Miss-Reason`/`X-Mock-Candidate-Count`/`X-Mock-Trace-Id`，响应体 `fallbackToReal=true`、`candidateTotal`、候选按失败条件数升序（A 1 个 QUERY 失败、B 1 个 HEADER 失败保持优先级次序、C 2 个失败排最后）、`firstFailure` 与 `hint` 点名最接近候选并说明回退口径；追踪端点按平台追踪号查询给出 `outcome=MISS`、`logId`、`missReasonLabel`、`explanation.title/detail/nearest` 且只读（日志总数不变）；调用方 `X-Trace-Id` 可追踪到同一条；命中请求追踪给出 `outcome=HIT`、`ruleId/ruleName`、候选 `matched=true` 且无失败条件、`nearest` 为空；空环境未命中 `NO_RULE` 且候选为空并解释「没有可用的生效规则」；缺环境头 `MISSING_ENV` 也可追踪；未知追踪号 404、超长 129 字符 400。
- `ui_frontend_request_trace_smoke.sh` + `verify-frontend-request-trace-ui.mjs`：命中追踪 CDP 常备门禁（隔离后端 + vite preview + 无头 Chrome；无 Chrome 时 SKIP；R28，39 项）——调试台未命中卡片显示原因码、后端 `hint`、最接近候选与失败条件、响应头回显 `x-mock-miss-reason`/`x-mock-candidate-count` 与平台追踪号；点「追踪解释」弹窗展示未命中结论、最接近候选、全量候选数与回退提示；未知追踪号弹窗报错且不残留旧结果、空输入前端拦截、真实追踪号重新查出；命中请求追踪展示「命中规则 #id「名称」」、命中候选说明全部条件满足且无最接近候选/回退提示；调用日志页「追踪解释」入口可输入追踪号查出同一命中解释。
- `verify-http-outbound-e2e.sh`、`verify-large-response-db-e2e.sh`、`verify-rule-templates.sh`、`verify-user-isolation.sh`、`verify-annotation-mock.sh`：见上文各节。
- `verify-*-ui.mjs`（`verify-annotation-ui.mjs`、`verify-entry-ui.mjs`、`verify-http-outbound-ui.mjs`、`verify-p08-ui.mjs`、`verify-p09-ui.mjs`、`verify-p1-usability-ui.mjs`、`verify-instance-filter-ui.mjs`）：对应的无头浏览器 UI 冒烟脚本。
- `deploy-clone-container.sh`：常驻容器形态的发布/回滚脚本——候选容器先过健康门禁再切换，失败自动回退旧容器（§1.10）。
- `scripts/e2e/`：出站拦截 E2E 使用的故障桩等辅助脚本。

常用命令：

```bash
cd /path/to/mock-platform

./start.sh                      # 一键启动（8081/5173，仅 127.0.0.1）
./stop.sh                       # 停止
./scripts/verify-all.sh         # 四类 Mock 验收 + 前端 Vitest 单测（先登录）
./scripts/verify-security.sh    # 鉴权/隔离/CORS/监听地址验收
./scripts/verify-observability.sh # 日志排障验收
./scripts/verify-hardening.sh   # 强制改密 + 敏感字段脱敏验收（临时 8083）
./scripts/verify-http-completeness.sh # Body 匹配 + 多值响应头验收
./scripts/verify-agent-status.sh # 心跳/在线离线/规则校验验收（临时 8083）
./scripts/verify-annotation-mock.sh # @Mock 注解自动发现验收（临时 8086）
RUN_UI_SMOKE=1 ./scripts/verify-annotation-mock.sh # 含 1280x800 UI 冒烟
BASE_URL=http://127.0.0.1:8084 ./scripts/verify-import-export.sh # 导入导出验收（隔离实例）
./scripts/verify-rule-templates.sh # 规则模板版本 + 导入导出验收
./scripts/demo-method.sh        # 方法 Mock 演示（配置注册，无 token）

curl http://localhost:8081/api/health
curl http://localhost:8081/mock/DEMO/api/users/1 -H 'X-Mock-Env: dev'
curl -b /tmp/mock-platform.cookie http://localhost:8081/api/projects
```

---

### 8.0 门禁分层入口（R38）

`scripts/verify-all.sh` 是完整门禁（61 个块，全量跑一次 30 分钟以上），但日常开发只需要其中一层。本轮加一个分层入口 `scripts/verify-layer.sh`，不改 verify-all 本身（零回归风险）：

- `scripts/verify-layer.sh --list`：列出三层各自包含的脚本；
- `scripts/verify-layer.sh unit`：前端 vitest 全量（约 20 秒，无后端）；
- `scripts/verify-layer.sh api`：全部隔离 API 门禁（每个脚本自起随机端口 + 临时 file db，24 个 + 备份恢复演练放最后因为最慢）；
- `scripts/verify-layer.sh ui`：全部 CDP 冒烟（隔离后端 + vite preview + 无头 Chrome，20 个）；
- `scripts/verify-layer.sh unit api`：可叠加多层；`all` 等价全部三层。
- 每个门禁完整输出写 `logs/verify-<脚本名>.log`，失败时 tail 最后 15 行；任一门禁失败整体退出 1，可直接接 CI。
- 排除项与理由：`verify-all.sh` 是完整超集保持不动；`verify-import-export.sh` 需要预启动带账号的实例（见其脚本头注释）不属于自包含隔离层；`verify-frontend-*.mjs` 是 CDP 断言本体，由 `ui_frontend_*_smoke.sh` 包装后属于 ui 层。
- 建议用法：改前端 → `verify-layer.sh unit`；改后端 → `verify-layer.sh api`；交付轮次与发布前 → `verify-all.sh`。

## 9. 已知限制与设计边界

- 账号持久化在 H2 的 `app_users` 表，首次启动按环境变量创建，之后不会被环境变量覆盖；改密通过 UI 或 `/api/auth/change-password`。多用户需显式设置 `MOCK_USER_USER` / `MOCK_USER_PASSWORD`，暂不支持任意多账号与用户管理。
- 审计字段 `createdBy` / `updatedBy` 为只读展示，不支持编辑；本机免登录模式记录 `local`，认证模式记录真实用户，启动回填按当前模式使用 `local` 或管理员账号。
- **本机免登录模式没有跨用户 / 跨项目授权边界**：任何能访问该端口的人都能读写全部项目；仅适合本机单用户。多人或对外访问必须先配置账号并开启认证。
- 免登录模式的 Host / `X-Forwarded-For` 拦截用于阻止常见反代绕过，但无法覆盖所有代理改写方式；需要对外访问时仍应直接启用认证，而不是依赖该拦截。
- **接入侧没有凭证边界**：探针与 `/mock/**` 完全依赖配置声明与内网信任；不要把这两个入口直接暴露到公网，公网访问必须在网关/反代层叠加认证。
- `/mock/**` 的环境只由 `X-Mock-Env` 决定；反向代理/容器场景请确认转发没有改写该请求头。未知环境仍返回 404，不回落默认。
- 会话保存在单实例内存，重启后需重新登录；多实例部署需引入共享会话或统一网关鉴权。
- Token 子系统已移除，但数据库列、部分验收脚本与旧文档段落仍有历史痕迹；清理节奏见 [迁移说明](token-removal-migration.md)。
- MQ 与缓存均为单进程内存 + H2 模拟，仅适用于本地/团队内开发联调；不支持多实例共享。
- Java Agent 仅织入启动时规则涉及的类；新增类需重启业务 JVM。已加载类在 attach 时通过 retransform 生效。
- `@Mock` 扫描只在业务 JVM 启动时执行：新增/删除注解方法必须重启业务 JVM；扫描只上传元数据，不上传源码。注解草稿默认禁用，必须人工确认返回值后才能启用；删除注解只会标为 `ORPHANED`，不会自动删除规则。
- 导入导出（P0-7）保留方法规则注解来源与关联字段，跨项目导入/克隆不会降级成手工规则；`annotationKey` 会在导入时按目标项目/环境重新绑定，避免沿用源项目 key 触发唯一约束。需要探针重新扫描时仍以目标环境上报为准。
- 方法返回值转换基于 Jackson 尽力而为：泛型擦除、复杂泛型、无法反序列化的类型会回退真实方法；`void` 返回 `null`。
- 方法参数匹配基于参数文本（单参数 `String.valueOf`，多参数 JSON 数组），不区分参数类型；`ARG_TYPE_MISMATCH` 只按重载参数个数做启发式判断，不解析真实参数类型/泛型。
- 探针状态按 `(projectId, agentId)` 保留历史；业务 JVM 重启会产生新行，旧行会继续显示但为离线，暂不自动清理。多个探针同一项目的规则校验结果以最后一次上报为准，不按探针分别保存。
- 心跳与命中上报失败只记录本地日志，不重试排队；探针离线期间平台不会把历史 `VALID` 显示为当前通过。
- 旧版 HTTP 匹配（`matchHeaders` / `matchQuery` / `bodyMatchType`）保持原有语义：请求头为包含匹配，Query 为等值匹配（均忽略大小写）；body 支持 EXACT / CONTAINS / JSON 子集，其中 `bodyMatchType=JSON` 不支持 JSONPath。旧版 `matchBody` 字段条件支持 `equals` / `notEquals` / `gt` / `gte` / `lt` / `lte` / `regex` / `exists`。新增的 `matchConditions` 支持 HEADER / QUERY / BODY 来源与 `equals` / `notEquals` / `contains` / `regex` / `exists` / `notExists` 算子，Body 使用 JSONPath 子集（仅支持 `$`、点号字段、`[n]` 下标和引号字段，不支持 `..`、`[*]` 等通配语法），非法正则/JSONPath 在保存或导入时拒绝。
- HTTP body 匹配只读取请求最多 1MB；超出后 body 规则不命中（`BODY_TOO_LARGE`），无 body 条件的规则仍可命中。
- 每条 MQ 消息最多触发一条自动回复规则。
- 未命中日志中的 METHOD 上报有 5 秒节流，短时间内的重复透传只保留一条，不代表实际调用次数。
- 请求体日志上限 4KB；HTTP 请求体默认只读 4KB，只有当前环境存在 body 规则时才继续读取到 1MB + 1 字节用于匹配与超限判断。
- 不存在的项目代码会以 `project_id=null` 记录 `PROJECT_NOT_FOUND`，该记录不在任何项目的日志页展示（项目本身不存在），只用于本地排障。
- MySQL 8 已在临时实例实测（含方言迁移、`LONGTEXT` 扩列、28 项验收），但 MQ/缓存仍为进程内模拟，按单实例部署，未验证多实例一致性；H2 文件库不支持多进程同时写；SQLite 使用单连接串行化，只适合单进程、低并发部署。
- 环境隔离覆盖 HTTP / 方法 / MQ 规则与缓存 key；MQ Topic 与消息记录仍为项目级容器。缓存按 `(project, environment, key)` 唯一，切换环境互不影响。
- **历史应急全停的批量解除按候选确认**：升级前记录的 `EMERGENCY_STOP` 只保存了停用条数，没有保存规则 id。「解除全停」按钮会圈出候选（当前仍在停用、且最晚改动不晚于全停时刻的 HTTP/方法规则，过期与未确认注解规则除外）：面板 `lastEmergencyStop.candidates` 仍是每类至多 50 条的预览（避免每次轮询整表），同时给出 `candidatesTotal/candidatesHttpTotal/candidatesMethodTotal/candidatesTruncated` 真实总量；弹窗按 `GET /api/projects/{id}/emergency-restore/candidates?environment=&page=&size=`（size 1–200，越界 400）分页加载其余候选，HTTP 在前、METHOD 在后按优先级同序返回，合并按「类型#规则id」去重且不覆盖用户已有勾选。确认后仅恢复勾选规则；因无法区分「全停停用」与「全停前本人已停用」，候选默认全勾选、由用户取消不确定的项，不确认则不恢复任何规则。升级后新发起的应急全停仍保存规则明细，按明细一键解除，候选分页对其恒为空。
- 环境编码创建后不可改；如需更换编码可用「一键迁移」：`POST /api/environments/{id}/migrate` 只迁移手工创建的 HTTP 规则与方法规则（目标编码不存在时按需新建），注解规则（跟随探针自身的绑定环境）、MQ 规则与缓存值明确留在原环境并在响应的 `excluded` 中回报数量。默认 `dryRun=true` 仅返回迁移清单与目标环境的同名接口遮蔽冲突（冲突为提示，迁移后按优先级共存）；`dryRun=false` 才执行，迁移为单事务并写入 `ENV_MIGRATED` 活动流。生产环境（`prod`/`production`）不接受作为迁移目标。控制台环境行提供「迁移」向导（项目与成员页，MANAGE 可见）：先本地校验编码并强制 dryRun 预览，清单区分「将迁移 / 留在原环境 / 遮蔽冲突」与目标并入或新建的说明；改动目标编码会重新锁定执行，确认文案复述留守项与「不删除、可迁回」；执行后刷新环境列表并接口复核。
- 导入支持 `schemaVersion: 1` 与 `2`：v1 包按兼容模式导入（`sourceIps` / `targetIps` / `targetAgentIds` 为空），导出恒为 v2；导出/导入不含账号/审计字段、缓存值、MQ 消息与调用日志，导入后接入方无需更换任何 Token。
- 同名项目合并按「环境 code + 规则 name + method/path（方法规则为类名+方法名+参数匹配）」匹配；副本模式自动追加 `-2` 等后缀，重复导入前请先确认目标项目。
- 前端生产包约 1.20MB（gzip 395KB），Vite 仅提示 chunk 过大，未做代码分包；不影响 MVP 使用。
- HTTP 请求体按需读取：先读 4KB 日志预览；仅当当前环境存在 body 规则时才继续读取到 1MB 上限。无 body 规则的大请求不会整包缓冲。
- 响应序列的运行期计数是进程内状态：重启或多实例不共享，重启后计数归零；序列配置（含加权随机的 `weight`）随规则保存并可用 OpenAPI `x-mock-sequence` 导出/导入，但 Postman 导出无法表达有状态序列。
- 超时 / 断连故障注入随规则保存（`fault_injection` 列），可用 OpenAPI `x-mock-fault` 扩展与导出包往返；OpenAPI 扩展是规则粒度，响应序列步骤还可各自携带 `faultInjection`（跟随 / 强制正常 / 单步覆盖）随 bundle 与规则 JSON 往返；「断连」依赖真实 Socket——探针/进程内调用只会拿到空响应体加 `X-Mock-Fault`，浏览器 `fetch` 则只看到网络错误、读不到证据头。
- 出站 HTTP 拦截不支持 JDK `java.net.http.HttpClient`；自定义传输层/在织入点前改写 URI 的客户端不覆盖。
- 流量录制默认关闭，需探针显式 `recordEnabled=true` + 平台环境开关两把钥匙；纯文本请求/响应体不脱敏，二进制/超大 body 跳过或截断；录制数据只保留在平台库内且默认 1 小时过期。
- 平台与探针之间没有凭证校验；不要直接暴露 `/mock/**`、`/api/agent/**` 到公网。

---

## 10. 文档与迁移说明

- [USER_GUIDE.md](USER_GUIDE.md)：面向使用者的接入/使用指南（5 分钟跑通、三种接入方式、规则能力、导入导出、录制回放、常见问题、一页速查表）。
- [porting.md](porting.md)：内网/离线移植、依赖、数据库 profile、配置项、启动顺序、迁移与边界。
- [interaction-spec.md](interaction-spec.md)：前端交互规范。
- [ui-refresh-spec.md](ui-refresh-spec.md)：界面刷新规范。
- [p1-user-isolation-design.md](p1-user-isolation-design.md)：按用户隔离与共享环境授权设计。
- [token-removal-migration.md](token-removal-migration.md)：Token 子系统移除与存量列清理说明。
- [contract/closed-loop.md](contract/closed-loop.md)：跨仓库闭环契约说明。
- `DEVELOPMENT.md`（本文）：README 详细内容归档。
