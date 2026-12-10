# mock-platform 内网移植与离线构建

本文面向内网/离线部署，说明构建依赖、运行环境、配置项、启动顺序、数据迁移和已知边界。通用的双方启动顺序与端口对照见 `../../closed-loop/PORTING.md`（存在时）。

## 1. 已验证运行库（2026-12-09）

| 运行库 | 配置 | 状态 | 说明 |
| --- | --- | --- | --- |
| H2 文件库 | 默认 | 已验证 | `jdbc:h2:file:./data/mockdb`，单进程使用；旧库 32600 字符列启动时扩为 10 亿字符 |
| PostgreSQL 16 | `--spring.profiles.active=postgres` | 已验证 | `scripts/verify-all.sh` 28/28；LOB 列不再是 `oid`；旧 `varchar(32600)` 启动扩为 `text` |
| SQLite | `--spring.profiles.active=sqlite` | 已验证 | `scripts/verify-all.sh` 28/28；WAL + 单连接串行化 |
| MySQL 8 | `--spring.profiles.active=mysql` | 已验证 | 临时 `mysql:8.0`；`scripts/verify-all.sh` 28/28；`text` 列首次启动扩为 `LONGTEXT`，之后无扩列 |

## 2. 运行环境

- JDK 17 或更高（构建目标字节码为 17；实测 JDK 21）。
- Maven 3.9。
- Node.js 20/22 + npm 10（仅前端需要；后端和探针不依赖 Node）。
- 可选：PostgreSQL 16、SQLite JDBC（已在 Maven 依赖中）、MySQL 8（MySQL Connector/J 已在 Maven 依赖中）。
- 默认只绑定回环地址 `127.0.0.1`；非回环且无认证配置时进程会拒绝启动。

## 3. 离线构建

### 3.1 Maven

在可联网机器上预置本地仓库，或直接把已有 `~/.m2/repository` 复制到内网机器：

```bash
# 联网准备（示例）
mvn -B dependency:go-offline
mvn -B -DskipTests package

# 内网离线构建
mvn -o -B -DskipTests package
```

也可以使用内网 Maven 镜像。`start.sh` 支持：

```bash
MVN=/opt/maven/bin/mvn \
MVN_SETTINGS=/opt/maven/conf/settings.xml \
MVN_ARGS=-o \
INSTALL_FRONTEND=0 \
./start.sh
```

`MVN_SETTINGS` 为空时不会传 `-s`；`MVN_ARGS` 会追加到 `package` 命令。`start.sh` 默认使用 PATH 上的 `mvn`，找不到时才退回 `$HOME/tools/apache-maven-3.9.11/bin/mvn`。

### 3.2 前端

`start.sh` 默认**不会执行 npm install**。内网可任选一种方式：

```bash
# A. 使用内网 npm 镜像
cd frontend
npm ci --registry=http://npm.internal.example/
npm run build

# B. 在联网机器构建后，把 frontend/dist 同步到内网
cd frontend && npm ci && npm run build
```

需要让 `start.sh` 自动安装时显式设置 `INSTALL_FRONTEND=1`，并用 `NPM_REGISTRY` 指向内网镜像；未设置 registry 时跟随 npm 自身配置，不写死公网地址。

### 3.3 产物

```text
backend/target/mock-platform-backend.jar
mock-agent/target/mock-agent.jar
demo-app/target/demo-app.jar
frontend/dist/                 # 可选，生产前端
```

## 4. 配置项

### 4.1 启动与端口

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `BACKEND_PORT` | `8081` | 后端监听端口 |
| `FRONTEND_PORT` | `5173` | Vite 开发端口 |
| `SERVER_ADDRESS` | `127.0.0.1` | 后端绑定地址；非回环必须配置认证 |
| `START_FRONTEND` | `1` | 设为 `0` 只启动后端 |
| `MOCK_CORS_ALLOWED_ORIGINS` | 本机 5173 | 逗号分隔的允许来源 |
| `MOCK_INSTANCE_ID` | 空（自动 `host:port`） | 写入 `invocation_logs.instance_id` 的实例/节点标识，最多 128 字符；多实例共享库时建议显式设置 |

### 4.2 数据库

| 变量 | 说明 |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | 空（H2）/ `postgres` / `sqlite` / `mysql` |
| `POSTGRES_HOST` / `POSTGRES_PORT` / `POSTGRES_DB` / `POSTGRES_USER` / `POSTGRES_PASSWORD` | PostgreSQL 连接 |
| `SQLITE_PATH` | SQLite 文件路径；相对路径基于启动目录 |
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_DB` / `MYSQL_USER` / `MYSQL_PASSWORD` | MySQL 连接；账号需对该库有建表/改表/建索引权限（启动迁移会补列、首次扩 `LONGTEXT`、补索引） |

直接启动示例：

```bash
# PostgreSQL
SPRING_PROFILES_ACTIVE=postgres \
POSTGRES_HOST=127.0.0.1 POSTGRES_PORT=5432 POSTGRES_DB=mock_platform \
POSTGRES_USER=postgres POSTGRES_PASSWORD='***' \
java -jar backend/target/mock-platform-backend.jar

# SQLite
SPRING_PROFILES_ACTIVE=sqlite SQLITE_PATH=/var/lib/mock-platform/mockdb.sqlite \
java -jar backend/target/mock-platform-backend.jar

# MySQL
SPRING_PROFILES_ACTIVE=mysql \
MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_DB=mock_platform \
MYSQL_USER=mock MYSQL_PASSWORD='***' \
java -jar backend/target/mock-platform-backend.jar
```

### 4.3 认证、日志与保留

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `MOCK_AUTH_ENABLED` | 自动 | 留空为自动；`true` 强制认证；不能对非回环关闭认证 |
| `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` | 空 | 显式账号；未设置密码时启动日志打印临时口令 |
| `MOCK_LOG_RETENTION_DAYS` | `90` | 只删除 `invocation_logs` 中更早的记录 |
| `MOCK_LOG_CLEANUP_ENABLED` | `true` | 每日自动清理开关 |
| `MOCK_LOG_CLEANUP_CRON` | `0 30 3 * * *` | 清理计划 |
| `MOCK_LOG_CLEANUP_BATCH_SIZE` | `1000` | 每批删除行数，每批独立事务 |
| `MOCK_IDEMPOTENCY_TTL_HOURS` | `24` | HTTP 幂等 claim/响应的重放有效期；每日日志清理同时删除已过期 claim |
| `MOCK_IDEMPOTENCY_WAIT_SECONDS` | `5` | 同键等待在途执行的上限，超时 `409 IDEMPOTENCY_IN_PROGRESS` |
| `MOCK_IDEMPOTENCY_LEASE_SECONDS` | `90` | 执行租约；崩溃后可被接管 |
| `MOCK_IDEMPOTENCY_HEARTBEAT_SECONDS` | `30` | 续租间隔 |
| `MOCK_AGENT_OFFLINE_AFTER_SECONDS` | `0` | 0 表示按探针心跳推导离线 TTL |

活动审计 `activity_events` 不参与日志保留清理，只随项目删除。

## 5. 启动顺序

1. 准备数据库：H2 目录可写；PostgreSQL/MySQL 数据库或 SQLite 文件可创建。
2. 启动后端。启动时 Hibernate `ddl-auto=update` 与 `SchemaMigrations` 会建表、补列、回填旧数据。
3. 等待 `GET /api/ready` 返回 `200` 且 `status=READY`，再访问业务接口。`/api/health` 仍是 liveness：Web 容器启动后即返回 `UP`，此时 `SchemaMigrations` 与 `DataSeeder` 可能仍在执行；`/api/ready` 在迁移、种子和回填全部完成后才会从 `503 STARTING` 变为 `200 READY`。
4. 可选：启动前端（开发用 Vite，或使用构建后的 `frontend/dist`）。
5. 可选：启动 Java Agent / demo-app，把 `base_url` 指向后端。

`start.sh` 的顺序是：构建缺失的 jar → 可选 npm install → 后端 → 可选前端。后端 PID 写入 `logs/backend.pid`，前端 PID 写入 `logs/frontend.pid`。

## 6. 数据迁移

- H2：停止后端后复制 `data/mockdb.mv.db`；不要把同一个 H2 文件同时挂给两个进程。
- PostgreSQL/SQLite/MySQL：启动时自动执行 `ddl-auto=update` 和幂等 `SchemaMigrations`；升级前先做数据库备份。
- 旧库补列由 `SchemaMigrations` 完成。SQLite 不支持 `ALTER COLUMN ... SET NOT NULL` 和 `DROP CONSTRAINT`，这两类收紧操作会跳过；新库由 `ddl-auto` 建表。运行期仍由应用层保证环境归属。
- MySQL 不支持 `CREATE INDEX IF NOT EXISTS`、`DROP CONSTRAINT IF EXISTS` 和 `ALTER COLUMN ... SET NULL/NOT NULL`；迁移改为先查 JDBC 元数据再建索引、用 `DROP INDEX` 删除旧唯一约束、用 `MODIFY COLUMN` 调整可空性。Hibernate 把 `LONGVARCHAR` 映射为 64KB 的 `text`，首次启动会把所有 `tinytext/text/mediumtext` 列扩为 `LONGTEXT`（保留可空性），已有数据不重写。实体把期望长度设为 LONGTEXT 容量，扩列后 Hibernate 的列比较一致，后续启动不再产生 `ALTER`。`mock_method_rules.annotation_key` 是 `varchar(1024)`，utf8mb4 下整列唯一索引超过 3072 字节上限，因此 MySQL 建 `annotation_key(768)` 前缀唯一索引；实际键为 `agentId|projectId|environmentId|SHA-256`，长度远小于 768。
- 日志保留只删除 `invocation_logs`，不删除规则、项目、版本、回收站或活动审计。
- 迁移后可用 `GET /api/health`（liveness）、`GET /api/ready`（readiness）、`GET /api/projects`、`scripts/verify-all.sh` 做冒烟。

### 6.1 大文本列迁移（HTTP 规则响应体 > 4 MB）

平台侧保存 HTTP 规则时不会截断 `responseBody`；旧库的 32600 字符列上限会让大规则保存直接报 `Value too long`。实体已把相关列声明为 `text`（Hibernate `LONGVARCHAR`），因此**新库**由 `ddl-auto=update` 直接建成大文本列。**旧库**由启动时的 `SchemaMigrations` 自动扩宽，无需手工执行：

| 数据库 | 自动迁移 | 完成后类型 |
| --- | --- | --- |
| H2 | 查找 `information_schema.columns` 中 `CHARACTER VARYING` 且长度 32600 的列，执行 `SET DATA TYPE VARCHAR(1000000000)` | `CHARACTER VARYING(1000000000)` |
| PostgreSQL | 查找 `character varying` 且 `character_maximum_length = 32600` 的列，执行 `TYPE text` | `text` |
| MySQL | 将 `tinytext/text/mediumtext` 扩为 `LONGTEXT`（保留 `NOT NULL`） | `LONGTEXT` |
| SQLite | 无需迁移（动态类型） | 原类型 |

覆盖的典型列包括 `mock_http_rules.response_body`、`body_match_value`、`match_headers`、`match_query`、`response_headers`，`rule_versions.snapshot`，以及调用日志的诊断/请求响应预览列。迁移是幂等的：扩宽后的列不再匹配旧长度，重复启动不会再次 `ALTER`。

平台侧截断逻辑保持不变，且与完整响应体存储互不影响：

- 请求体只读取最多 1 MiB 参与 body 匹配；超过部分不会参与匹配。
- 调用日志的响应摘要仍是 1000 字符预览 + `...[truncated]`；请求体/诊断各有独立预览上限。
- 命中后返回给 `/mock/**` 的响应体是完整内容，不经过日志摘要截断。
- 探针侧的 4 MB 是**客户端缓冲上限**（`httpInterceptMaxResponseBytes`），不是数据库容量；超过时探针回退真实请求。

**手工迁移**（适用于不允许启动时改表、或需要提前在维护窗口完成的环境；执行前停止写入并备份）：

```sql
-- H2（未加引号的标识符在 H2 中存为大写；如库中是小写/带引号对象，请按实际名称调整）
SELECT table_name, column_name FROM information_schema.columns
 WHERE table_schema = CURRENT_SCHEMA
   AND data_type = 'CHARACTER VARYING'
   AND character_maximum_length = 32600;
ALTER TABLE "MOCK_HTTP_RULES"
  ALTER COLUMN "RESPONSE_BODY" SET DATA TYPE VARCHAR(1000000000);

-- PostgreSQL
SELECT table_name, column_name FROM information_schema.columns
 WHERE table_schema = current_schema()
   AND data_type = 'character varying'
   AND character_maximum_length = 32600;
ALTER TABLE mock_http_rules ALTER COLUMN response_body TYPE text;

-- MySQL
SELECT TABLE_NAME, COLUMN_NAME, IS_NULLABLE FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = DATABASE()
   AND DATA_TYPE IN ('tinytext', 'text', 'mediumtext');
ALTER TABLE mock_http_rules MODIFY COLUMN response_body LONGTEXT;
```

上表只列出最常见的响应体列；迁移查询会返回同一库中所有匹配列（规则快照、日志诊断等），手工迁移时应逐列执行。H2 的 10 亿字符、PostgreSQL 的 `text` 和 MySQL 的 `LONGTEXT` 都足以容纳远大于 4 MB 的规则。

2026-12-10 的隔离容器实测（`scripts/verify-large-response-db-e2e.sh`）：

| 数据库 | 旧列 | 启动后 | 4,456,462 字节链路 | 1,000 条规则查询 |
| --- | --- | --- | --- | --- |
| PostgreSQL 16.16 | `varchar(32600)` | `text`（无长度上限） | 保存、数据库字符长度、`/mock` 逐字节、完整 `Content-Length`、真实探针超限回退均通过 | `Index Scan using idx_http_rule_project`，`Execution Time` 0.9–1.9 ms |
| MySQL 8.0.46 | `TEXT` | `LONGTEXT`（`4294967295`） | 同上 | 使用 `idx_http_rule_project`，过滤 1,003 行后排序，顶层 `actual time` 6–12 ms |

两个脚本都使用随机回环端口、临时库和独立容器，不连接常驻实例。H2 的同规模链路由 `verify-http-outbound-e2e.sh` 覆盖。

## 7. 默认关闭的公网依赖

- 项目默认没有 webhook；只有项目显式配置 `webhookUrl` 才会推送。
- 没有默认 Maven/npm 镜像；`start.sh` 默认不安装前端依赖。
- 后端默认只监听 `127.0.0.1`，CORS 只允许本机端口。
- 探针只连接配置的 `base_url`，不访问外部服务。
- 企业登录/SSO 不在本项目范围内。

## 8. 已知不支持/边界

- MySQL 8 已在临时 `mysql:8.0` 容器验收（随机回环端口、临时数据卷、独立库账号）；MQ/缓存仍为进程内模拟。HTTP 请求幂等已在 MySQL 8 与 PostgreSQL 16 的双实例共享库上验证；MySQL 账号需要建表/改表权限。H2 / PostgreSQL 16 / SQLite / MySQL 8 均实测 40000 字符响应与幂等重放完整一致；PostgreSQL 旧库的 `varchar(32600)` 列由启动迁移一次性扩为 `text`。2026-12-10 又在 PostgreSQL 16.16 与 MySQL 8.0.46 临时容器中跑通 4,456,462 字节响应的保存、数据库字符长度、`/mock` 逐字节返回、完整 `Content-Length` 和真实探针超限回退，并验证旧列启动扩宽；同规模 H2 链路由 `verify-http-outbound-e2e.sh` 覆盖。
- 多个 mock 实例可以共享 PostgreSQL/MySQL 库做配置与日志读取；调用日志的 `instance_id` 记录实际处理节点，`/logs` 与 `/logs/export` 可按 `instanceId` 过滤。HTTP 请求在显式携带 `Idempotency-Key` 时使用持久化 claim / 租约 / attempt 接管：同键并发只执行一次，崩溃后租约过期可原地接管，完成后重复请求重放已存响应；不带键的请求保持原有语义，仍可能在两个实例各执行一次。完成标记与调用日志在同一事务提交，日志失败会回滚完成标记并释放 claim；每日清理会删除过期 claim，在途租约与重放窗口不受影响。
- 共享库的迁移与 seed 已由启动锁串行化：PostgreSQL 用 advisory lock，MySQL 用 `GET_LOCK`，后启动实例等锁后跳过已存在的 `DEMO`，两个空库实例可同时冷启动（已实测）。注意 Hibernate `ddl-auto=update` 仍在 `ApplicationRunner` 之前并发执行，MySQL 同时冷启动可能出现重复建索引警告，但不会导致启动失败。
- SQLite 单连接串行化，只适合单进程、低并发；不支持多实例共享同一 SQLite 文件。
- H2 文件库不支持多进程同时写。
- MQ 与缓存是单进程模拟，不是真实消息中间件/Redis。
- SQLite 旧库无法补 `NOT NULL` 约束；依赖应用层校验。
- 前端 `npm install` 不在 `start.sh` 默认行为内；离线环境请预置 `node_modules` 或 `dist`。
- Java Agent 依赖目标 JVM 的字节码/类加载条件，跨 JDK/框架的兼容性需单独验证。

## 9. 验收命令

```bash
# 后端单元/集成测试
mvn test

# 隔离实例全量验收（需要先启动后端；默认 8081）
BASE_URL=http://127.0.0.1:8081 bash scripts/verify-all.sh

# PostgreSQL / MySQL 的 4 MB+ 存储、旧列迁移、真实探针回退与查询计划
# 需要 Docker；随机回环端口和临时库，不触碰常驻实例
bash scripts/verify-large-response-db-e2e.sh all

# 指定临时端口/数据库（示例）
SPRING_PROFILES_ACTIVE=sqlite SQLITE_PATH=/tmp/mock.sqlite \
  java -jar backend/target/mock-platform-backend.jar --server.port=18167
BASE_URL=http://127.0.0.1:18167 bash scripts/verify-all.sh

# MySQL（数据库与账号需预先创建）
SPRING_PROFILES_ACTIVE=mysql MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 \
  MYSQL_DB=mock_platform MYSQL_USER=mock MYSQL_PASSWORD='***' \
  java -jar backend/target/mock-platform-backend.jar --server.port=18167
BASE_URL=http://127.0.0.1:18167 bash scripts/verify-all.sh

# 调用日志实例筛选 UI 冒烟（需要 jar、frontend/dist 与 Chrome/Chromium）
# 使用随机回环端口和临时 H2，不触碰 5173/8081；无浏览器时 SKIP 并以 0 退出。
UI_SHOT_DIR=/tmp/instance-filter-shots bash scripts/ui_instance_filter_smoke.sh

# 受控镜像中固定浏览器大版本，并把 CDP 启动失败视为错误（适合定时任务）
UI_EXPECT_BROWSER_VERSION="Google Chrome 143" UI_REQUIRE_BROWSER=1 \
UI_CDP_START_ATTEMPTS=3 UI_CDP_RETRY_DELAY_SECONDS=2 \
UI_SHOT_DIR=/tmp/instance-filter-shots bash scripts/ui_instance_filter_smoke.sh
```
