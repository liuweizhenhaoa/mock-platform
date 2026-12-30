# TradeAgent 端到端验证闭环 · 总契约（closedloop-v1.4）

- 契约版本：`closedloop-v1.4`（R5 统一编排入口+环境引导落地，2026-12-15；继承 v1.3 全部冻结条目）
- 状态：**全部核心链路已实现**（R2 场景驱动、R3 自动校验、R4 反馈回流、R5 统一入口+环境自检/引导）；标注【提案】的条目为未实现增量，不影响闭环运行。
- 上游契约：check-platform `docs/contract/closed-loop.md`（`contract_version = "v0.3"`，Mock⇄Check⇄autotest 三方，已落地）。**本契约继承 v0.3 全部字段与语义，不修改、不覆盖**；v0.3 仍是 check canonical report 的唯一事实源。本契约的增量是：把 TradeAgent 纳入为第四方、冻结四方拓扑与批次流转、定义 Check 差异→Mock 场景的反馈格式（新约定）、定义四类场景重放目录与统一编排入口约定。
- 事实源原则：凡标注【现有】的字段/端点/行为均以代码或运行实例实测为准，证据见 §11；后续轮次改动必须保持向后兼容，破坏性变更只记提案（§9）。

## 修订记录

| 版本 | 日期 | 轮次 | 变更摘要 | 兼容性 |
|---|---|---|---|---|
| closedloop-v1.0 | 2026-12-15 | R1 | 初版：四方拓扑、标识/批次、链路 A/B/C/D 契约、四类场景目录、错误与重试约定；继承 check v0.3 | 新增文档，无代码变更 |
| closedloop-v1.1 | 2026-12-15 | R2 | ① 新增 §7.6 场景驱动入口 `run_trade_scenarios.py`（已实现）与场景报告 schema；② §3.4 pay-timeout errorCode 按实测+源码纠正为 INTERRUPTED（原「PAY_TIMEOUT 类」为推测）；③ §3.5 日志 API 补列 tradeBatch/ruleId/headerName/headerValue 筛选参数（现有能力，R1 漏列）；④ §8 S1–S4 现状更新为已具备（R2 编排落地）；⑤ §4.1 50200 信封补 R2 实测证据（pay-balance 探针：code=50200、data.errorCode=INSUFFICIENT_BALANCE、mockRuleId=150）；⑥ §4.2 新增「支付直通与关单保护语义」注（placeholder=true 同步直通已付、payment/close 已付保护、trade/close 仅关未付子单、退款 40902 先于 40907、/refund 缺 refundStatus 兜底 SUCCESS——均为 R2 实测+源码确认的现有行为成文）。原因：R2 实测发现 N2 旧断言（code=0）与当前克隆 jar（12-13 构建）不符，契约以运行实例为准冻结 50200 口径；S2.payclose 首跑发现支付同步直通，按实测纠正编排断言 | 全部为新增/事实纠正，无破坏性变更；v1.0 原件备份 backup/round-2/closedloop-iteration/docs/契约.v1.0.md |
| closedloop-v1.2 | 2026-12-15 | R3 | ① 新增 §7.7 自动校验入口 `check_trade_batch.py`（已实现）与校验报告 schema，§7.6 场景入口集成自动 Check（--skip-check 可关）；② §4.4 补列现有批次对账能力：`params.min_rows` 逐 run 护栏覆盖（runner.py:699-721，调用方显式传预期行数，绝不从结果反推）——**B10 以现有能力解决，case 3 发布版 min_rows=123 全量护栏保持不变**；③ §2.2/§4.5 事实纠正：当前构建 `_bind_requested_batch`（runner.py:615-651）会把 X-Check-Batch/body.batch_no 注入两侧数据集参数（两侧均声明 batch_no 时），v1.1「仅 params.batch_no 显式传入才渲染 SQL」表述不完整；④ §4.5 更新 e2e 现行做法（全量对账只传 X-Check-Environment——X-Check-Batch 会被当前构建注入两侧 SQL 收窄数据，全量 run 携带必被 min_rows=123 护栏判 fail，run 83 实测教训；批次标记+收窄由独立批次对账 run 承担，run.batch_no 落值，B14 打通）并补 case 4 批次孤儿探针与数据集 preview 口径；⑤ §8 S1–S4 Check 校验现状更新（批次对账+逐单预期比对已落地）。原因：R3 走查发现 Check 已内建 min_rows 覆盖与批次注入（探针 run 71 实证 8/8 行 pass），优先复用现有能力而非新建 case/改发布版；check 仓库过时文档段落（X-Check-Environment 兜底）同步修订 | 全部为新增/事实纠正，无破坏性变更；case 3/4 发布版与数据集零改动；v1.1 原件备份 backup/round-3/closedloop-iteration/docs/契约.v1.1.md |
| closedloop-v1.3 | 2026-12-15 | R4 | ① §5 反馈信封与翻译层落地（B1）：新增 §5.4 反馈入口 `feedback_loop.py`（CLI + 场景入口集成），消费 check-<batch>.json（recon.diffs/orphan/逐单预期）与 scenarios-<batch>.json（失败场景），产出 closedloop-feedback-v1 信封 + 修复待办（JSON/Markdown）+ seed 格式 mock 场景提案文件；② §5.1/§5.2 扩展 diff_type 词表（expectation_mismatch/expectation_absent/scenario_failure/guard_fail/orphan_diff，覆盖 R3 校验输出——原表只覆盖 Check recon diffs）；③ §5.3 应用流程收紧：闭环反馈应用**只允许 rule_create（只增不改）**，显式 `--apply` 才落地，PUT 改写已有规则在闭环编排中禁用（平台能力保留）；应用后必须运行时探针验证（带场景头命中新规则 + 无头请求仍命中基础规则）；④ §7.6 新增第 5.5 步：场景入口失败时自动生成反馈提案（--skip-feedback 可关，默认只提案不应用）；⑤ 新场景键经 TradeAgent 端到端重放受 B13 白名单限制（现有四值），白名单外新键先以 Mock 运行时直连重放验证，白名单扩展属增量提案。原因：R3 已把 diffs/逐单结果落成机器可读产物，R4 按 §5 提案实现翻译器；受控演示用合成失败报告（明确标注 synthetic），不改任何现有共享数据 | 全部为新增/提案落地，无破坏性变更；v1.2 原件备份 backup/round-4/closedloop-iteration/docs/契约.v1.2.md |
| closedloop-v1.4 | 2026-12-15 | R5 | ① §7.4 统一编排入口落地（B3 收口）：`autotest/scripts/closedloop.sh`（薄包装 `closedloop.py`）一条命令完成 环境健康预检→Mock 规则确保（造数）→TradeAgent 四类场景交易驱动→Check 自动校验→汇总报告（summary-<batch>.json/md，含通过项/差异明细/反馈提案路径），默认 all（S1–S4 共 9 子链），`--scenario S1|S2|S3|S4 [--s4-key …]` 单场景一键重放，`--with-radar` 可选追加 Radar smoke（同逻辑批次）；输出目录稳定 `artifacts/closedloop/<batch>/`；实现为包装 §7.6 场景入口（R2 决策 D1 复用现有引擎），命令形态由 R1 提案的 `closedloop run/replay/feedback` 子命令简化为单命令+flags（决策 D-R5-1，理由见 §7.4）；② 新增 §7.8 环境自检与引导（B4 收口）：`closedloop_env.py --check`（四系统健康+拓扑审计，三态退出码）与 `--bootstrap`（只启动缺失组件、绝不重启在跑服务；转发器从保全源码恢复、目标 IP 动态解析），/tmp 脆弱资产保全与恢复指引成文（autotest/docs/closedloop-environment.md）；③ §2.2 B5 Radar 段收口注：run_regression.py 原生支持 --batch（batchNo 落 run），e2e 与 closedloop --with-radar 均传逻辑批次，Radar 段批次贯通以编排层口径收口（PB*/RB* 为单据级业务批次，双键关联约定不变）；④ §7.5 B12 决策成文：统一编排以脚本层收口（closedloop.py），Radar backend 原生 mock/check 步骤类型保持提案不实现（需重建镜像+重启、危及 76 条回归资产，违反零重启口径）；⑤ §10/§11 对照与证据更新。原因：R2–R4 已把造数/驱动/校验/回流全部脚本化，R5 按任务书做统一包装与环境收口，零服务重启、四系统引擎零改动 | 全部为新增/提案落地，无破坏性变更；§7.2 e2e、§7.6 场景入口、§7.7 校验入口命令与语义完全不变；v1.3 原件备份 backup/round-5/closedloop-iteration/docs/契约.v1.3.md |

---

## 1. 范围、参与方与运行拓扑

### 1.1 业务域事实（重要纠偏）【现有】

TradeAgent 的真实业务域是**电商交易：询价/创单/支付/发货/确收/关单/退款/退货/物流回调**，不是证券行情域。代码中不存在行情、对手方报价、资金账户、持仓接口（全仓走查确认）。任务目标中的「行情/对手方报价/订单回执/资金持仓」按如下映射落到真实域（决策 D1，见迭代日志）：

| 目标概念 | 真实域对应 |
|---|---|
| 行情/对手方报价 | 商品询价 `POST /api/trade/quote`（报价单 quoteNo、unitPrice、promotionAmount） |
| 下单 | `POST /api/trade/create`（主子单、幂等键） |
| 订单回执/成交回报 | 支付网关响应 + `POST /api/callback/pay` 回调 + `payment_record` 流水 |
| 资金持仓一致 | Check 对账：`trade_order / payment_order / payment_record / refund_order` 四表金额与状态一致（case 3/4） |
| 撤单 | `POST /api/trade/close` + `POST /api/payment/close` |
| 部分成交 | 部分退款（子单部分金额、splitPolicy 拆分） |
| 异常行情 | 支付网关异常场景（`X-Mock-Scenario`：pay-timeout / pay-5xx / pay-duplicate / pay-balance） |

### 1.2 四仓库与职责【现有】

| 系统 | 仓库 | 技术栈 | 职责 |
|---|---|---|---|
| TradeAgent | `/Users/evans/code/person/TradeAgent` | Java 21 / Spring Boot 3.2.5 单模块 Maven（DDD 分层） | 交易主流程；出站支付网关可切 placeholder/mock/remote |
| Mock | `/Users/evans/code/ai/mock-platform` | Java 17 / Spring Boot 3.3.5，H2 文件库 | HTTP 规则 mock（另有 METHOD/MQ/CACHE 能力，**不参与闭环证据链**） |
| Check | `/Users/evans/code/ai/check-platform` | Python 3.12 / FastAPI / SQLAlchemy / SQLite 元数据库 | 双数据源对账（sql / http_json），差异判定事实源 |
| 自动化（RegressRadar） | `/Users/evans/code/ai/autotest` | Python FastAPI + Vue，standalone 用 PostgreSQL | 用例/场景编排执行、断言、报告；四系统 e2e 驱动脚本所在地 |

### 1.3 当前运行实例与端口（2026-12-15 实测）【现有】

| 实例 | 端口/地址 | 形态 | 健康端点 | 实测 |
|---|---|---|---|---|
| TradeAgent 测试克隆 `trade18080` | 宿主 `0.0.0.0:18080` | docker（python:3.12-slim + 挂载 JDK21 + `target/trade-0.1.0.jar` 只读），`SPRING_PROFILES_ACTIVE=dev`，MySQL `trade` 库，Redis/MQ/风控关闭 | `GET /actuator/health` → `{"status":"UP"}` | UP |
| Mock 隔离克隆 `trade-mock-clone` | docker 网络 `trade-e2e` 内 `192.168.148.3:8081`（**无宿主端口映射**） | docker，jar 副本 `~/data/mock-platform-clone/releases/<id>/mock.jar`（`current` 指向当前版本），H2 数据 `~/data/mock-platform-clone/data/mockdb.mv.db`，Linux JRE `~/data/mock-platform-clone/jre/`，`MOCK_AUTH_ENABLED=false` | `GET /api/ready`、`GET /api/health` | UP |
| Mock 宿主转发器 | 宿主 `127.0.0.1:8081`（实测 `lsof` 只绑回环） | `python3 mock-platform/scripts/mock-forward.py`（TCP 转发 → 192.168.148.3:8081；pid/日志写 `~/data/mock-platform-clone/forward.{pid,log}`），**常驻进程，勿动** | 经转发 `/api/health` → `{"status":"UP","service":"mock-platform","projects":2}` | UP |
| Check | 宿主 `127.0.0.1:8000` | `python -m app.serve`（cwd=check-platform 仓库） | `GET /healthz` → `{"ok":true}` | UP |
| Radar standalone | 宿主 `127.0.0.1:8767` → 容器 8765 | docker compose（api+db PostgreSQL） | `GET /api/health` → `{"status":"ok","mode":"standalone","worker":true}` | UP |
| Radar 演示靶 | `127.0.0.1:8766` | `scripts/demo_target.py`（单测/演示用，与 TradeAgent 闭环无关） | — | UP |
| MySQL（trade 库） | 宿主 `3306`（OrbStack 容器） | TradeAgent dev 数据源与 Check 只读对账共用 | — | 在用 |
| Mock 前端 dev | `127.0.0.1:5173` | vite dev（常驻，勿动） | — | UP |

TradeAgent 仓库默认端口是 `48080`（`application.yml` `SERVER_PORT` 可覆盖）；**闭环一律使用 18080 测试克隆**。TradeAgent 实盘/生产配置只读不改；`prod` profile 有 remote-strict 启动守卫（指向本地 mock 会启动失败），构成生产安全边界。

### 1.4 调用拓扑（文字图）【现有】

```
e2e 驱动/编排（宿主脚本）
  ├─→ Radar 8767 ──(环境 baseUrl=http://host.docker.internal:18080)──→ trade18080
  ├─→ Mock 管理 API：宿主 8081 ─(mock-forward.py)→ trade-mock-clone:8081
  ├─→ TradeAgent 18080（造数/业务调用，注入 X-Trade-Batch）
  └─→ Check 8000（dry-run / report）

trade18080
  ├─ 支付网关(mode=mock)：{TRADE_PAYMENT_BASE_URL}/mock/trade/{pay|refund|query|close}
  │    容器内 localhost:8081 ─(/etc/hosts 克隆: localhost→0.250.250.254 OrbStack 宿主网关)
  │    ─→ 宿主 mock-forward.py:8081 ─→ trade-mock-clone:8081
  ├─ MySQL：host.docker.internal:3306/trade（读写，dev 账号）
  ├─ Check 联动：GET {check-base}/api/runs?limit=1（ops/reconcile 用，失败回退 host.docker.internal）
  └─ MQ rest 总线（可选，克隆实例已关 TRADE_MQ_ORDER_EVENT_ENABLED=false）：
       POST {8081}/api/mq/topics/{topicId}/publish?environment=dev（project-id=6, topic=trade.order.created）

Check 8000
  └─ 对账数据源 trade-mysql：mysql+pymysql://check_ro@127.0.0.1:3306/trade（只读账号，四表白名单）
```

关键环境文件（脆弱点，已快照到 `reports/round-1/`）：
- `/tmp/trade-hosts-clone`：trade18080 的 `/etc/hosts` 克隆（localhost/host.docker.internal → 0.250.250.254）。
- `/tmp/mock-clone-data/`：**已迁出**（2026-12-21）。mock 克隆的 jar、H2 数据与 Linux JRE 现在在 `~/data/mock-platform-clone/`（`releases/`+`current`、`data/`、`jre/`、`backups/`），断点 B4 的「数据在 /tmp，重启有丢失风险」已消除；`deploy-clone-container.sh --migrate-data` 就是当年那次搬迁的入口。
- `/tmp/wb_round2/mock-forward.py`：转发器源码曾只存在于此目录，目录被清理后进程仍在跑但源码已无法找回；现已在 `mock-platform/scripts/mock-forward.py` 落仓（纯 TCP 转发，保留浏览器 `Origin`），恢复命令见该文件头注释。
- trade18080 的部署命令**不在任何仓库**（docker inspect 快照见 `reports/round-1/docker-inspect.json`）；mock 克隆重建有 `mock-platform/scripts/deploy-clone-container.sh`。

---

## 2. 标识、批次与 ID 约束

### 2.1 标识体系（继承 v0.3 §3，冻结）【现有】

| 标识 | 形态 | 生成方 | 约束与语义 |
|---|---|---|---|
| 逻辑批次号 `batch` | `E2E-{env}-{yyyyMMdd}-{seq}` | 编排方 | ASCII ≤100；seq 建议 3 位或 HHMMSS；重跑生成新批次不复用（autotest `docs/batch-numbering.md`） |
| 业务批次号 | `OB\|RB\|PB` + SHA-256(env\|sellerId\|seed) 前 30 位大写 hex | TradeAgent `BatchNoGenerator` | seed 优先级 `IDEM\|{idempotentKey}` → `OUT\|{outBizNo}` → `NO\|{fallbackNo}`；同幂等键同批次 |
| `X-Trade-Batch` | 请求头 | 调用方注入 | TradeAgent 入站头 > body.batchNo > 自动生成；原样落库 `payment_order.batchNo`/`refund_order.batchNo` 并透传网关与 mock 日志 |
| `X-Trace-Id` | 请求头 | TradeAgent 出站 | mock 记录为 clientTraceId |
| `X-Mock-Trace-Id` | mock 命中响应头 | mock | `tr-<8位>-<5位>` ≤40 字符；一次调用一个；未命中 404 也带 traceId |
| `X-Mock-Rule-Id` / `X-Mock-Rule-Version` | mock 命中响应头 | mock | 命中规则 id 与当时最新版本号（回滚产生新版本号）；未命中不带版本 |
| `run_uid` | 32 位 UUID hex | Check | 一次核对执行的全局唯一键；外部优先用它而非自增 run_id |
| `scenario_key` | `^[A-Za-z0-9_.:-]{1,128}$` 可空 | 调用方 | 业务标签，非唯一键；最新结果按 scenario_key+environment 取最新 created_at |
| Radar `run.id` | 32 位 hex | Radar | 一次编排执行；`batchNo` 字段存逻辑批次 |
| `project_code` | `[A-Za-z0-9_-]{1,64}` | mock | 闭环固定 `trade`（克隆库 projectId=6），环境 `dev`（environmentId=3） |

### 2.2 批次流转（冻结）【现有】

| 环节 | 批次写法 | 载体 |
|---|---|---|
| e2e/编排 | 逻辑批次 | 脚本变量、报告标题 |
| TradeAgent | 逻辑批次（注入）或 OB/RB/PB（自动） | `X-Trade-Batch` 头 / 单据 batchNo 列 |
| mock | 只记录透传值，不生成 | 调用日志 requestHeaders/requestBody 可筛 |
| Check | **不自动读 X-Trade-Batch**。批次进 SQL 有两条等价路径（当前构建实测，v1.2 纠正）：① `params.batch_no` 显式传入；② `X-Check-Batch` 头或 body.batch_no —— `_bind_requested_batch`（runner.py:615-651）在**两侧数据集均声明 batch_no** 时把该值注入两侧参数（单侧支持则保持全量并在 batch_scope 说明原因）。run 标记字段相互独立（`app/main.py` `_run_scope`）：`run.environment ← X-Check-Environment 头或 body.environment`；`run.batch_no ← X-Check-Batch 头或 body.batch_no`。**旧文档所述「X-Check-Environment 兜底写 batch_no」已被当前构建有意移除**（防止「run 标了批次但两侧 SQL 仍读全表」的误导；R3 已同步修订 check 仓库 docs/trade-mysql-reconciliation.md §4 过时段落） | `Run.batch_no` / `Run.environment` |
| Radar | `POST /api/runs` 的 `batchNo`；runner 自动给请求注入 `X-Trade-Batch: {{run.batchNo}}` | `Run.batchNo` |

**契约要求**：一次闭环执行全链路使用同一逻辑批次；Check 按批次对账时传 `params.batch_no`（或 `X-Check-Batch`，两侧数据集均支持时等价注入），并以 `params.min_rows` 显式传该批次预期行数覆盖全量护栏（见 §4.4/§4.5，B10 已以现有能力解决）。**B5 收口（v1.4，R5）**：四段批次贯通全部落地——Mock 段（R2：X-Trade-Batch 全请求透传+tradeBatch 日志筛选）、Check 段（R3：批次 run batch_no+environment 双标记）、Radar 段（R5：`run_regression.py --batch` 原生支持 batchNo 落 run，e2e 与 `closedloop.py --with-radar` 均传逻辑批次，runner 自动注入 X-Trade-Batch）。Radar 套件单独运行（不传 --batch）时 run.batchNo 为 make_batch 生成的独立逻辑批次、单据带各自业务批次（PB*/RB*），全链路按批次检索需以逻辑批次+单号双键关联——**编排层约定：凡属闭环执行的 Radar run 必须由编排入口传同一逻辑批次**（run_regression.py 手工单独运行时显式 `--batch <逻辑批次>`）。

### 2.3 TradeAgent 入参 ID 长度约束（冻结，防 40906/40000）【现有】

来源 `TradeDtos.java` jakarta validation（行号见 §11）：

| 字段 | 上限 | 备注 |
|---|---|---|
| env | 16 | 如 dev/test |
| sellerId / userId | 32 | **造数随机后缀必须短**：历史 39 字符 userId 触发 40906（`seed_n2_mock_scenarios.py:89` 已注明） |
| outOrderNo / outPaymentNo 等外部单号 | 64 | |
| skuId / productId | 64 | e2e 每轮用独立 SKU（`SKU-E2E-<批次尾16位>`）避免 40910 库存不足 |
| skuName / productName | 256 | |

---

## 3. 链路 A：Mock 造数 → TradeAgent 输入

### 3.1 Mock 规则数据模型（造数格式）【现有】

层次：`Project(code) → Environment(code, production) → HttpMockRule`。规则请求体（`HttpRuleRequest.java`，seed 文件同构）：

| 字段 | 类型/取值 | 说明 |
|---|---|---|
| name / method / path | string，必填 | path 支持段级 `*`、`**`、`{var}`；method 支持 `ANY` |
| environmentId | long | 管理 API 创建时必带（seed 脚本先按 code 解析 id） |
| matchHeaders / matchQuery | Map<string,string> | 精确匹配；**API 返回时 matchHeaders 序列化为 JSON 字符串**（seed 脚本已做兼容解码） |
| bodyMatchType / bodyMatchValue | NONE/EXACT/CONTAINS/JSON | JSON 值 `"*"` = 字段存在即可 |
| matchBody | `[{path:"order.amount",operator:"equals/notEquals/gt/gte/lt/lte/regex/exists",value}]` | AND 组合 |
| matchConditions | `[{source:"HEADER/QUERY/BODY",field:"$.order.amount",operator:"equals/notEquals/contains/regex/exists/notExists",value}]` | 高级匹配 |
| statusCode / contentType / responseBody / responseHeaders | int / string / string / Map<string,List<string>> | 静态响应 |
| delayMs | 0..60000 | 延迟（pay-timeout 用 8000 制造客户端超时） |
| priority | int，大者优先 | 场景规则 100 > 基础规则 0；同优先级精确段多者优先 |
| enabled | bool | |
| permanent / expiresAt | bool / ISO8601 | **不传 permanent=true 默认 24h 过期**；长期回归规则必须 permanent=true。API 响应不回显 permanent 字段，以 `expiresAt=null` 判定永久（实测 68-71/147-150 均为 null） |
| responseSequence | `{mode:"last"\|"loop",steps:[{statusCode,contentType,responseBody,responseHeaders,delayMs}]}` | 第 N 次调用返回不同结果；计数器内存态，可 `POST /api/http-rules/{id}/sequence/reset` 重置 |
| sourceIps / targetHost | string | 来源 IP/CIDR 限制；targetHost 供 agent 出站拦截（闭环不用） |

响应模板变量（`ResponseTemplateRenderer.java`）：`{{random.uuid}}`、`{{random.int:a:b}}`、`{{now}}`、`{{seq}}`、`{{request.method/path/body/query.x/header.x/pathvar.x}}`。无动态脚本。

**造数 seed 文件格式**（`mock-platform/scripts/seeds/*.json`，冻结为闭环造数入口格式）：

```json
{
  "description": "…",
  "projectCode": "trade",
  "environmentCode": "dev",
  "rules": [
    {
      "name": "支付下单 /pay",
      "method": "POST",
      "path": "/pay",
      "bodyMatchType": "JSON",
      "bodyMatchValue": "{\"orderNo\":\"*\"}",
      "responseBody": "{\"success\":true,\"code\":\"SUCCESS\",\"gatewayTradeNo\":\"PGW-{{random.uuid}}\",\"payUrl\":\"https://mock.local/pay\"}"
    }
  ]
}
```

场景规则示例（异常场景，`trade-payment-exception-rules.json`）：真实路径 `/pay` + `matchHeaders:{"X-Mock-Scenario":"pay-timeout"}` + `priority:100` + `enabled:true` + `permanent:true` + `delayMs:8000`。**不带场景头时基础规则应答，场景默认不激活**——这是场景重放的核心机制。

### 3.2 Mock 运行时入口（TradeAgent 消费侧）【现有】

```http
POST {base}/mock/{projectCode}/{path}     # TradeAgent 固定 /mock/trade/{pay|refund|query|close}
X-Mock-Env: dev                            # 必填：缺失 400 MISSING_ENV；未知 code 404 ENV_NOT_FOUND
X-Trade-Batch: <逻辑批次>                   # 透传落日志
X-Trace-Id: <trace>
X-Mock-Scenario: <场景键>                   # 可选，触发场景规则（§3.4）

→ 命中：200/规则配置状态码；响应头 X-Mock-Trace-Id / X-Mock-Rule-Id / X-Mock-Rule-Version / X-Mock-Match-Mode(exact|fallback) / X-Mock-Delay-Ms；规则用 X-Mock-Case 头条件**命名**了 Case 时另回显 X-Mock-Case（只要求该头存在、或写成 `*` 的规则不回显，配置下发与工作台判定同一处实现）；命中快照的 `lastCaseClaimed` 按回答规则自己的读法判定——legacy 头条件是大小写不敏感的**包含**，结构化 `equals` 是整值相等，所以 `X-Mock-Case: my-declined-2` 命中 legacy `declined` 规则算已认领
→ 未命中：404，body {"matched":false,"missReason":"NO_RULE|ENV_NOT_FOUND|PROJECT_NOT_FOUND|HEADERS_MISMATCH|QUERY_MISMATCH|BODY_MISMATCH|BODY_INVALID|BODY_TOO_LARGE","traceId":…}
→ production 环境：403（安全边界）
→ opt-in 请求级幂等：带 Idempotency-Key 时同键重放（X-Mock-Idempotent-Replay:true），同键不同指纹 409（v0.3 §7.5）
```

body 匹配为偏好式：orderNo/refundNo 存在时须匹配；仅 body 不匹配时回退同规则并带 `X-Mock-Match-Mode: fallback`。

### 3.3 支付网关报文契约（TradeAgent ⇄ Mock，平铺 JSON、**无 {code,message,data} 信封**）【现有】

出站请求体（`AbstractHttpChannelGateway.java:99-181` 实测）：

| 操作（路径） | 请求体字段 |
|---|---|
| pay（/pay） | paymentOrderNo, orderNo, payMethod, amount, currency, subject, notifyUrl, idempotentKey, batchNo |
| query（/query） | paymentOrderNo, gatewayTradeNo, outTradeNo, batchNo |
| close（/close） | paymentOrderNo, gatewayTradeNo, reason, batchNo |
| refund（/refund） | paymentOrderNo, gatewayTradeNo, refundNo, amount, currency, reason, idempotentKey, batchNo |
| refund-query（**复用 /query 规则**） | refundNo, gatewayRefundNo, batchNo |

成功响应（基础规则，`seeds/trade-payment-contract-rules.json`）：

| 路径 | 响应体 |
|---|---|
| /pay | `{"success":true,"code":"SUCCESS","gatewayTradeNo":"PGW-<uuid>","payUrl":"https://mock.local/pay"}` |
| /refund | `{"success":true,"code":"SUCCESS","refundStatus":"SUCCESS","gatewayRefundNo":"PGR-<uuid>","refundNo":"RF-<uuid>"}` |
| /query | `{"success":true,"code":"SUCCESS","paid":true,"status":"SUCCESS","gatewayTradeNo":"PGW-<uuid>","refundStatus":"SUCCESS","gatewayRefundNo":"PGR-<uuid>"}` |
| /close | `{"success":true,"code":"SUCCESS","closed":true}` |
| /refund-query（契约） | `{"success":true,"code":"SUCCESS","refundNo":"RF-<uuid>","refundStatus":"SUCCESS","gatewayRefundNo":"PGR-<uuid>"}` |

失败响应：`{"success":false,"errorCode":"<码>","errorMessage":"<文案>"}`。TradeAgent 侧成功判定读 `success`/`code` 字段并兼容 snake_case（`GatewayHttpSupport.success/text`）；**网关单号每次调用用 `{{random.uuid}}` 渲染，重复调用可区分**。

mock 证据回填：TradeAgent 解析命中响应头并透出到支付响应 `data.mockRuleId / mockDelayMs / mockTraceId`（`GatewayHttpSupport.java:42-48`、`TradeDtos:306-311`）——这是链路 A→B 的证据贯通点。

> 实测差异（断点 B8）：克隆库现有基础规则 68-71（/pay /refund /query /close），seed 契约文件中的第 5 条 `/refund-query` 规则未建；因网关复用 /query，运行不受影响。R2 用 `update-trade-payment-contract-rules.py --dry-run` 核对后再决定是否补齐。

### 3.4 异常场景目录（X-Mock-Scenario，冻结现有四值）【现有】

TradeAgent 入站头 `X-Mock-Scenario` 经白名单过滤（`MockScenarioHeaderFilter.java:35-36`，仅下列四值）后透传网关；入站头优先于全局配置。

| 场景键 | mock 规则（克隆库实测 id） | mock 行为 | TradeAgent 预期结果 |
|---|---|---|---|
| pay-timeout | 147（/pay, prio 100, delay 8000） | 延迟 8s > 网关 5s 超时（`trade.payment.timeout-seconds=5`） | 支付单 `data.status=FAILED`，外层 `code=50200`，**errorCode=INTERRUPTED**（网关超时合成 `{"matched":false,"reason":"INTERRUPTED"}`，`AbstractHttpChannelGateway.java:255`；N2 12-12 实测同值）；耗时约 5s（断言区间 4500–15000ms） |
| pay-5xx | 148（/pay, statusCode 503） | `{"code":"GATEWAY_5XX","message":"mock upstream 5xx"}` | FAILED / code=50200 |
| pay-duplicate | 149（/pay） | `{"success":false,"errorCode":"DUPLICATE_PAYMENT","errorMessage":"重复支付"}` | FAILED / code=50200，errorCode=DUPLICATE_PAYMENT |
| pay-balance | 150（/pay） | `{"success":false,"errorCode":"INSUFFICIENT_BALANCE","errorMessage":"余额不足"}` | FAILED / code=50200，errorCode=INSUFFICIENT_BALANCE |

历史遗留：旧模板规则 72-75 挂在 `/templates/*` 且 enabled=false（不可达，12-13 报告断点），已被 147-150 取代；旧规则保留未删（符合「不删除现有数据」）。新增场景键需同步扩展 TradeAgent 白名单（向后兼容的增量变更，R2 提案，断点 B13）。

共存说明（R21）：平台新上的「场景切换」（`mock_scenarios` 实体 + 无头请求注入 `X-Mock-Case`）与本节冻结的 `X-Mock-Scenario` 请求头是**两套并存机制**，互不替代：本节四值白名单、过滤器与规则 147–150 的匹配条件均未改动；场景注入只写 `X-Mock-Case`，不会合成 `X-Mock-Scenario`，trade 闭环断言不受影响。见 DEVELOPMENT.md §3.16。

### 3.5 Mock 管理 API（造数/重放操作面）【现有】

Base：宿主 `http://127.0.0.1:8081`（经转发器到克隆）。克隆 `MOCK_AUTH_ENABLED=false` → local 单用户模式（`GET /api/auth/me` 返回 `mode:"local"` 免登录）；认证实例需 `POST /api/auth/login {username,password}` 取 Cookie。

| 方法+路径 | 用途 |
|---|---|
| GET /api/ready、/api/health | 就绪/健康（e2e 用 ready，status=READY） |
| GET /api/projects | 项目列表（闭环取 code=trade，克隆库 id=6） |
| GET /api/projects/{pid}/environments | 环境列表（dev → id=3） |
| GET/POST /api/projects/{pid}/http-rules | 列/建规则（POST 体=§3.1 字段+environmentId；201 返回含 id） |
| PUT /api/http-rules/{ruleId} | 更新规则（**产生新版本**，命中头 X-Mock-Rule-Version 贯通到 Check 报告） |
| DELETE /api/http-rules/{ruleId} | 删除（入回收站，可 restore；闭环禁用删除，只启停） |
| POST /api/http-rules/{id}/clone | 克隆（默认停用） |
| GET/POST /api/http-rules/{id}/sequence[/reset] | 序列状态/重置 |
| POST /api/projects/{pid}/rules/HTTP_RULE/{rid}/enable\|disable | 启停 |
| POST /api/projects/{pid}/emergency-stop\|restore | 一键全停/恢复（应急）；restore 可选 body `{httpRuleIds,methodRuleIds}` 用于历史无明细记录的确认式批量解除 |
| GET /api/projects/{pid}/logs?type=HTTP&matched=&traceId=&tradeBatch=&ruleId=&headerName=&headerValue=&environment=&path=&page=&size= | 命中证据（§6 schema，v0.3 §6）；**tradeBatch 参数支持按逻辑批次检索全链路 mock 调用**（B5 批次贯通的检索入口，LogController.java:38-51） |
| GET /api/projects/{pid}/rules/HTTP_RULE/{rid}/versions、POST …/rollback | 版本/回滚 |
| GET /api/projects/{id}/export、POST /api/import/dry-run、/api/import/execute | 项目级导出/导入（multipart，先预览后执行） |
| POST /api/environments/{id}/clone、/api/projects/{id}/clone | 环境/项目克隆 |

**幂等造数脚本（现有，冻结为造数入口）**：
- `mock-platform/scripts/seed-trade-payment-exception-rules.sh`：按 method+path+matchHeaders 判重，只补缺失、不改已有；`DRY_RUN=1` 预览；`BASE_URL/PROJECT_CODE/ENVIRONMENT_CODE` 可配。
- `mock-platform/scripts/update-trade-payment-contract-rules.py --dry-run|--apply`：基础规则对齐契约、补缺失、保留其余字段。

---

## 4. 链路 B：TradeAgent 交易动作/回报 → Check 入参

### 4.1 统一响应信封与错误码（冻结）【现有】

所有业务响应 HTTP 恒 200（个别鉴权接口例外返回真实 401/503），JSON 信封：

```json
{"code":0,"message":"success","data":{…},"traceId":"…","sessionId":null}
```

**判定成败必须读业务 code，禁止只断言 HTTP 状态码**（历史假通过教训）。错误码表（`BizError.java`）：

| code | 常量 | 语义 |
|---|---|---|
| 0 | OK | 成功 |
| 40000 | INVALID_PARAM | 参数非法（message 形如「字段名:不能为空」，负向断言须校验 message 提及目标字段） |
| 40100 | UNAUTHORIZED | 未认证 |
| 40400/40401/40402/40403/40404/40405/40406 | *_NOT_FOUND / AGENT_DISABLED | 接口/订单/子单/退款单/报价单/发货单不存在、Agent 未启用 |
| 40901/40902/40903/40912 | *_STATE_INVALID | 订单/子单/退款/发货状态不允许操作 |
| 40904 | MAIN_ORDER_REFUND_FORBIDDEN | 禁止主单直接退款 |
| 40905 | SIGNATURE_INVALID | 回调验签失败 |
| 40906 | DUPLICATE_REQUEST | 重复请求/唯一约束冲突（含 nonce 防重放、超长 ID 落库冲突） |
| 40907 | REFUND_AMOUNT_EXCEED | 退款金额超可退 |
| 40908/40909 | QUOTE_EXPIRED / PRICE_MISMATCH | 报价过期/金额不一致 |
| 40910 | INVENTORY_NOT_ENOUGH | 库存不足（SKU 累计库存，e2e 每轮换 SKU） |
| 40911 | RISK_REJECTED | 风控拦截（克隆已关） |
| 40913/40914 | AGENT_CONFIG_INVALID / AGENT_SESSION_BUSY | Agent 配置/会话 |
| 50000 | SYSTEM_ERROR | 系统异常 |
| 50200 | PAYMENT_GATEWAY_ERROR | **支付最终失败专用信封**：HTTP 200 + code=50200，message=「支付网关异常: <errorMessage>；errorCode=<errorCode>」，data 保留完整支付单（status=FAILED + errorCode/errorMessage）；SUCCESS/PROCESSING 仍 code=0；幂等重放 FAILED 原单同样 50200（`docs/payment-failure-envelope.md`） |
| 50301 | — | 链路追踪未启用（Trace 接口，真实 HTTP 503） |

### 4.2 核心交易端点（Check 与编排的输入事实）【现有】

Base：`http://127.0.0.1:18080`。通用入站头：`X-Trade-Batch`（批次）、`X-Mock-Scenario`（场景）、Agent 接口身份头 `X-Agent-Auth/X-Seller-Id/X-User-Id/X-Trade-Env`。

| 方法+路径 | 关键请求字段（必填粗体） | 关键响应字段（data 内） |
|---|---|---|
| POST /api/trade/quote | **env, sellerId, userId, items[skuId,skuName,productId,productName,unitPrice>0,quantity>0]** | quoteNo, payableAmount, itemAmount, promotionAmount, feeAmount, expiresAt |
| POST /api/trade/render | 同 quote | mainOrderPreviewNo, totalAmount, currency |
| POST /api/trade/create | **env, sellerId, userId, idempotentKey, items**；可选 quoteNo, batchNo, outOrderNo, subject, traceId | orderNo, mainOrderNo, batchNo, amount, status, items[itemOrderNo] |
| POST /api/trade/pay | **env, sellerId, userId, orderNo, idempotentKey**；components[payMethod,amount>0], notifyUrl, outPaymentNo, traceId | paymentOrderNo, status, payUrl, **mockRuleId/mockDelayMs/mockTraceId**, components[gatewayTradeNo]；失败时 errorCode/errorMessage（外层 50200） |
| POST /api/trade/confirm | **env** + orderNo/itemOrderNo 二选一 | TradeOrder |
| POST /api/trade/close | 同上 + reason | TradeOrder |
| POST /api/trade/ship | **env, itemOrderNo, carrier, trackingNo**；warehouseId, outShipmentNo, operator | ShipmentOrder |
| GET /api/trade/orders/{orderNo}?bizDate= | — | MainOrderView(main,children,bizDate) |
| GET /api/trade/items/{itemOrderNo} | — | TradeOrder |
| GET /api/payment/{paymentOrderNo}/query | — | status, gatewayStatus, paid, gatewayTradeNo, bizDate, rawResponse |
| POST /api/payment/close | **paymentOrderNo** | success, closed, status |
| POST /api/refund/apply | **env, sellerId, userId, itemOrderNo, outRefundNo, idempotentKey, amount>0**；splitPolicy | refundNo, status, auditRequired, **nextAction{method,path,requiredParams}**, splits |
| GET /api/refund/{refundNo}、/{refundNo}/gateway-query | — | RefundQueryResponse |
| POST /api/refund/audit | **env, refundNo, auditorId, decision(APPROVED\|REJECTED)** | —（dev 审核阈值 0 → 退款全部 PENDING_AUDIT，须审核推进） |
| POST /api/refund/return-apply / return-shipped / return-received；GET /return/{returnNo}、/split-policies | 见 AfterSaleController | 退货流程 |
| GET /api/ops/reconcile?env&sellerId&bizDate | 三者必填 | ReconcileResult（含 checkPlatformRun/checkPlatformError） |
| POST /api/agent/chat | **message**；confirmationToken/pendingActionVersion | reply, waitingConfirmation, pendingAction |

正向全链路示例（冻结为造数参考）：`TradeAgent/scripts/seed-positive-flow.sh`（quote→create→pay→ship→confirm，含完整示例 JSON；BASE 默认 48080，闭环传 `BASE=http://127.0.0.1:18080`）。

**支付直通与关单保护语义（R2 克隆实测冻结，v1.1 新增）**：
- `trade.payment.placeholder=true`（默认值，克隆 dev 未覆盖）：pay 网关下单成功后**同步直通已付**（`PaymentService.java:331-334` markPaidInternal，落 PAY_CALLBACK 事件），支付单即 SUCCESS、订单即 PAID；显式 callback/pay 为幂等确认（e2e/provision 沿用）。PROCESSING 窗口在该配置下不可达。
- `POST /api/payment/close` 对 SUCCESS 支付单**只记录网关关单结果，不回写支付状态**（`PaymentService.closePayment`，响应 success/closed=true 但 status 保持 SUCCESS）；对 CREATED/PROCESSING/FAILED 单才置 CLOSED。
- `POST /api/trade/close` 主单关单仅批量关闭 CREATED/PAYING 子单，PAID 子单保持、主单聚合状态不变（code=0 返回原状态）；已付订单退出走退款（S2.refund）。
- 退款收敛：`/refund` 网关响应缺 refundStatus 时按 success 兜底 "SUCCESS"（`AbstractHttpChannelGateway.java:188-190`）→ 审核 APPROVED 同步收口退款 SUCCESS（克隆规则 69 即此形态）；部分退款→子单 PARTIAL_REFUNDED 可续退剩余，全额→REFUNDED 后再申请命中**状态校验 40902**（先于金额校验 40907）；40907 负向须在 PARTIAL_REFUNDED/PAID 等可退状态下超额申请。

### 4.3 回调契约（成交回报入口）【现有】

| 端点 | 签名要素位置 |
|---|---|
| POST /api/callback/pay | body：signature/timestamp/nonce/rawBody |
| POST /api/callback/refund | 同上 |
| POST /api/callback/logistics | 头：X-Signature/X-Timestamp/X-Nonce；原始报文取 **X-Raw-Body 头**（不读 body 字段） |

验签：`SHA-256(body + "|" + timestamp + "|" + nonce + "|" + secret)` 十六进制小写比较（PlaceholderSignatureVerifier）；secret 由 `TRADE_CALLBACK_SIGNATURE_SECRET` 注入（测试克隆在容器 env；local profile 固定值见 application-local.yml；本文不展开密钥值）。时间偏移 ≤300s；nonce/请求指纹落库 `callback_request_log` 防重放，重复回调按 DUPLICATE_REQUEST(40906) 拒绝；验签失败 40905。验签通过后还有 `paymentGateway.verifyNotify` 二次校验。回调成功写 `payment_record`（PAY_CALLBACK/REFUND_CALLBACK）——Check 右侧数据集的事实来源。

Radar 造数脚本已实现合规签名（`provision_tradeagent_data.py`，动态变量 `{{$sha256(变量)}}` 支持编排内签名）。

### 4.4 Check 对账输入：TradeAgent MySQL 四表（冻结）【现有】

- 数据源 `trade-mysql`（Check id=3）：`mysql+pymysql://check_ro@127.0.0.1:3306/trade?charset=utf8mb4`；口令走 `secret_env=CHECK_SECRET_MYSQL_RO`（部署环境注入，不落库）；账号仅四表 SELECT，白名单 `trade_order / payment_order / payment_record / refund_order`。
- **case 3 `trade-payment-refund-recon`**（运行库实测：id=3，published v17）：
  - mode=full_diff，key_columns=`[order_no]`，左数据集 id=5 `trade-ledger-left`（业务台账），右 id=6 `trade-record-right`（支付流水）。
  - 左侧：trade_order 限 isMain=1 AND isDeleted=0；payment_order 只汇总 status='SUCCESS' 且 `sourcePaymentOrderNo IS NULL`（排除退款生成的支付单）；refund_order 汇总 SUCCESS 且未删；payment_status 按显式优先级 `SUCCESS > REFUNDED > FAILED > PROCESSING` 的 CASE 取值。
  - 右侧：payment_record 按 orderNo 汇总 PAY_CALLBACK/REFUND_CALLBACK 且 SUCCESS；排除落在退款生成支付单上的 PAY_CALLBACK；payment_status 同口径（仅 PAY_CALLBACK 参与排名）。
  - 指标：payment_amount / refund_amount（CNY，DECIMAL(18,2)，amount_semantics unit=CNY scale=2）；tolerance=0.01 元；`ignore_columns=["order_updated_at"]`（噪声列）。
  - pass_condition（当前发布版实测）：`{max_diff_rows:0, min_rows:123, columns:["payment_amount","refund_amount","payment_status"]}`。min_rows=123 是全量口径护栏，保持不变。
  - **批次对账（R3 打通，B10 解决，零代码改动）**：现有 `params.min_rows` 逐 run 护栏覆盖（`runner.py:699-721 _min_rows_override`）——调用方**显式传该批次预期主订单行数**（整数 ≥1，绝不从当前结果反推，防止缩水批次自比自过）；判定用 `min(left_rows,right_rows) >= min_rows_effective`（comparison.py decision_basis）。批次行集口径：主订单须出现在该批次的 payment_order/refund_order（UNION 收窄）——**未支付即关单的订单（S2.close）无支付/退款单，不进对账行集**；支付失败单（S4）左侧 pay_amount=0/pay_status=FAILED，右侧 PAY_REQUEST FAILED 同口径，可正常对平（R2 批次探针 run 71 实证 8/8 行 diff=0）。
  - 批次过滤：`params_schema.batch_no`（string 可空）；SQL 用 `{% if batch_no %}` 包裹；两侧先按 `payment_order.batchNo / refund_order.batchNo` UNION 收窄主订单范围；payment_record 无 batchNo 列，经 paymentOrderNo 子查询映射批次。
- **case 4 `payment-orphan-reverse`**（orphan 模式，v18）：孤儿单反查（允许两侧 0 行，orphan 探针 0 行即健康）；数据集 7/8 同样声明 batch_no，**支持按批次孤儿探针**（R3 实证 run 72：0/0 pass）。
- SQL 模板事实源：`check-platform/docs/sql/trade-ledger-left.sql`、`trade-record-right.sql`；接入文档 `docs/trade-mysql-reconciliation.md`。

### 4.5 Check 触发与结果契约（继承 v0.3，冻结）【现有】

触发（写操作需 CSRF；免登录模式 `GET /api/auth/me` 直接取 csrf_token）：

```http
POST /api/cases/{id}/dry-run
X-CSRF-Token: <GET /api/auth/me → csrf_token>
Idempotency-Key: <batch>-CHECK          # 作用域 (case_id, environment, key)；同键同指纹返回原 run，同键不同指纹 409；TTL 24h
X-Check-Environment: <batch>            # 写入 run.environment（部署/联调环境标签）
X-Check-Batch: <batch>                  # 可选：写入 run.batch_no（批次标记，不进 SQL）
X-Scenario-Key: <scenario_key>          # 可选
Content-Type: application/json

{"params":{"batch_no":"<逻辑批次或业务批次>"}, "scenario_key":…, "environment":…, "batch_no":…}
```

- e2e 现行做法（R3 起）：**全量对账** `payload={}` + `X-Check-Environment: batch`（**不得携带 X-Check-Batch**——当前构建会把该头注入两侧 SQL 收窄数据，全量 run 被收窄后 min_rows=123 护栏必 fail，R3 run 83 实测教训；全量 run 以 environment 关联批次）；随后追加**批次对账**（case 3，`params={"batch_no":batch,"min_rows":1}` + `X-Check-Batch: batch`，e2e 主链路批次恰 1 个已付主订单，run.batch_no 落值）与**批次孤儿探针**（case 4，`params={"batch_no":batch}`）。B14 由批次对账 run 的 batch_no 标记打通。
- 按批次对账（SQL 收窄）：`params.batch_no` 或 `X-Check-Batch`（两侧均声明 batch_no 时等价，§2.2）；**必须同时显式传 `params.min_rows`=该批次预期行数**覆盖全量护栏（§4.4）。**标记与收窄在当前构建不可分离**：X-Check-Batch/body.batch_no 既写 run.batch_no 也注入 SQL——需要「只标记不收窄」时只能用 environment 关联（全量 run 口径）。
- 数据集预览（逐单预期比对数据面，R3 消费）：`GET /api/datasets/{id}/preview?limit=N&params=<URL编码JSON>`（viewer 即可、无需 CSRF；POST 形式需 CSRF），返回 rows/columns/row_count/param_values/渲染后 sql。
- 手动 job：`POST /api/jobs/{id}/trigger?confirm=true`（或 `X-Confirm: yes`）；replay：`POST /api/runs/{id}/replay` + X-Confirm。
- 结果三态：`pass`（diff=0 且满足 pass_condition）/ `fail`(数据差异) / `error`(执行失败)；`error_kind ∈ {datasource, guard, timeout, query_limit, compare, config, internal, blocked}`（blocked 仅由上游 Radar 状态映射进入）。
- Radar→Check 状态映射（v0.3 §5.4 冻结）：`passed→pass`、`failed→fail`、`blocked→error(error_kind=blocked)`。
- 事实源：`GET /api/runs/{id}/report`（canonical v0.3，结构见 v0.3 §5：run_uid/scenario_key/batch_no/trace_ids/mock_evidence.rule_versions[]/diff{count,stored,truncated,by_column}/rule_version/source_evidence）。
- 差异明细：`GET /api/runs/{id}` → `diffs[]`：

```json
{"seq":1,"diff_type":"value_mismatch","key":{"order_no":"4075…"},
 "detail":{"fields":{"payment_amount":{"left":99.5,"right":99.0}}}}
{"seq":2,"diff_type":"missing_in_left","key":{"order_no":"4076…"},
 "detail":{"row":{…}}}
```

diff_type 全集：full_diff/orphan 用 `value_mismatch / missing_in_left / missing_in_right`；agg/checksum 用 `group_missing_in_left / group_missing_in_right / metric_mismatch / checksum_mismatch`。采样上限 DIFF_TOP_N=100（truncated 标记）。导出：`/api/runs/{id}/diff.csv`（seq,diff_type,key,detail，UTF-8 BOM）、`POST /api/archive/export`（ZIP：manifest.json/runs.csv/diffs.csv/mock_evidence.json）。
- **注意**：case 3 两侧均为 SQL 数据源，run 的 mock_evidence 为空；差异定位到 mock 规则需经 batch/trace 反查 mock 调用日志（§6），这是链路 C 的关联依据。

---

## 5. 链路 C：Check 差异 → Mock 场景反馈【R4 已实现，v1.3】

现状（R4 前）：Check 差异结构（seq/diff_type/key/detail）**没有**场景建议字段；「差异→mock 场景」翻译层不存在于任何仓库（走查确认）。R1 定义反馈信封格式与映射规则（提案），**R4 已落地翻译器 `autotest/scripts/feedback_loop.py`（§5.4）**：消费 R3 机器可读校验产物与场景报告，自动产出反馈信封、修复待办与 mock 场景提案；应用只走 rule_create（只增不改）。

### 5.1 反馈信封 `closedloop-feedback-v1`（R4 已实现）

编排层（R4 的反馈脚本）消费 Check report + diffs + mock 日志，产出：

```json
{
  "contract_version": "closedloop-feedback-v1",
  "generated_at": "2026-12-15T12:00:00+08:00",
  "source": {
    "check_run_uid": "32hex", "check_run_id": 55, "case_id": 3,
    "batch_no": "E2E-local-20261215-001", "scenario_key": "trade-payment-refund-recon",
    "report_api": "/api/runs/55/report"
  },
  "correlation": {
    "trade_orders": ["4075…"],
    "mock_log_filter": {"projectId": 6, "type": "HTTP", "batch": "E2E-…"},
    "trace_ids": ["tr-…"],
    "rule_versions": [{"rule_id": 68, "version": 3}]
  },
  "items": [
    {
      "seq": 1,
      "diff_type": "value_mismatch",
      "key": {"order_no": "4075…"},
      "detail": {"fields": {"payment_amount": {"left": 100.0, "right": 99.0}}},
      "hypothesis": "右侧回调流水金额与台账不一致：疑似 mock /pay 响应金额字段或回调造数金额错误",
      "proposed_action": {
        "type": "rule_update | rule_create | scenario_replay | data_fix | manual",
        "target": {"project_code": "trade", "environment": "dev", "rule_id": 68, "method": "POST", "path": "/pay"},
        "change": {"responseBody": "…建议的新响应体（保持平铺 JSON 契约 §3.3）…"},
        "replay_scenario": "S1 | S2 | S3 | S4.pay-timeout | …"
      },
      "evidence": {"mock_log_ids": [487], "trace_ids": ["tr-…"]},
      "status": "proposed | approved | applied | rejected"
    }
  ],
  "summary": {"diff_count": 2, "by_type": {"value_mismatch": 1, "missing_in_left": 1}}
}
```

### 5.2 diff_type → 建议动作映射（R4 实现口径）

Check recon diffs（comparison.py 实测 schema：value_mismatch detail.fields={col:{left,right}}；missing_* detail.row）：

| diff_type | 首选假设 | proposed_action 默认 |
|---|---|---|
| value_mismatch（金额列） | mock 响应金额/状态字段与造数预期不符，或回调金额错误 | rule_update（定位命中规则版本）+ scenario_replay 复验；**闭环只增不改口径下改为 data_fix 待办 + rule_create 复现场景**（不 PUT 已有规则） |
| value_mismatch（payment_status） | 状态推进缺失（回调/审核未执行）或 mock 状态字段错误 | data_fix（补回调/审核步骤）优先；附 rule_create 复现场景（新场景键重现错误状态响应，供回归检测能力验证） |
| missing_in_left | 台账缺单：创单/支付未落库或被批次过滤排除 | manual（先核对批次口径与造数步骤）|
| missing_in_right | 回调流水缺失：回调未发/验签失败/防重放拒绝 | data_fix（重放回调，新 nonce）+ scenario_replay |
| group_missing_* / metric_mismatch / checksum_mismatch | 聚合口径差异 | manual |

R3/R4 扩展词表（v1.3 新增，覆盖 check-<batch>.json 与 scenarios-<batch>.json 的失败形态；信封 items[].source 标注来源文件）：

| diff_type（扩展） | 来源 | 首选假设 | proposed_action 默认 |
|---|---|---|---|
| expectation_mismatch | check.expectations.rows[].ok=false | 逐单预期不符：按字段套用上面 value_mismatch 口径（状态→data_fix+rule_create 复现；金额→data_fix+scenario_replay） | data_fix / rule_create + scenario_replay |
| expectation_absent | check.expectations.absent[].ok=false | 应缺席订单出现在行集（如未付关单出现支付单）：造数步骤或口径异常 | manual |
| scenario_failure | scenarios[].verdict=fail/error | 场景步骤断言失败（含失败 checks 明细） | scenario_replay + manual 待办（S4.* 附命中规则核对） |
| guard_fail | check.recon.status=fail 且 diffs 为空 | min_rows 护栏/行数口径不符（预期行数与实际不符） | manual（核对批次口径与造数行数，绝不从结果反推 min_rows） |
| orphan_diff | check.orphan.status=fail | 批次孤儿行（支付/退款单无主订单等） | data_fix + manual |

### 5.3 反馈闭环约束（冻结，v1.3 收紧应用流程）

1. 反馈默认只生成**提案**（status=proposed）；应用必须经显式 `--apply`（R4 已实现 proposed→applied 流程），不得自动改规则。场景入口集成路径**只提案永不应用**。
2. **闭环反馈应用只允许 rule_create（新建规则，只增不改）**：按 method+path+matchHeaders 判重，已存在同规格规则则跳过（skipped_existing）；`PUT /api/http-rules/{id}` 是平台现有能力（产生新版本，X-Mock-Rule-Version 贯通），但闭环编排中**禁用 PUT 改写已有规则**；**禁止删除现有规则/数据**；长期规则 permanent=true。
3. 新场景规则必须挂在真实路径 + matchHeaders 场景键 + priority>基础规则，默认不改变无头请求的行为（向后兼容）。**应用后必须运行时探针验证**：带场景头请求命中新规则（X-Mock-Rule-Id=新 id）+ 无头请求仍命中基础规则，两项都通过才置 status=applied。
4. 反馈信封落盘 `closedloop-iteration/reports/round-N/feedback-<batch>.json`，作为验收证据；应用后必须重放对应场景并复跑 Check 验证 diff 收敛（复现场景类提案的收敛口径=检测能力可复现该差异，而非消除真实差异）。
5. 差异关联不到 mock 证据时（SQL 双侧 run），hypothesis 必须标注「关联置信度低」，不得虚构 rule_id。
6. **B13 白名单边界**：TradeAgent 仅透传四个白名单场景键（§3.4）。白名单外新场景键的端到端重放需先扩白名单（增量提案，不在反馈应用流程内自动做）；反馈应用验证以 **Mock 运行时直连重放**（POST {mock}/mock/trade/{path} + X-Mock-Scenario）为准。

### 5.4 反馈入口 `feedback_loop.py`（R4 已实现）【现有，v1.3 新增】

入口在 autotest 仓库，消费 R3 产物，**不改 Check/TradeAgent/mock 引擎**：

```bash
cd /Users/evans/code/ai/autotest
# 独立运行（对既有批次报告生成反馈；--apply 才落地 rule_create 提案）：
.venv/bin/python scripts/feedback_loop.py --batch <逻辑批次> \
  [--report-dir artifacts] [--check-file F] [--scenarios-file F] \
  [--mock-url http://127.0.0.1:8081] [--mock-project trade] [--mock-env dev] \
  [--apply] [--out-dir DIR]
# 集成运行：run_trade_scenarios.py 校验/场景出现失败时自动调用（§7.6 第 5.5 步，只提案）。
```

语义：
1. **输入**：check-<batch>.json（recon.diffs、recon/orphan 状态、expectations rows/absent）+ scenarios-<batch>.json（失败场景与 checks 明细）；两者至少其一。全 pass 且无 diff → 不产出反馈（返回空，集成路径 report.feedback=null）。
2. **翻译**：按 §5.2 两张映射表逐条生成 items（含扩展 diff_type），同一差异可拆多个 item（修复待办 + 复现场景提案）。
3. **关联**：GET /api/projects/{pid}/logs?type=HTTP&tradeBatch=<batch> 取 mock_log_ids/trace_ids/rule_versions 填入 correlation 与 evidence；0 条命中 → hypothesis 追加「关联置信度低」（§5.3.5）。
4. **产出**（落 --out-dir，默认 report-dir）：
   - `feedback-<batch>.json`：closedloop-feedback-v1 信封（§5.1，items[].source 标注来源）；
   - `todo-<batch>.md` / `todo-<batch>.json`：修复待办清单（场景、批次、差异明细、建议动作、证据）；
   - `mock-scenarios-<batch>.json`：seed 格式（§3.1）场景提案文件，可被 mock 造数入口/R2 规则确保直接复用。
5. **应用（--apply）**：仅 rule_create 提案；判重→POST 创建（permanent=true, priority=100, enabled=true）→运行时探针双验证（§5.3.3）→status=applied（附 apply.ruleId 与探针结果）；验证失败 status 保持 proposed 并记 apply.error。
6. **退出码**：0 生成/应用成功；1 应用验证失败；2 输入/环境错误。

复现场景提案命名：场景键 `fb-<差异语义>`（如 `fb-status-drift`），规则名 `closedloop-r4 <batch> <seq>`；白名单外键按 §5.3.6 以 Mock 直连重放验证。

---

## 6. Mock 命中证据 schema（继承 v0.3 §6，冻结）【现有】

`GET /api/projects/{pid}/logs?type=HTTP&traceId=…&matched=…` → `InvocationLog`：

| 字段 | 说明 |
|---|---|
| id / projectId / type | 日志主键 / 项目（未知 code 为 null）/ HTTP |
| traceId / environment / instanceId | 响应头同值 / 环境 code / mock 实例标识 |
| target | `METHOD path?query` |
| matched / ruleId / ruleName | 是否命中 / 命中规则 |
| ruleVersionId / ruleVersion | 命中时规则版本快照（未命中 null） |
| missReason | NO_RULE / ENV_NOT_FOUND / PROJECT_NOT_FOUND / HEADERS_MISMATCH / QUERY_MISMATCH / BODY_MISMATCH / BODY_INVALID / BODY_TOO_LARGE |
| diagnostics | 候选规则与 failedConditions |
| requestHeaders / requestBody | 脱敏请求（含 X-Trade-Batch、X-Mock-Scenario 可筛） |
| requestSummary / responseSummary / durationMs / createdAt | 摘要 / 耗时 / 时间 |

保留期：mock 日志默认 90 天（每日 03:30 清理）；Check run 90 天、diff 30 天。长期审计走归档导出（v0.3 §7.4）。

---

## 7. 链路 D：自动化编排入口与调用约定

### 7.1 Radar 程序化 API（冻结）【现有】

Base：`http://127.0.0.1:8767`（standalone；CLI 调用无 Origin 头即可过同源校验，Host 须在白名单）。

```http
POST /api/runs
{"name":"E2E 核心链路 · <batch>", "environmentId":"<envId>",
 "caseIds":[…], "scenarioIds":[…], "batchNo":"<逻辑批次>",
 "parallel":1, "retries":0, "failFast":false}
→ run{id, status:"queued"}

GET /api/runs/{id}                 # 轮询至 passed|failed|error|cancelled
GET /api/runs/{id}/report?format=json|md|html
POST /api/runs/{id}/retry          # 仅重跑失败项
POST /api/runs/{id}/cancel
```

- run 结构：`id,status,batchNo,createdAt,startedAt,finishedAt,stats{total,passed,failed,blocked,skipped},results[],logs[],snapshot,acceptanceStats,capabilitySummary`。
- result 结构：`caseId/scenarioId,name,status,durationMs,attempts[],flaky,steps[],request{method,url,headers,body},response{status,headers,body,elapsedMs},variables,logs,error`；断言明细 `{name,passed,expected,actual,message,error}`——**expected/actual 可直接被链路 C 消费**。
- 用例模型：automation ∈ http/postman/browser/manual；断言 status/json/contains/duration（json 支持 `$.a.b`、`arr[0]`、JSON Pointer，op eq/ne）；**业务 code 断言标准式：`{"type":"json","path":"code","expected":0}`**；extract 提取变量供场景下游步骤；场景步骤串行、失败即停、无前后钩子。
- 动态变量：`{{$timestamp}} {{$uuid}} {{$randomString}} {{$sha256(变量)}}`（回调验签）；runner 自动注入 `X-Trade-Batch: {{run.batchNo}}`。
- TradeAgent 资产（存 8767 PostgreSQL）：76 条常规回归（断言已迁业务 code）+ N2 支付异常 4 条 + 场景 15；环境「TradeAgent 交易服务 · 导入环境」baseUrl=`http://host.docker.internal:18080`，secrets.agentToken → 请求头 `X-Agent-Auth: {{agentToken}}`；OpenAPI spec `artifacts/tradeagent-openapi.json`。
- 现成封装：`scripts/radar_suite.py`（select_cases/choose_environment/create_run/wait_run/make_batch）。

### 7.2 四系统 e2e 驱动（现有统一入口，冻结）【现有】

```bash
cd /Users/evans/code/ai/autotest
PYTHON=.venv/bin/python bash scripts/e2e.sh \
  --batch E2E-local-20261215-001 \
  --mock-url http://127.0.0.1:8081 --check-url http://127.0.0.1:8000 \
  --trade-url http://127.0.0.1:18080 --radar-url http://127.0.0.1:8767 \
  --timeout 600
# 可选：--skip-check --skip-radar --no-provision --mock-project 6 --check-case 3 --batch-env local
```

六步：health（mock ready / trade UP / check healthz / radar ok）→ mock 核心规则启用检查（POST /pay /refund /query /close）→ TradeAgent quote/create/pay/callback/refund（独立 SKU + 统一 X-Trade-Batch）→ Check case 3 dry-run（全量，X-Check-Environment 标批次）→ provision Radar 锚点（`provision_tradeagent_data.py`，会更新 Radar 用例变量）→ Radar smoke（10 条）。失败即停，stderr 输出步骤/HTTP 状态/响应片段/单号/批次；成功 stdout 输出 `E2E PASSED` + 全量 context JSON。**退出码 0=通过**。

约定：e2e 只调公开 API、不改四系统源码；造数全部带批次、只增不删；provision 对 Radar 用例变量的更新是既定行为（锚点一次性消耗）。

### 7.3 服务启动（现有，幂等）【现有】

`autotest/scripts/start-all.sh`：按 mock→check→TradeAgent→Radar 顺序，只启动未通过健康检查的服务，不 kill/不重启已运行服务。**注意**：它启动的是宿主 jar 形态（mock start.sh / TradeAgent java -jar 18080），与当前「容器克隆 + 转发器」拓扑不同；**当前容器克隆拓扑的自检与引导已由 §7.8 `closedloop_env.py` 收口（R5，B4）**。mock 克隆重建：`mock-platform/scripts/deploy-clone-container.sh`（jar 版本落到 `~/data/mock-platform-clone/releases/`，候选容器先用数据快照过健康门禁、再切换静态 IP 实例，失败自动回退旧容器；保留 trade-e2e 网络/静态 IP/H2 数据）。

### 7.4 统一编排入口（R5 已实现）【现有，v1.4 落地】

一条命令跑通闭环 + 四类场景一键重放。入口在 **autotest 仓库**（决策 D-R5-1：R1 提案位置为 `closedloop-iteration/scripts/`，实际落在 autotest/scripts——与 §7.6/§7.7 入口同仓库同 venv，import 复用零路径耦合；命令形态由 `run/replay/feedback` 子命令简化为单命令+flags——run=默认行为、replay=`--scenario`、feedback 已由 §5.4 独立入口与第 5.5 步自动集成覆盖，子命令层无增量价值。原提案语义全部保留，向后兼容）：

```bash
cd /Users/evans/code/ai/autotest
bash scripts/closedloop.sh                                  # 默认 all：S1–S4 共 9 子链 + Check + 汇总
bash scripts/closedloop.sh --scenario S4 --s4-key pay-timeout  # 单场景/单子链一键重放
bash scripts/closedloop.sh --scenario S2 --with-radar       # 追加 Radar smoke（同一逻辑批次）
bash scripts/closedloop.sh --bootstrap                      # 运行前引导恢复缺失组件（只启动缺失，见 §7.8）
# 可选：--batch <逻辑批次> --skip-check --skip-feedback --skip-seed --skip-env-check
#       --out-root artifacts/closedloop --trade-url/--mock-url/--check-url/--radar-url/--radar-env
#       --timeout 600 --secret <回调密钥>
```

`closedloop.sh` 为薄包装（`exec .venv/bin/python scripts/closedloop.py "$@"`，PYTHON 可覆盖，与 e2e.sh 同构）。`closedloop.py` 流程：

1. **环境预检**（§7.8 `closedloop_env.check`）：四系统健康+拓扑审计；`--bootstrap` 时先引导恢复缺失组件再检。down → exit 2（输出恢复指引）；degraded（健康但 /tmp 资产缺失）→ WARN 继续。`--skip-env-check` 可关。
2. **批次与输出目录**：`--batch` 缺省 `radar_suite.make_batch('local')`；run 目录固定 `<out-root>/<batch>/`（out-root 缺省 `artifacts/closedloop`）。
3. **场景驱动**：subprocess 调 §7.6 `run_trade_scenarios.py --batch <batch> --report-dir <run目录>`（规则确保=Mock 造数、交易驱动、§7.7 自动 Check、§5.4 失败自动反馈提案均已集成），stdout/stderr  tee 到控制台与 `<run目录>/run.stdout`；退出码原样传播。
4. **可选 Radar 段**（`--with-radar` 且场景退出码=0）：复用 `e2e_pipeline.provision_anchors`（独立 SKU 锚点造数）+ `radar_chain`（smoke 10 条，create_run 传同一逻辑批次 → run.batchNo 落值，B5 Radar 段），结果存 `<run目录>/radar-<batch>.json`；未通过 → exit 1。
5. **汇总报告**（无论成败必产出）：`summary-<batch>.json`（机器可读，schema 如下）+ `summary-<batch>.md`（可读摘要：通过项、差异明细、反馈提案/待办路径、Radar 统计、复跑命令）；另写 `<out-root>/latest.json` 指向最近一次 run 目录与 verdict。

```json
{"contract":"closedloop-v1.4","batch":"…","generatedAt":"…","scenarioArg":"all","runDir":"…",
 "env":{"verdict":"ok|degraded|down","systems":{"mock":"…","trade":"…","check":"…","radar":"…"}},
 "scenarios":{"report":"scenarios-<batch>.json","exitCode":0,"summary":{"total":9,"passed":9,"failed":0,"errors":0},
   "items":[{"key":"S1","verdict":"pass","orderNo":"…","error":null}]},
 "check":{"report":"check-<batch>.json","verdict":"pass","reconRunId":0,"reconStatus":"pass",
          "leftRows":0,"rightRows":0,"diffCount":0,"orphanStatus":"pass","expectationsFailed":0},
 "radar":{"runId":"…","batchNo":"…","status":"passed","stats":{…}},
 "diffs":[{"source":"recon|expectation|scenario","key":"…","detail":{…}}],
 "feedback":{"file":"…","items":0,"ruleCreateProposals":0,"files":{"todo_md":"…","mock_scenarios":"…"},
             "applyHint":".venv/bin/python scripts/feedback_loop.py --batch <batch> --report-dir <runDir> --apply"},
 "verdict":"pass|fail|error","exitCode":0}
```

退出码与 Check 三态对齐：**0 全通过；1 业务失败（场景 fail/Check fail/Radar 未通过）；2 环境/执行错误**。`radar`/`feedback` 无则为 null；`diffs` 汇总 recon.diffs、逐单预期不符与失败场景（供链路 C 消费，明细以 check/scenarios 报告原件为准）。

### 7.5 编排扩展点（现状事实，供 R2–R5 选型）【现有】

- Radar backend **无 mock/check 原生步骤类型**；对接在脚本层（e2e_pipeline）。把「调 mock 管理 API」「调 check dry-run」建成普通 http 用例/场景（baseUrl 指向 8081/8000 的环境）即可复用现有编排，无需改引擎（worker 变量传递已支持步骤串联）。
- 若未来加原生步骤：automation 枚举 `schemas.py:174` + 执行分派 `runner.py:541-561`；自定义断言 `schemas.py:104` + `runner.py:183-207`；run 级前置造数事实标准 `run_regression.py:22-36`。
- TradeAgent 侧已有 Check 联动只读客户端（`CheckPlatformRunClient`：GET /api/runs?limit=1，ops/reconcile 返回 checkPlatformRun）——仅取最新一条、不按批次过滤（断点 B11）。

**B12 决策（R5 成文，D-R5-2）**：统一编排**以脚本层收口**（§7.4 closedloop.py 包装现有引擎），Radar backend 原生 mock/check 步骤类型**保持提案、本轮不实现**。理由：① 原生步骤需改 backend schemas/runner 并重建 api 镜像+重启容器（standalone 产物镜像内置），违反本轮零重启口径，且危及 76 条常规回归+N2 4 条资产的可运行性；② 脚本层已满足全部闭环语义（造数/驱动/校验/回流/汇总），无功能缺口；③ 普通 http 用例化路径（上条）作为未来无需改引擎的替代方案保留。run 级前后钩子同理由脚本层编排承担（closedloop.py 的步骤 1–5 即 run 级前后钩子）。

### 7.6 场景驱动入口（R2 已实现）【现有，v1.1 新增】

四类场景一键造数+驱动，入口在 autotest 仓库（编排资产归属 §1.2），复用现有 TradeAgent API 与 mock 管理 API，**不改四系统引擎**：

```bash
cd /Users/evans/code/ai/autotest
.venv/bin/python scripts/run_trade_scenarios.py \
  --scenario all|S1|S2|S3|S4 [--s4-key pay-timeout|pay-5xx|pay-duplicate|pay-balance] \
  [--batch <逻辑批次>] [--trade-url http://127.0.0.1:18080] [--mock-url http://127.0.0.1:8081] \
  [--check-url http://127.0.0.1:8000] [--skip-check] [--skip-feedback] \
  [--report-dir <目录>] [--skip-seed] [--timeout 600]
```

语义（与 §7.4 R5 目标形态对齐，R5 的 `closedloop run/replay` 将包装本入口）：
1. **预检**：TradeAgent /actuator/health + Mock /api/health，任一不可达 → exit 2。
2. **规则确保（幂等，只增不改）**：按 §3.1/§3.4 核对基础 4 规则（/pay /refund /query /close）与场景 4 规则（147-150 语义）存在、enabled、永久（expiresAt=null）；缺失才按 seed 契约创建（permanent=true），**绝不 PUT/删除已有规则**。`--skip-seed` 跳过。
3. **场景执行**：每场景独立用户/SKU（短随机后缀，防 40906/40910/40911），全部请求带同一 `X-Trade-Batch`（缺省 `E2E-local-{yyyyMMdd}-{HHMMSS}`，radar_suite.make_batch 同式）；步骤序列见 §8；逐步断言业务 code 与关键字段（S4 断言 50200+FAILED+errorCode；S3 含 40907 负向）。
4. **证据回填**：pay 响应 mockRuleId/mockTraceId + 按 tradeBatch/traceId 查 mock 日志（§3.5），S4 必须验证命中规则 id 与 X-Mock-Scenario 头（§8 重放约定）。
5. **自动校验（R3 新增，默认开启，`--skip-check` 跳过）**：场景执行完成后自动调用 §7.7 校验器——批次对账（case 3 + params.batch_no + params.min_rows=预期行数）+ 批次孤儿探针（case 4）+ 逐单场景预期比对（数据集 5/6 preview），结果嵌入报告 `check` 字段并另落 `check-<batch>.json`；校验 fail/error 计入退出码。
5.5. **自动反馈（R4 新增，默认开启，`--skip-feedback` 跳过）**：校验或场景存在失败/差异时自动调用 §5.4 翻译器，产出 feedback/todo/mock-scenarios 三件提案文件（**只提案不应用**），摘要嵌入报告 `feedback` 字段；全 pass 时 feedback=null 不产出。
6. **报告**：JSON 落 `--report-dir/scenarios-<batch>.json`（默认 autotest/artifacts/），schema：

```json
{"contract":"closedloop-v1.1","batch":"…","generatedAt":"…","tradeUrl":"…","mockUrl":"…",
 "rules":{"ensured":[…],"created":[…],"skippedExisting":[…]},
 "scenarios":[{"key":"S1|S2.close|S2.refund|S3|S4.pay-timeout|…","verdict":"pass|fail|error",
   "anchors":{"orderNo":"…","paymentOrderNo":"…","refundNo":"…"},
   "steps":[{"step":"…","method":"…","path":"…","httpStatus":200,"code":0,"elapsedMs":0,"ok":true,"expected":"…","actual":"…"}],
   "mockEvidence":{"ruleIds":[…],"traceIds":[…],"logCount":0}}],
 "summary":{"total":0,"passed":0,"failed":0,"errors":0}}
```

退出码：0 全通过；1 业务失败（fail）；2 环境/执行错误（error）——与 Check 三态对齐（§7.4）。报告 anchors 即交给 Check/autotest 的契约接口产物（R3 批次对账、R5 统一编排消费）。

### 7.7 自动校验入口（R3 已实现）【现有，v1.2 新增】

交易执行后自动触发 Check 校验的独立模块+CLI，入口在 autotest 仓库，**全部经 Check 现有公开 API，不改 Check 引擎/规则/数据集**：

```bash
cd /Users/evans/code/ai/autotest
# 独立运行（对既有批次补校验）：
.venv/bin/python scripts/check_trade_batch.py --batch <逻辑批次> \
  [--expect-file artifacts/scenarios-<batch>.json] [--check-url http://127.0.0.1:8000] \
  [--case 3] [--orphan-case 4] [--min-rows N] [--report-dir DIR]
# 集成运行：run_trade_scenarios.py 场景完成后自动调用（§7.6 第 5 步）。
```

语义：
1. **会话**：`GET /api/auth/me` 取 csrf_token（cookie 会话；免登录模式直接可用），启用登录且未认证 → error。
2. **预期推导**：有 `--expect-file`（场景报告）时按场景 key 冻结语义推导逐单预期（见下表）；无则只做批次对账（`--min-rows` 显式指定，缺省 1）+ 孤儿探针，不做逐单比对。
3. **批次对账**：`POST /api/cases/3/dry-run`，`params={"batch_no":batch,"min_rows":预期行数}`，头 `X-Check-Environment/X-Check-Batch=batch`、`X-Scenario-Key=closedloop-trade-batch`、`Idempotency-Key=<batch>-CHECK-BATCH`（幂等重放返回原 run）。断言 status=pass、batch_no 落值、left/right_rows=预期、diff_count=0；取 `GET /api/runs/{id}/report`（canonical v0.3）与 `GET /api/runs/{id}`（diffs[]）存证——**即 R4 反馈信封的输入**。
4. **批次孤儿探针**：`POST /api/cases/4/dry-run`，`params={"batch_no":batch}`，Idempotency-Key `<batch>-CHECK-ORPHAN`；断言 pass（0 行即健康）。
5. **逐单场景预期比对**（有 expect-file 时）：`GET /api/datasets/5/preview` 与 `/6/preview`（params.batch_no）取两侧行，逐单比对 payment_amount/refund_amount/payment_status 与场景预期；S2.close 断言**不在**对账行集（无支付/退款单）。
6. **报告**：`check-<batch>.json`（schema 如下），三态退出码 0/1/2 与 Check 对齐。

逐单预期（冻结，与 §4.2/§8 语义一致；金额常量 AMOUNT=179.8/PARTIAL=60.0/REMAIN=119.8）：

| 场景 key | 对账行集 | payment_amount | refund_amount | payment_status |
|---|---|---|---|---|
| S1 | 在 | 179.8 | 0 | SUCCESS |
| S2.close | **不在**（未支付即关单，无支付/退款单） | — | — | — |
| S2.payclose | 在 | 179.8 | 0 | SUCCESS（已付保护） |
| S2.refund | 在 | 179.8 | 179.8 | SUCCESS |
| S3 | 在 | 179.8 | 179.8（60+119.8 两笔退款去重汇总） | SUCCESS |
| S4.*（四态） | 在 | 0 | 0 | FAILED（PAY_REQUEST FAILED 同口径） |

```json
{"contract":"closedloop-v1.2","batch":"…","generatedAt":"…","checkUrl":"…",
 "recon":{"runId":0,"runUid":"…","status":"pass|fail|error","batchNo":"…","leftRows":0,"rightRows":0,
          "diffCount":0,"minRowsExpected":0,"report":{…canonical v0.3…},"diffs":[…]},
 "orphan":{"runId":0,"status":"…","leftRows":0,"rightRows":0,"diffCount":0},
 "expectations":{"source":"scenarios-<batch>.json","rows":[{"scenarioKey":"S1","orderNo":"…",
   "expected":{…},"left":{…},"right":{…},"ok":true}],"absent":[{"scenarioKey":"S2.close","orderNo":"…","ok":true}]},
 "summary":{"verdict":"pass|fail|error","checks":0,"failed":0}}
```

### 7.8 环境自检与引导（R5 已实现，B4 收口）【现有，v1.4 新增】

当前「容器克隆+转发器」拓扑的自检/引导入口，**只读审计 + 只启动缺失组件，绝不 kill/重启在跑服务**：

```bash
cd /Users/evans/code/ai/autotest
.venv/bin/python scripts/closedloop_env.py --check      # 健康+拓扑审计（JSON+摘要），exit 0/1/2
.venv/bin/python scripts/closedloop_env.py --bootstrap  # 引导恢复缺失组件后复检（幂等；全在跑=no-op）
# 可选：--json <输出文件> --mock-url/--trade-url/--check-url/--radar-url
```

**--check 审计项**：
1. 四系统健康：mock `GET /api/ready`（READY）、trade `GET /actuator/health`（UP）、check `GET /healthz`（ok）、radar `GET /api/health`（ok）。
2. 拓扑事实（只读）：docker 容器 trade18080 / trade-mock-clone / regressradar-api-1 状态；宿主 8081 转发器进程；Check supervisor（launchd_supervisor.sh）进程。
3. 资产存在性：mock 克隆已迁到持久目录 `~/data/mock-platform-clone/`（`current/mock.jar`、`data/mockdb.mv.db`、`jre/*/bin/java`、`scripts/mock-forward.py` 源码）；仍在 /tmp 的只有 `/tmp/trade-hosts-clone` 与转发器工作目录里的历史副本。缺失但服务健康 → **degraded**（WARN：重启后不可自动恢复，需按恢复指引重建）。

**三态**：0=ok（四系统健康且资产齐全）；1=degraded（健康但脆弱资产缺失）；2=down（任一系统不健康）。

**--bootstrap 恢复动作（逐项只在缺失时执行）**：
- 转发器未监听 8081：从保全源码 `closedloop-iteration/scripts/reference/mock-forward.py` 复制到工作目录，目标 IP **动态解析**（docker inspect trade-mock-clone 的 trade-e2e 网络 IP，不硬编码），nohup 启动+等健康。
- trade18080 / trade-mock-clone / regressradar-api-1 容器存在但停止：`docker start <name>`+等健康。
- Check 不健康：supervisor 在跑则等待其自愈（~2s 重启 worker）；supervisor 不在则按 `check-platform/scripts/launchd_supervisor.sh` 形态 nohup 拉起。
- **容器不存在**（docker rm/宿主重装）：不自动重建（涉及口令/挂载/网络决策），输出恢复指引——trade18080 按 `reports/round-1/docker-inspect.json` 快照+`autotest/docs/closedloop-environment.md` 命令重建；mock 克隆按 `mock-platform/scripts/deploy-clone-container.sh` 重建（`--status` 看挂载/健康，`--restart` 用 `current` 重建，`--rollback [id]`/`--releases` 换版本；候选容器先过健康门禁才切换，失败自动回退旧容器），转发器丢失时用 `mock-platform/scripts/mock-forward.py` 重新拉起（H2 数据丢失时规则用 §7.6 规则确保+seed 脚本幂等重造，历史快照在 `~/data/mock-platform-clone/backups/`）。

**资产保全与恢复指引**：`autotest/docs/closedloop-environment.md`（拓扑图、各组件启动命令、/tmp 资产清单与保全副本位置、数据丢失恢复路径）。保全副本：`closedloop-iteration/scripts/reference/mock-forward.py`、`reports/round-1/{docker-inspect.json,trade-hosts-clone.txt,环境快照.md}`。**已知限制（如实记录）**：本轮全组件在跑，bootstrap 的恢复分支无法在真实故障下实测，仅实测幂等 no-op 路径与动作干跑逻辑；恢复分支按保全快照成文，留待真实故障时验证。

---

## 8. 四类场景重放目录（目标映射 + 现状盘点）

| 场景 | 业务语义 | Mock 侧 | TradeAgent 步骤 | Check 断言 | Radar 资产 | 现状 |
|---|---|---|---|---|---|---|
| **S1 正常成交** | 询价→创单→支付成功→回调解锁→发货→签收回调→确收 | 基础规则 68-71（无场景头） | quote→create→pay→callback/pay（签名）→payment/query→ship→callback/logistics（SIGNED）→confirm→orders 查询 CONFIRMED | case 3 全量或按批次：payment_amount/refund_amount/payment_status 一致，diff=0 | smoke 10 条 + 76 条回归 | **已具备**（R2：run_trade_scenarios.py S1 全序列编排；e2e 主链路为其子集） |
| **S2 撤单** | 未付关单 / 已付支付单关单保护 / 已付全额退款 | /close、/refund 基础规则 | S2.close：create→trade/close→CLOSED；S2.payclose：create→pay（placeholder 直通 SUCCESS）→payment/close（网关 /close 命中，已付保护 status 保持 SUCCESS）→trade/close（PAID 保持）；S2.refund：create→pay→callback→refund/apply（全额）→audit APPROVED→SUCCESS+子单 REFUNDED | case 3：退款金额=支付金额、状态 REFUNDED 口径一致；case 4 无孤儿 | 76 条中关单/退款用例 | **已具备**（R2：三条子链编排，含 audit 推进与网关 /close 命中；直通/保护语义见 §4.2 注） |
| **S3 部分成交** | 子单部分金额退款（splitPolicy 拆分）+ 剩余续退 + 超额负向 | /refund 基础规则 | create→pay→callback→refund/apply（60.0）→audit→SUCCESS+PARTIAL_REFUNDED→apply（119.8 剩余）→audit→SUCCESS+REFUNDED→apply（1.0）→**40907** | case 3：refund_amount=部分金额、剩余可退一致；40907 负向（超额拒） | 76 条中退款边界用例 | **已具备**（R2：部分+续退+负向全编排；R3：批次对账逐单预期 refund_amount=179.8=60+119.8 去重汇总） |
| **S4 异常行情** | 支付网关异常四态 | 场景规则 147-150（X-Mock-Scenario，prio 100，enabled，永久） | quote→create→pay（带场景头） | 外层 code=50200 + data.status=FAILED + data.errorCode 匹配（INTERRUPTED/GATEWAY_5XX/DUPLICATE_PAYMENT/INSUFFICIENT_BALANCE）+ mock 日志命中 147-150；case 3 批次行集含该单：pay_amount=0、payment_status=FAILED（右侧 PAY_REQUEST FAILED 同口径对平，R3 实证） | N2 支付异常 4 条（**R2 已把断言从旧 jar 的 code=0 对齐为 50200 口径**） | **已具备**（R2 实测 pay-balance：code=50200、errorCode=INSUFFICIENT_BALANCE、mockRuleId=150；R3 批次对账 FAILED 行对平） |

重放约定（冻结）：场景重放=同一逻辑批次新序号 + 场景头/步骤序列差异；S4 重放必须验证 mock 日志命中 ruleId=147-150 且带 X-Mock-Scenario；任何场景重放不得修改基础规则对无头请求的行为。

**自动校验（R3 落地，v1.2）**：场景入口执行完成后自动触发 §7.7 校验器（批次对账 case 3 + 孤儿探针 case 4 + 逐单预期比对），四类场景的 Check 段校验与 TradeAgent 段断言同批闭环，结果机器可读（check-<batch>.json）供 R4 回流与 R5 汇总。

---

## 9. 错误处理、重试与兼容性治理

### 9.1 重试/幂等（继承 v0.3 §7，冻结）【现有】

- Check：Idempotency-Key 作用域 (case_id, environment, key)，同键同指纹返回原 run（不重跑）、不同指纹 409；TTL 24h；fail 不自动重试，replay 显式触发产生新 run；可重试错误=连接失败/5xx/超时，配置错误直接 error 不重试。
- Mock：opt-in Idempotency-Key（/mock/** 限定），同键重放 X-Mock-Idempotent-Replay:true，不同指纹 409 IDEMPOTENCY_KEY_REUSED，进行中 409 IDEMPOTENCY_IN_PROGRESS + Retry-After。
- TradeAgent：idempotentKey 幂等（同键重放原单；FAILED 原单重放仍 50200）；回调 nonce 防重放（重复 40906）——**回调重放必须换新 nonce**。
- Radar：RunInput.retries 0-2；`POST /api/runs/{id}/retry` 仅重跑失败项。
- 编排层（e2e/统一入口）：失败即停、输出定位上下文；重跑生成新逻辑批次，不复用旧批次（Check 幂等键含批次，天然隔离）。

### 9.2 兼容性治理（冻结）

1. 本契约【现有】条目=冻结基线：字段名、端点、信封、三态、错误码、批次语义后续轮次不得破坏性变更。
2. 允许的变更：新增可选字段、新增端点、新增场景键（需同步白名单）、新增规则/case/用例；Check 规则变更走 draft→publish 新版本（不可变历史）。
3. 破坏性变更只在迭代日志记「提案」，不实施；确需实施时先升契约 minor 版本并保留旧字段兼容期。
4. 契约本身修订必须更新 §修订记录表；check canonical report 的 contract_version 仍由 check 仓库 v0.3  lineage 管理，本契约不占用其版本号。
5. 生产边界：TradeAgent prod/实盘配置只读；闭环全部写操作仅限测试克隆（18080/trade-mock-clone）、Check 元数据、Radar 测试资产与带批次造数；不删除任何现有数据。

---

## 10. 现有实现 vs 本轮新约定 对照

| 章节 | 性质 |
|---|---|
| §1 拓扑/端口/域映射 | 现有（实测快照）；域映射决策 D1 为本轮记录 |
| §2 标识/批次/ID 约束 | 现有（冻结成文） |
| §3 链路 A 全部 | 现有（seed/规则/网关报文/场景/管理 API） |
| §4 链路 B 全部 | 现有（信封/端点/回调/四表/case 3/4/触发契约） |
| §5 链路 C 反馈信封与映射 | **R4 已实现（v1.3：翻译器落地，扩展 diff_type，应用只走 rule_create）** |
| §5.4 反馈入口 feedback_loop.py | **R4 已实现（v1.3 新增）** |
| §6 命中证据 | 现有（继承 v0.3） |
| §7.1–7.3 编排 API/e2e/start-all | 现有 |
| §7.4 统一入口 closedloop.sh/closedloop.py | **R5 已实现（v1.4 落地；命令形态简化决策 D-R5-1）** |
| §7.5 编排扩展点 | 现有事实 + **R5 B12 决策成文（脚本层收口，D-R5-2）** |
| §7.6 场景驱动入口 run_trade_scenarios.py | **R2 已实现（v1.1 新增）；R3 集成自动 Check（v1.2）；R4 集成自动反馈（v1.3）** |
| §7.7 自动校验入口 check_trade_batch.py | **R3 已实现（v1.2 新增）** |
| §7.8 环境自检与引导 closedloop_env.py | **R5 已实现（v1.4 新增，B4 收口）** |
| §8 场景目录 S1–S4 | 映射与盘点为 R1 整理；S1–S4 编排 R2 已落地；Check 段自动校验 R3 已落地（v1.2 更新现状） |
| §9 重试/兼容性 | 现有语义 + 本轮治理规则 |

## 11. 证据索引

| 事实 | 证据 |
|---|---|
| 运行拓扑/容器配置 | `reports/round-1/docker-inspect.json`、`trade-hosts-clone.txt`、`cl_radar_health.json` |
| mock 项目/规则现状（含场景规则 147-150、expiresAt=null） | `reports/round-1/cl_projects.json`、`cl_rules.json` |
| Check case/datasource 现状 | `reports/round-1/cl_cases.json`、`cl_case3.json`、`cl_ds.json` |
| Check environment/batch 语义实测（run 69 vs 55） | `reports/round-1/cl_run69.json`、`cl_run55.json`；`check-platform/app/main.py:469-489` |
| 历史四系统 e2e 全通过（12-13） | `reports/round-1/previous-work/report2.md`、`e2e.stdout`（原件 /tmp/wb_round2） |
| 本轮 e2e 回归 | `reports/round-1/e2e.stdout`、`e2e.stderr`、`e2e-batch.txt` |
| v0.3 三方契约 | `check-platform/docs/contract/closed-loop.md`（mock-platform 仓库有同名副本） |
| TradeAgent 网关出站报文 | `infrastructure/gateway/AbstractHttpChannelGateway.java:99-181`、`MockChannelGateway.java:28-40` |
| 信封/错误码 | `interfaces/http/support/Result.java:11-27`、`application/support/BizError.java:15-43`、`docs/payment-failure-envelope.md` |
| ID 长度约束 | `interfaces/http/dto/TradeDtos.java:21-58` |
| 回调验签 | `PlaceholderSignatureVerifier.java:23-31`、`CallbackSecurityService.java:28-45`、`CallbackController.java:40-91` |
| 造数脚本 | `TradeAgent/scripts/seed-positive-flow.sh`、`autotest/scripts/provision_tradeagent_data.py`、`mock-platform/scripts/seed-trade-payment-exception-rules.sh`、`seeds/*.json` |
| Check 四表对账 | `check-platform/docs/trade-mysql-reconciliation.md`、`docs/sql/trade-*.sql` |
| 批次规范 | `autotest/docs/batch-numbering.md` |
| e2e 驱动 | `autotest/scripts/e2e.sh`、`e2e_pipeline.py`、`radar_suite.py`、`start-all.sh` |
| R2 S4 实测探针（pay-balance：50200/FAILED/INSUFFICIENT_BALANCE/mockRuleId=150） | `reports/round-2/s4-probe.json` |
| R2 场景驱动入口与全场景报告 | `autotest/scripts/run_trade_scenarios.py`、`reports/round-2/scenarios-*.json` |
| R2 N2 断言对齐（50200 口径）实测 | `autotest/artifacts/n2-mock-measurements.json`（旧版备份 backup/round-2/autotest/artifacts/） |
| 网关超时 5s 与 INTERRUPTED 合成 | `PaymentGatewayProperties.java:50`、`AbstractHttpChannelGateway.java:255` |
| 退款审核→网关退款→SUCCESS 收口 / 部分退款 PARTIAL_REFUNDED 续退 | `RefundService.java:220-304,671-678` |
| mock 日志 tradeBatch 筛选 | `mock-platform/backend/.../controller/LogController.java:38-51` |
| R3 批次对账探针（min_rows 覆盖 + 批次注入，R2 批次 8/8 行 pass） | `reports/round-3/probe-batch-recon.json`（run 71/72）；`check-platform/app/runner.py:615-651,699-721`、`app/comparison.py:570-660` |
| R3 自动校验入口与逐单预期比对 | `autotest/scripts/check_trade_batch.py`、`reports/round-3/check-*.json` |
| R3 e2e 批次贯通（X-Check-Batch + 批次对账 + 孤儿探针） | `autotest/scripts/e2e_pipeline.py`、`reports/round-3/e2e.stdout` |
| check 过时文档段落修订（X-Check-Environment 兜底已移除） | `check-platform/docs/trade-mysql-reconciliation.md` §4（原件备份 backup/round-3/check-platform/docs/） |
| R4 反馈翻译层与受控回流演示（合成差异→5 items→规则 227 创建+探针双验证+判重幂等） | `autotest/scripts/feedback_loop.py`、`reports/round-4/README.md`、`feedback-apply-first.stdout`、`probe-verify-*.json`、`rule-227-and-base-70.json` |
| R4 集成与回归（场景入口失败自动提案；all 9/9 + e2e PASSED 不被破坏） | `reports/round-4/scenarios-all.stdout`（run 87 8/8）、`e2e.stdout`（runs 89/90，Radar 10/10） |
| R5 统一入口与逐类重放实测 | `autotest/scripts/closedloop.sh`、`closedloop.py`、`reports/round-5/closedloop-all.stdout`、`replay-S*.stdout`、`summary-*.json/md` |
| R5 环境自检/引导与 B4 收口 | `autotest/scripts/closedloop_env.py`、`autotest/docs/closedloop-environment.md`、`reports/round-5/env-check.json`、`env-bootstrap.stdout` |
| R5 B5 Radar 段批次贯通（--with-radar 同批次） | `reports/round-5/closedloop-with-radar.stdout`、`radar-*.json`（run.batchNo=逻辑批次） |
| R5 回归（场景入口/e2e/统一入口无破坏） | `reports/round-5/regression-scenarios.stdout`、`regression-e2e.stdout` |
| Radar 模型/API | `autotest/backend/schemas.py:87-264`、`app.py:1131-1175`、`runner.py:44-222`、`worker.py:36-187`、`HANDOFF.md` |