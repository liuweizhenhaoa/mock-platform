# Mock ⇄ Check 闭环契约（v0.3）

- 版本：`contract_version = "v0.3"`（本文件是本轮唯一契约事实源）
- 状态：**已落地**。v0.2 的 check `http_json`、run 标识、幂等键与 canonical report 保持不变；v0.3 补齐 mock 规则版本贯通：mock 命中响应头 `X-Mock-Rule-Version`、命中日志 `ruleVersionId/ruleVersion`、check `source_meta.mock_rule_version` 与报告 `mock_evidence.rule_versions[]`。M2 三平台脚本化闭环见 `evidence/m2-loop/`。
- 范围：check 作为契约与判定事实源；mock 提供命中证据；autotest 作为上游执行器，其结果通过状态映射写入统一报告。
- 实测实例：mock `127.0.0.1:18091` + 临时 H2；autotest `127.0.0.1:18765` + 临时 `RADAR_DATA_DIR`；check `127.0.0.1:18092` + 独立 `CHECK_DATA_DIR`/`CHECK_LOGS_DIR`。全程未触碰常驻 8000/8081/5173/8765。

---

## 1. 结论先行

| 问题 | 结论 | 证据 |
|---|---|---|
| mock 侧项目 + HTTP 规则 + 命中日志 | **成立** | `evidence/01`~`04`、`10` |
| check 侧数据源 → 数据集 → 用例 → run/diff | **成立**，pass/fail/error 三种结论均复现 | `evidence/06`~`09` |
| check 数据源指向 mock 的 `/mock/{projectCode}/**` | **成立**：`http_json` 已实现并通过 M2 实跑 | `evidence/m2-loop/03-check-pass-run.json`、`04-check-fail-run.json` |
| 三平台脚本化闭环 | **成立**：autotest 执行 → check 判定 → 合并报告 | `e2e/report.md`、`evidence/m2-loop/07-report.json` |
| autotest 可作为编排入口 | **可以**：有 REST API/用例/场景/run/report；结果按 §5.4 映射到 check 三态 | §10、`evidence/m2-loop/02-autotest-run.json` |

---

## 2. 参与方与现状模型

### 2.1 mock-platform（Java 17 / Spring Boot 3.3.5）

- 路径：本仓 `mock-platform/`（branch `master`；具体 head 以 `git log` 为准）
- 运行库：H2 文件库（默认）、PostgreSQL 16（`postgres` profile）、SQLite（`sqlite` profile）、MySQL 8（`mysql` profile），均已实测。各库差异与限制见 `docs/porting.md`。
- 常驻端口：后端 `127.0.0.1:8081`、前端 `5173`（本轮未触碰）
- 层次：`Project (code)` → `Environment (code, isDefault)` → `HttpMockRule`
- HTTP 规则可匹配：`method` / `path`（段级通配）/ `matchHeaders` / `matchQuery` / `bodyMatchType+bodyMatchValue`；可配置 `statusCode`、`contentType`、`responseBody`、`responseHeaders`、`delayMs (0..60000)`、`priority`、`enabled`、`expiresAt`（不传 `permanent=true` 默认 24h）
- 其他能力：Java 方法 Mock（ByteBuddy agent）、MQ Topic、Redis 风格 Cache
- 入口：`/mock/{projectCode}` 与 `/mock/{projectCode}/**`（`MockEntryController.java:20-23`）
- 环境选择：请求头 `X-Mock-Env` **必填**；缺少返回 400 `MISSING_ENV`，不回退默认环境；显式未知 code 返回 404

### 2.2 check-platform（Python 3.12 / FastAPI / SQLAlchemy / SQLite 元数据库）

- 路径：本仓 `check-platform-http-rulever/`（branch `master`；具体 head 以 `git log` 为准）
- 常驻端口：`127.0.0.1:8000`（本轮未触碰）
- 层次：`DataSource (name, env, kind, url)` → `Dataset (SQL 模板 / HTTP JSONPath, columns)` → `CheckCase` → `RuleVersion` → `Job` → `Run (run_uid, scenario_key, trace_ids)` → `RunDiff`
- 数据源支持：`sqlite` / `postgresql` / **`http_json`**（精确 host:port allowlist、禁重定向/代理、元数据地址拒绝）
- 比对模式：`full_diff` / `agg` / `checksum`；容差 `abs/rel`；通过条件默认 `max_diff_rows=0`
- 运行入口：`POST /api/cases/{id}/dry-run`（试跑）、`POST /api/jobs/{id}/trigger`（手动，需 `X-Confirm`）、cron 调度；前两者支持 `Idempotency-Key`
- 报告入口：`GET /api/runs/{id}/report`（canonical v0.3）
- 安全边界：即使是本机免登录模式，写操作仍要 `X-CSRF-Token` 与 `X-Confirm`；数据源 URL 响应不回显（返回“已设置”）

### 2.3 autotest（FastAPI + SQLite/PostgreSQL）

- 路径：`/Users/evans/code/ai/autotest`（非 git 仓库）
- 本机 8765 检测到运行中的实例（只读探测：51 cases / 13 scenarios / 172 runs；是否常驻以使用者部署方式为准）
- 模型：`System → Domain → Module → Case (http/postman/browser/manual) → Scenario → Run → Report`
- 断言能力：`status` / `json` / `contains`，无“双数据集差异”概念

---

## 3. 四类标识

### 3.1 冻结定义（v0.2）

| 标识 | 形态 | 语义 | 生成方 | 约束 |
|---|---|---|---|---|
| `project_code` | string | Mock 项目命名空间 | mock-platform | `[A-Za-z0-9_-]{1,64}`（`ProjectRequest` 校验） |
| `scenario_key` | string/null | 一次核对场景的稳定业务键 | 调用方 | `^[A-Za-z0-9_.:-]{1,128}$`；check 只存储与索引，不强制全局唯一 |
| `trace_id` | string | 单次 mock 命中/未命中的关联 ID | mock-platform | 实测 `tr-<8位>-<5位>`，≤40 字符；一次调用一个 |
| `run_uid` | string | 一次核对执行的全局唯一 ID | check | 32 位 UUID hex；唯一索引；历史 run 由迁移回填 |
| `run_id` | int | check 内部自增主键，仅用于 API 路径 | check | 与 `run_uid` 同时返回；外部优先使用 `run_uid` |

**唯一性语义**：`run_uid` 是执行事实的唯一键；`scenario_key` 是可选的业务标签，同一场景多次执行会共享 `scenario_key`，但每次 run 的 `run_uid` 不同。check 不假设 `scenario_key` 在项目内唯一，消费方如需“当前最新结果”应按 `scenario_key + environment` 查询后取最新 `created_at`。

### 3.2 现状映射

| 标识 | mock | check | autotest | 状态 |
|---|---|---|---|---|
| `project_code` | `Project.code` | `DataSource.project_code`（可选） | 无 | 部分原生 |
| `scenario_key` | 可用 `Environment.code` 近似 | `Run.scenario_key`（可空、索引） | `Scenario.id` | 已落库 |
| `trace_id` | `InvocationLog.traceId`，响应头 `X-Mock-Trace-Id` | `Run.trace_ids[]`（左右合并去重） | 无 | 已落库 |
| `run_uid` | 无 | `Run.run_uid`（唯一） | 无 | 已落库 |

**v0.2 决定**：check 是 canonical envelope 的生成方；`trace_ids` 为扁平字符串数组，顺序为 left→right，去重保序。`project_code` 与 autotest 的 scenario 关联仍由编排方维护映射，不在 check 内做强约束。

---

## 4. 可对接方式（只读盘点结论）

### 4.1 mock 侧

```http
GET /mock/{projectCode}/{path}
→ 200/配置状态码；响应头 X-Mock-Trace-Id、X-Mock-Rule-Id、X-Mock-Rule-Version、X-Mock-Delay-Ms
→ 未命中：404，body {matched:false, missReason:"NO_RULE|ENV_NOT_FOUND|...", traceId, ...}
→ 未命中响应不带 X-Mock-Rule-Version
```

`X-Mock-Rule-Version` 是命中规则当时的最新版本号（`RuleVersion.versionNumber`，从 1 递增）。规则每次保存/回滚都会产生新版本，因此回滚后命中返回的是**新版本号**，而不是被回滚到的旧版本号。

命中证据查询（项目维度）：

```http
GET /api/projects/{projectId}/logs?type=HTTP&matched=true|false&traceId=...&environment=...&page=0&size=20
```

证据字段见 §6。实测：一次命中 + 一次未命中均可在 1 秒内查到，`traceId` 精确过滤可用。

### 4.2 check 侧

```http
POST /api/datasources   {name, env, kind:"http_json", url, http_allowed_hosts, ...}
POST /api/datasources/{id}/test
POST /api/datasets      {name, datasource_id, source_type:"http_json", request_path, row_path, columns}
GET  /api/datasets/{id}/preview
POST /api/cases         {name, left_dataset_id, right_dataset_id, key_columns, mode, pass_condition}
POST /api/cases/{id}/dry-run                                   # headers: Idempotency-Key, X-Scenario-Key, X-Check-Environment
POST /api/jobs/{id}/trigger                                    # 同上的幂等头 + X-Confirm
GET  /api/runs/{id}                                            # run_uid / scenario_key / trace_ids + diffs[]
GET  /api/runs/{id}/report                                     # canonical v0.3 报告
GET  /api/runs/{id}/diff.csv
```

HTTP 数据源要求精确 `host:port` allowlist、禁重定向/代理、拒绝云元数据地址；JSON 行集通过 `row_path` + 显式列映射进入现有 `full_diff/agg/checksum`，不改变比对逻辑。

---

## 5. Canonical report（v0.3）

`GET /api/runs/{id}/report` 是闭环消费方的唯一事实源。`trace_ids` 为扁平数组，`mock_evidence` 来自 run 快照中的 mock 响应头，不重新请求数据源。

```json
{
  "contract_version": "v0.3",
  "run_uid": "9f1c0e...32hex",
  "run_id": 1,
  "case_id": 1,
  "scenario_key": "P0CL:orders",
  "environment": "staging",
  "instance_id": "check-01:8000",
  "status": "pass|fail|error",
  "conclusion": "pass|fail|error",
  "error": null,
  "error_kind": null,
  "trace_ids": ["tr-left-1", "tr-right-2"],
  "mock_evidence": {
    "matched": true,
    "rule_ids": [3, 7],
    "rule_versions": [
      {"rule_id": 3, "version": 5, "side": "left"},
      {"rule_id": 7, "version": 2, "side": "right"}
    ]
  },
  "started_at": "2026-12-08T21:38:05+08:00",
  "finished_at": "2026-12-08T21:38:05+08:00",
  "duration_ms": 8,
  "rows": {"left": 2, "right": 3},
  "diff": {
    "count": 2,
    "stored": 2,
    "truncated": false,
    "missing_in_left": 1,
    "missing_in_right": 0,
    "value_mismatch": 1,
    "by_column": {"amount": 1},
    "detail_api": "/api/runs/1",
    "diff_csv": "/api/runs/1/diff.csv"
  },
  "rule_version": {"provider": "check", "id": 1, "no": 1, "status": "published", "spec_hash": "c70530..."},
  "source_evidence": [
    {"side": "left", "source_type": "http_json", "row_count": 2,
     "request": {"method": "GET", "host": "127.0.0.1:18091", "path": "<redacted-path>"},
     "response": {"status": 200, "bytes": 120, "duration_ms": 3, "trace_id": "tr-left-1"}}
  ]
}
```

### 5.1 三态语义

| status | check `conclusion` | 必有字段 | 说明 |
|---|---|---|---|
| `pass` | `pass` | rows、diff.count=0 | 差异为 0 且满足 `pass_condition` |
| `fail` | `fail` | diff.count>0、diffs[]/diff.csv | 数据差异；不是执行错误 |
| `error` | `error` | `error`、`error_kind` | 数据源/渲染/超时/幂等等执行失败 |

### 5.2 差异明细

`GET /api/runs/{id}` 的 `diffs[]` 保持 check 原生结构：

```json
{"seq":1,"diff_type":"value_mismatch","key":{"order_id":"A1002"},
 "detail":{"fields":{"amount":{"left":99.5,"right":99.0}}}}
{"seq":2,"diff_type":"missing_in_left","key":{"order_id":"A1003"},
 "detail":{"row":{"order_id":"A1003","amount":42.0,"status":"PAID"}}}
```

`diff_type`：`value_mismatch`、`missing_in_left`、`missing_in_right`；`diff.csv` 列为 `seq,diff_type,key,detail`（JSON 字符串 + UTF-8 BOM）。`diff.count` 是总差异数，`stored` 是实际落库的样本数，采样截断时 `truncated=true`。

### 5.3 契约要求

1. 报告只读 run 快照，不重新连接数据源；数据源漂移不得让已有 run 的报告、详情或 `diff.csv` 不可读。
2. `trace_ids` 合并 left/right 的 mock 响应头并去重保序；`mock_evidence.rule_ids` 来自 `X-Mock-Rule-Id`，去重升序。`rule_versions[]` 每个 HTTP 侧一条 `{rule_id, version, side}`：`version` 来自 `X-Mock-Rule-Version` 的正整数，缺失或非法（空、`0`、负数、非数字）一律降级为字符串 `"unknown"`；`rule_id` 无法解析时为 `null`。版本缺失不得让 run 失败。
3. `run_uid` 全局唯一且不可复用；`scenario_key` 可空，仅作业务标签，不作为唯一键。
4. `source_evidence` 只暴露 method/host/path/status/bytes/duration/trace，不回显原始请求头、Authorization 或响应体。
5. `instance_id` 是可选的过程归属字段（`CHECK_INSTANCE_ID`，缺省 `hostname:CHECK_BIND_PORT`，≤128），仅用于观测和按实例筛选，不参与身份、唯一性、租约或接管仲裁。旧库升级后历史 run 为 `null`；消费方必须容忍 `null`。

### 5.4 autotest → check 状态映射

| autotest | check `status` | check `error_kind` | 说明 |
|---|---|---|---|
| `passed` | `pass` | null | 上游断言全部通过 |
| `failed` | `fail` | null | 上游断言失败，转换为数据/行为差异 |
| `blocked` | `error` | `blocked` | 环境/依赖阻断，不可当作 pass/fail |

`error_kind` 固定分类：`datasource`、`guard`、`timeout`、`query_limit`、`compare`、`config`、`internal`、`blocked`。check 自身只产生前七类；`blocked` 仅由上游状态映射进入。

---

## 6. mock 命中证据 schema

来自 `InvocationLog`（表 `invocation_logs`）与 `GET /api/projects/{projectId}/logs`：

| 字段 | 类型 | 含义 | 实测 |
|---|---|---|---|
| `id` | long | 日志主键 | 2 |
| `projectId` | long/null | 未知 projectCode 时为 null | 2 |
| `type` | enum | `HTTP`/`METHOD`/`MQ`/`CACHE` | HTTP |
| `traceId` | string/null | 响应头同值 | `tr-mxeqtnbv-75d95` |
| `environment` | string/null | 环境 code | `default` |
| `instanceId` | string/null | 产生日志的 mock 实例；`MOCK_INSTANCE_ID` 或 `host:port` | `ui-node-a` |
| `target` | string | `METHOD path?query` | `GET /api/orders` |
| `matched` | bool | 是否命中规则 | true/false |
| `ruleId` / `ruleName` | long/string | 命中规则（未命中为 null） | 3 / `order-query` |
| `ruleVersionId` / `ruleVersion` | long/int | 命中时的规则版本快照 id 与版本号（未命中为 null） | 12 / 5 |
| `missReason` | string | `NO_RULE`/`ENV_NOT_FOUND`/`PROJECT_NOT_FOUND`/`HEADERS_MISMATCH`/`QUERY_MISMATCH`/`BODY_MISMATCH`/`BODY_INVALID`/`BODY_TOO_LARGE` | NO_RULE |
| `diagnostics` | JSON string | 候选规则与失败条件 | 实测含 `candidates[].failedConditions` |
| `requestHeaders/requestBody` | string | 脱敏后的请求 | 有 |
| `requestSummary/responseSummary` | string | `GET /api/orders` / `200 {json}` | 有 |
| `durationMs` | long | 服务端耗时 | 33 |
| `createdAt` | ISO8601 | 记录时间 | 2026-12-08T13:36:46.940323Z |

按 trace 查询命中版本：

```http
GET /api/projects/{projectId}/logs?traceId=tr-...
→ content[0].ruleId / ruleVersionId / ruleVersion
```

CSV 导出在原有“规则 ID / 规则名称”后新增“规则版本ID / 规则版本”两列。

**仍缺失**：`scenario_key`（G3）、`run_id`（G4）。`traceId` + `ruleVersionId` 已足够把一次 mock 命中固定到具体规则版本。

---

## 7. 重试与幂等约定（v0.2 已实现）

### 7.1 实现语义

- **请求头**：`Idempotency-Key`、`X-Scenario-Key`、`X-Check-Environment`。`dry-run` 与 `job trigger` 都支持；`scenario_key` / `environment` 也可放在 dry-run JSON body。
- **作用域**：`(case_id, environment, Idempotency-Key)`。环境默认空字符串；相同 key 在不同环境视为不同请求。
- **指纹**：`case_id + trigger + environment + rule_version_id + spec_hash + params + job_id + replay_of` 的 canonical JSON SHA-256。相同 key + 相同指纹返回**原 run**；相同 key + 不同指纹返回 `409`。
- **有效期**：默认 24 小时（`IDEMPOTENCY_TTL_HOURS`），过期后同 key 可创建新 run。
- **占位先行**：请求在比较执行前先 INSERT `run_idempotency` 占位并提交，唯一约束 `(case_id, environment, idem_key)` 在数据库层生效。
- **租约与接管**：pending claim 默认租约 90s（`IDEMPOTENCY_LEASE_SECONDS`），持租约进程按 `IDEMPOTENCY_HEARTBEAT_SECONDS` 续租。租约过期后，同键请求用条件 UPDATE 原地接管并递增 `attempt`；没有租约的历史行回退到 `IDEMPOTENCY_EXECUTION_TIMEOUT_SECONDS`（默认 600s）的年龄判断。
- **实例归属**：run 与 claim 的 `instance_id` 记录最后持有/执行进程，仅用于观测与按实例筛选，不参与作用域、唯一性、租约或接管仲裁。
- **并发**：同 key 并发请求等待原请求完成并返回同一个 `run_uid`（默认最多等待 30s，`IDEMPOTENCY_WAIT_SECONDS`）；等待超时返回 `409` + `Retry-After`。不同 key 的同 case 请求仍受原有 `409 case is already running` 约束。

### 7.2 进程锁与数据库唯一键的边界

- 进程内 `_case_lock` 只负责**本进程**的执行串行化，避免同一 case 同时跑两次比较。
- 跨进程/多 worker 的重复提交由 `run_idempotency` 唯一约束兜底；`run_uid` 另有独立唯一索引。
- 单 worker 下同 key 并发不会触发 `CaseBusy`：后到请求会先看到占位并等待原 run。
- 多 worker 下后到请求同样通过占位/轮询拿到原 run；进程崩溃留下的未完成占位在租约过期后被接管（`attempt` 递增），无租约的历史行按执行超时兜底。

### 7.3 重试边界

1. **HTTP API 层重试**：复用同一 `Idempotency-Key` 只返回原 run，**不会重新执行**，也不会追加 trace。需要重新核对时必须使用新的 key（或等待 24h TTL 过期）。
2. **单次执行内部的传输重试**（如未来加入）：必须复用同一 `run_uid`，每次尝试的 trace 追加到 `trace_ids[]` 并去重。
3. 可重试错误：连接失败、5xx、超时；配置错误（`PROJECT_NOT_FOUND`/`ENV_NOT_FOUND`、schema 不匹配）不重试，直接 `error`。
4. 调度器现有 `error` 自动重试 1 次的行为保持不变；它产生新的 run（新 `run_uid`），不占用客户端幂等键。
5. `fail` 不自动重试；`replay` 必须显式触发并产生新 run，详情保留 `replay_of`。

### 7.4 保留期

check run 默认 90 天、diff 默认 30 天（`RUN_RETENTION_DAYS` / `RUN_DIFF_RETENTION_DAYS`），每日 03:30 清理。`run_uid` 一旦被清理，同 key 再请求返回 `410`（原 run 已不存在）。mock 的 HTTP/METHOD/MQ/CACHE 调用日志（含 Agent METHOD 命中）默认保留 90 天（`MOCK_LOG_RETENTION_DAYS` / `mock.logs.retention-days` 可配置），每日 03:30 自动清理（`MOCK_LOG_CLEANUP_CRON`，默认 `0 30 3 * * *`；`MOCK_LOG_CLEANUP_ENABLED` 可关闭），按 `MOCK_LOG_CLEANUP_BATCH_SIZE`（默认 1000）分批删除、每批独立事务且幂等；同一轮还会删除 `expires_at <= now` 的 `request_idempotency` claim（TTL 已过；有效租约和可重放响应始终带未来 `expires_at`，不会被误删，批量删除时再次校验 `expires_at` 以避开并发接管/回收）。只删除 `invocation_logs`（严格 `created_at < now - N 天`，恰好 N 天保留）与过期 claim，不删除 `activity_events`、规则、项目或版本数据。清理结果写入 `log_retention_runs` 审计（含 `deleted_idempotency_count` / `idempotency_batches` / `idempotency_cutoff`），可通过 `GET /api/maintenance/logs/retention` 查询、`POST /api/maintenance/logs/cleanup` 手动触发。mock 当前已验证运行库为 H2（默认）、PostgreSQL 16（`postgres` profile）、SQLite（`sqlite` profile）与 MySQL 8（`mysql` profile）。各库差异与限制见 §13 与 `docs/porting.md`。

### 7.5 mock HTTP 请求级幂等（opt-in，2026-12-10）

- **开关**：仅当请求显式携带 `Idempotency-Key` 时启用；无键请求完全走原有路径与响应契约。键最长 200 字符，包含控制字符时返回 `400 IDEMPOTENCY_KEY_INVALID`。
- **作用域**：`(project_id, environment, idem_key)`，环境为必填 `X-Mock-Env` 解析后的不可变 code（缺少该头时请求在入口已被 400 `MISSING_ENV` 拒绝），数据库唯一约束 `uq_request_idempotency_scope`。
- **指纹**：`method + 相对路径 + 原始 query + Content-Type + 声明 Content-Length + body`（null 分隔）的 SHA-256；body 与日志采样一致，最多读取 1MiB+1。同键不同指纹返回 `409 IDEMPOTENCY_KEY_REUSED`。
- **占位与租约**：执行前先 INSERT `request_idempotency` 占位并在独立事务提交。默认 TTL 24h（`MOCK_IDEMPOTENCY_TTL_HOURS`）、等待 5s（`MOCK_IDEMPOTENCY_WAIT_SECONDS`）、租约 90s（`MOCK_IDEMPOTENCY_LEASE_SECONDS`）、心跳 30s（`MOCK_IDEMPOTENCY_HEARTBEAT_SECONDS`）。持租约进程按 attempt 条件续租；进程崩溃、租约过期后，同键请求用条件 UPDATE 原地接管，`attempt` 递增。
- **完成与重放**：执行成功后保存 status、headers、body 并置 `completed_at`；同键重复请求直接重放，响应头 `X-Mock-Idempotent-Replay: true`，并带 `X-Mock-Idempotency-Attempt`。等待超时返回 `409 IDEMPOTENCY_IN_PROGRESS` + `Retry-After: 1`。重放/冲突/进行中不写调用日志，实际执行只写一条。
- **实例归属**：claim 的 `instance_id`（`MOCK_INSTANCE_ID`，缺省 `host:port`，≤128）记录最后持有或完成该 claim 的 mock 进程，在首次 claim、接管、回收过期完成行与完成写回时更新；旧库原地补列，历史行保持 `null`。该字段只用于观测与按实例过滤，不参与作用域、唯一性、指纹、租约或接管仲裁。管理员可只读查询 `GET /api/maintenance/idempotency/claims?instanceId=<id>&limit=<1..200>`，返回 attempt、租约、心跳、完成状态与 `instanceId`，不返回 `idemKey` / `fingerprint`。
- **边界**：claim 在项目/环境存在且非 production 之后才建立，项目/环境 404 与 production 403 不进入幂等；只覆盖 `/mock/**` HTTP 入口，METHOD/MQ/CACHE 不适用；完成状态更新与调用日志是两次提交，极端崩溃窗口仍可能重复副作用；过期 claim 随保留期任务清理，TTL 仍决定重放与回收窗口。
- **已验证**：MySQL 8 与 PostgreSQL 16 各起两个共享同库实例——同键并发只执行一次（另一实例重放且 trace 相同）、租约过期接管 `attempt=2`、完成后重复请求无第二次副作用；H2 默认路径 `scripts/verify-all.sh` 28/28。

---

## 8. 版本化

| 维度 | mock | check | 契约要求 |
|---|---|---|---|
| 规则内容 | 每条规则有版本历史：`GET /api/projects/{pid}/rules/HTTP_RULE/{ruleId}/versions`（实测 v1 “创建规则”），支持 detail/diff/rollback | `RuleVersion` 不可变，`draft/published/archived`；run 固定 `rule_version_id + spec_hash` | 双方 run 证据都必须固定版本号 |
| 配置快照 | 命中响应带 `X-Mock-Rule-Version`；命中日志存 `ruleVersionId/ruleVersion`（G7 已修复） | run 快照存 `mock_rule_id/mock_rule_version`，报告输出 `rule_versions[]` | 版本缺失/非法降级为 `unknown`，不影响 run 结论 |
| 契约本身 | — | — | 本文件 `contract_version` 进 run envelope；破坏性变更升 minor |
| mock 规则时效 | `expiresAt`，默认 24h（本项目用 `permanent=true`） | 无 | 长期回归场景必须显式 `permanent=true`，否则次日失效 |

---

## 9. 缺口登记（v0.3 状态）

| ID | 缺口 | v0.3 状态 | 剩余影响 |
|---|---|---|---|
| G1 | check 无 HTTP 数据源 | **已修复**：`http_json` + SSRF 防护 + 原生化 `QueryStream` | 无 |
| G2 | check 无 `project_code` 字段 | **部分修复**：`DataSource.project_code` 可选；run 不复制 | 跨 run 按项目聚合仍靠数据源关联 |
| G3 | `scenario_key` 无统一语义 | **已修复**：`Run.scenario_key`（可空、索引），可由 header/body 传入 | 唯一性由调用方解释，check 不强制 |
| G4 | trace 不落库 / 无全局 run id | **已修复**：`Run.run_uid` 唯一，`Run.trace_ids[]` 合并左右 mock trace | mock 仍无 run 概念 |
| G5 | run 详情依赖当前数据集列 | **已修复**：`ensure_run_columns` 快照优先，覆盖详情、diff.csv、legacy、replay | 数据源位置非法仍按安全策略 409 |
| G6 | 无 `Idempotency-Key` | **已修复**：24h、case+environment 作用域、预执行占位、DB 唯一约束 | 多 worker 崩溃恢复依赖 TTL 接管 |
| G7 | mock 命中日志无规则版本号 | **已修复**：mock 响应头 `X-Mock-Rule-Version`、日志 `ruleVersionId/ruleVersion`、check `mock_evidence.rule_versions[]` | 老日志与旧快照仍为 `unknown`，无法回溯补全 |
| G8 | run/diff 保留期有限 | **未变**：run 90 天、diff 30 天 | 长期审计需外部归档 |
| G9 | mock 无请求级幂等 | **已修复（opt-in）**：`Idempotency-Key`、唯一约束 claim、租约/心跳/attempt 接管、重放与 409、claim 实例观测与按实例查询、过期 claim 保留期清理 | 仅 `/mock/**` HTTP |
| G9 | run 列表缺版本号 | **已修复（2026-12-09）**：`/api/runs` 与 `/api/runs/page` 批量 join `RuleVersion`，直接输出 `rule_version_no/status` | 历史 run 无快照时两字段为 `null` |
| G10 | SQL 数据集空 whitelist 拒绝 | **未变**（SQL 路径） | HTTP 数据集不受此项影响 |

---

## 10. autotest 评估

**事实**

- 有完整 REST API：`/api/bootstrap`、`/api/{systems,domains,modules,environments,cases,scenarios,changes}`、`/api/runs`、`/api/runs/{id}`、`/api/runs/{id}/report`、`/api/runs/{id}/retry|cancel`。
- 有可执行模型：`Case.automation ∈ {http, postman, browser, manual}`，断言 `status/json/contains`，支持变量提取与场景串联；`RunInput` 支持 `caseIds/scenarioIds/parallel/retries/failFast`。
- 有报告模型：`run → results[] → capabilitySummary`，可导出 HTML/Markdown/JSON。
- 实测本机 8765 实例：51 cases、13 scenarios、172 runs，API 可用（只读探测）。

**结论**

- **能**承担“调用 mock / 调用 check API / 断言 / 出报告”的验收编排。
- **不能**直接承担“双数据源核对”：没有 `left/right dataset + diff` 模型；差异判定必须由 check 完成。
- 接入方式：autotest 负责执行上游断言并输出 run/report；check 负责数据核对；编排层按 §5.4 把 autotest `passed|failed|blocked` 映射为 check `pass|fail|error` 并合并到 canonical report。

**v0.2 决定**：M2 已用隔离实例完成真实接入验证（autotest run + check 两次判定 + 合并报告），不再停留在“仅核实能力”。

---

## 11. 后续必改（v0.3 之后）

1. **~~mock 证据版本化（G7）~~**：v0.3 已完成——mock 响应头/命中日志固定版本号，check 写入 run 快照并在 report 输出 `mock_evidence.rule_versions[]`。
2. **~~多 worker 幂等恢复~~**：**已实现（2026-12-09）**——claim 增加 `lease_expires_at` / `heartbeat_at` / `attempt`；执行线程按 `IDEMPOTENCY_HEARTBEAT_SECONDS` 续租，进程崩溃后租约过期即可被下一次同键请求用条件 `UPDATE` 原地接管，`attempt` 递增并写 run 审计 `takeover`；SQLite 与 PostgreSQL 迁移均补列与租约索引。`GET /api/idempotency/claims`（operator）按 `run_uid` 或最近时间窗口只读查询 attempt、租约、心跳与接管状态，不返回 `idem_key` / `fingerprint`。
3. **~~run 列表版本号（G9）~~**：**已实现（2026-12-09）**——列表单次批量 join `RuleVersion`，输出 `rule_version_no/status`，减少消费方逐条读详情；现有字段保持不变。
4. **~~证据留存（G8）~~**：**已实现（2026-12-09）**——run 90 天、diff 30 天；`DIFF_RETENTION_REQUIRE_ARCHIVE=1` 下先写 `archived_at` 再删除，含未归档 diff 的 run 整条跳过；`RETENTION_AUTO_ARCHIVE=1` 在每轮清理前调用归档导出，失败则整轮跳过并记录 `archive_failures` / `archive_error` / 审计与告警。`POST /api/archive/export` 与 `python -m app.archive` 输出与 §5/§6 对齐的 ZIP（`manifest.json`、`runs.csv`、`diffs.csv`、`mock_evidence.json`），支持 `run_ids`、日期窗、`case_id`、结论与触发方式筛选；mock 日志保留策略已核实（见 §7.4/§13）：默认 90 天、可配置、每日 03:30 自动清理、分批幂等、只删 `invocation_logs`、审计可查。
5. **~~前端录入~~**：**已实现（2026-12-09）**——dry-run 对话框提交 `scenario_key` / `environment`（由 `RunRequest` 承接）；run 详情展示场景、环境、`trace_ids`、规则快照与 `mock_evidence.rule_versions`，并提供按当前筛选或选中 run 的归档导出入口。数据源/数据集表单不新增契约未定义的字段，证据展示保持只读。

### 11.1 已完成的 v0.2 验收

- 单测/集成：`check-platform-http` 全量 pytest 通过（含并发同键、不同指纹、trace 提取、报告映射、迁移回填、源漂移可读）。
- 迁移：SQLite 原地加列 + 批量回填 `run_uid` + 回填后建唯一索引；PostgreSQL 共享 DDL 经 `column_ddl_for_dialect` 将 boolean 默认值转为 `FALSE`。
- M2：autotest 真实 run 通过；check pass/fail 各一次；6 个 trace 全部关联；报告与证据见 `evidence/m2-loop/`。

### 11.2 已完成的 v0.3 验收

- mock：命中响应头 `X-Mock-Rule-Version`；`InvocationLog.ruleVersionId/ruleVersion` 落库并随日志/CSV 返回；未命中不带版本；回滚产生新版本号。
- check：`http_json` 无条件读取 `X-Mock-Rule-Id` / `X-Mock-Rule-Version` 写入 `source_meta.left/right.meta.response`；报告 `mock_evidence.rule_versions`；缺失/非法降级 `unknown`。
- 测试：mock 3 个 Spring 集成用例；check `tests/test_mock_rule_version.py` 覆盖存在/缺失/非法/快照持久化/报告输出。

---

## 12. 复现与证据索引

所有命令均在 `/Users/evans/code/ai` 下执行；隔离实例已停止并清理（临时目录 `/tmp/closed-loop-p0`），关键产物见 `evidence/`。

| 文件 | 内容 |
|---|---|
| `evidence/00-environment.txt` | 仓库/分支/运行时/端口快照与源码事实 |
| `evidence/01-mock-project.txt` | 创建项目 `P0CL` 与默认环境 |
| `evidence/02-mock-rule.txt` | 创建 `GET /api/orders` 规则（permanent） |
| `evidence/03-mock-hit.txt` | 命中响应头 `X-Mock-Trace-Id` 与响应体 |
| `evidence/04-mock-logs.txt` | 命中日志 + `traceId` 精确过滤 |
| `evidence/05-check-http-datasource-rejected.txt` | **HTTP 数据源 400 拒绝**（G1） |
| `evidence/06-check-setup.txt` | 数据源/数据集/预览（SQLite 路径） |
| `evidence/07-check-run.txt` | fail run（2 差异）+ `diff.csv` |
| `evidence/08-check-pass-error.txt` | pass run 与配置期错误对照 |
| `evidence/09-check-runtime-error.txt` | error run（数据源漂移）+ 详情 409（G5） |
| `evidence/10-mock-miss-and-version.txt` | 未命中 `NO_RULE` 证据 + mock 规则版本列表 |
| `evidence/11-summary.txt` | 本轮执行摘要、P0 判定与清理结果 |
| `evidence/12-commands.txt` | 全流程可复核命令（启动/建项目/建规则/试跑/清理） |
| `evidence/artifacts/` | 隔离实例的 `check-platform.db`、mock H2 文件、两侧 SQLite fixture 与隔离日志 |
| `evidence/m2-loop/00-environment.txt` | M2 隔离拓扑、分支与端口守卫 |
| `evidence/m2-loop/01-mock.json` | M2 mock 项目/规则/日志 |
| `evidence/m2-loop/02-autotest-run.json` | autotest 真实 run 与断言结果 |
| `evidence/m2-loop/03-check-pass-run.json` / `04-check-fail-run.json` | check pass/fail 两次判定与 trace |
| `evidence/m2-loop/05-diff-fail.csv` | fail 场景 diff |
| `evidence/m2-loop/06-mock-logs.json` | 按 trace/run 关联的 mock 证据 |
| `evidence/m2-loop/07-report.json` / `08-report.md` | 合并报告 |
| `evidence/m2-loop/09-port-guard.txt` / `10-commands.txt` | 常驻端口未变、可复现命令 |
| `evidence/mock-mq-cache-agent.md` | MQ / Cache / Java Agent 不参与证据链的代码事实与结论 |
| `evidence/ui-archive/` | 归档导出入口与 run 详情证据卡片截图 |

M2 一键复现：

```bash
/Users/evans/code/ai/closed-loop/e2e/run_m2.py
```

关键事实复核命令（不依赖临时实例）：

```bash
grep -n 'CONTRACT_VERSION' /Users/evans/code/ai/check-platform-http/app/contract.py
grep -n 'run_uid\|RunIdempotency' /Users/evans/code/ai/check-platform-http/app/models.py
grep -n 'api_run_report' /Users/evans/code/ai/check-platform-http/app/main.py
```

---

## 13. 未做/未验证（如实记录）

- **已验证（2026-12-09）**：mock 的 `invocation_logs` 保留/清理策略——默认 90 天（`MOCK_LOG_RETENTION_DAYS` / `mock.logs.retention-days` 可配置），每日 03:30 自动清理（`MOCK_LOG_CLEANUP_CRON` 默认 `0 30 3 * * *`，可用 `MOCK_LOG_CLEANUP_ENABLED` 关闭），按 `MOCK_LOG_CLEANUP_BATCH_SIZE`（默认 1000）分批删除、每批独立事务、可重复执行；只删 `invocation_logs`，不删 `activity_events`/规则/项目/版本，审计写入 `log_retention_runs`。
- **已验证（2026-12-09）**：mock 四运行库——H2（默认）、PostgreSQL 16、SQLite、MySQL 8 均跑通 `scripts/verify-all.sh`（28/28）以及 LOB/trace/规则版本/活动审计/日志清理；PostgreSQL 的 LOB 列 `oid_columns=0`，SQLite 使用 WAL + 单连接串行化，调用日志在 SQLite 上加入调用方事务以避免 `SQLITE_BUSY_SNAPSHOT`。SQLite 旧库不支持 `ALTER COLUMN ... SET NOT NULL` / `DROP CONSTRAINT`，这两类迁移会跳过，新库由 `ddl-auto` 建表。MySQL 使用临时 `mysql:8.0` 容器验证：索引改为元数据探测后创建、旧约束用 `DROP INDEX`、可空性用 `MODIFY COLUMN`；Hibernate 的 `LONGVARCHAR` 在 MySQL 上先落为 64KB `text`，启动迁移扩为 `LONGTEXT`（实测 20 列）；`annotation_key` 因 `varchar(1024)` 超出 3072 字节索引上限，改用 `(768)` 前缀唯一索引。
- check 的 PostgreSQL 元数据库迁移与备份/恢复已在临时 `postgres:16-alpine` 验证（2026-12-07/08，见 check `README.md`）；默认 pytest 仍走临时 SQLite，生产预发环境建议再执行一次 `migrate` 验收。
- **已验证（2026-12-09）**：check `agg` / `checksum` 两种模式已在隔离实例实测——agg 预置差异场景 fail（3 组、metric_mismatch 5），同数据通过；checksum 左右差异 6（3 组校验和不一致 + 缺行），同数据 100 组全部一致；结论与 `full_diff` 口径一致。
- **已验证（2026-12-09）**：真实 PostgreSQL 数据源（临时 `postgres:16-alpine`、只读账号）已跑通 run + diff；与 SQLite 同数据对比，`diff_count`、`diff_stats`、`diff.csv` 行数与左右行数完全一致，相同数据 diff=0。
- **已验证（2026-12-09）**：mock 的 MQ / Cache / Java Agent **不参与**本闭环的 mock 证据链。代码事实：`MqService` 发布只返回 `PublishResponse(produced, replies)`，`CacheService` 只写 `CACHE` 日志，二者都不向调用方返回 trace；Java Agent 的 `POST /api/agent/hits` 由 `AgentController.hit()` 调用 `recordDetailed` 生成 trace 后仅落 `METHOD` 日志（响应丢弃），且该路径不写 `ruleVersionId/ruleVersion`。只有 HTTP 命中在响应头返回 `X-Mock-Trace-Id` / `X-Mock-Rule-Id` / `X-Mock-Rule-Version`，check 才能把它们写入 `trace_ids` 与 `mock_evidence.rule_versions`。详见 `evidence/mock-mq-cache-agent.md`。
- **已验证（2026-12-09）**：控制台归档导出入口与 run 详情证据卡片截图见 `evidence/ui-archive/runs-list-archive-export.png`、`evidence/ui-archive/run-detail-evidence-card.png`。
