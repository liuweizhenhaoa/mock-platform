# mockctl — Mock 平台 CLI 用法文档

入口：`bin/mockctl`（可执行，纯 Python3 标准库，Python 3.9+，无第三方依赖）。
默认服务地址：`http://127.0.0.1:8081`；覆盖方式：`--base-url URL` 或环境变量 `MOCK_BASE_URL`。

## 统一约定（三平台 CLI 一致）

- 人类可读输出为默认；`--json` 输出 API 原始 JSON（机器可读，stdout 单一 JSON 文档）。
- 退出码：`0`=成功（probe HIT）；`1`=业务失败/资源不存在（HTTP 4xx、probe MISS）；`2`=用法/连接/服务端错误（HTTP 5xx、超时）。
- 错误一律打印到 stderr（HTTP 状态 + 服务端 message，409 冲突附 conflicts 规则 id），绝不静默失败。
- 全局参数：`--base-url`、`--json`、`--timeout`（单请求秒数，默认 60，probe 可含规则 delayMs）。
- **不实现任何删除类操作**（DELETE/回收站彻底删除/急停 emergency-stop 一律不包装）。
- 项目参数一律接受 **id 或 code**（如 `trade` 或 `6`）；环境参数接受 **code 或 id**（如 `dev`）。

## 鉴权

- local 免登录模式（`MOCK_AUTH_ENABLED=false`，当前运行态）：无需任何登录/头。urllib 直连 127.0.0.1 天然满足 LocalModeGuard（Host 必须 loopback、禁 X-Forwarded-For）与 SameOriginFilter（不带 Origin 的非浏览器客户端放行）。
- 认证模式：用既有环境变量 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` 登录（cookie 会话，与 scripts/update-trade-payment-contract-rules.py 同一凭据约定，不新增凭据存储）。未设置则报错退出码 2。

## 命令清单

| 命令 | 说明 | 关键参数 |
|---|---|---|
| `status` | 健康/就绪/鉴权模式（/api/health + /api/ready + /api/auth/me） | — |
| `projects` | 项目列表 | — |
| `envs <project>` | 项目环境列表 | — |
| `stats <project>` | 仪表盘统计（规则数/日志数/命中数） | `--env CODE` |
| `rules <project>` | HTTP 规则列表（priority DESC） | `--env CODE` |
| `rule <project> <id>` | 规则详情（无单条 GET 端点，从列表过滤；matchHeaders 等 JSON 字符串字段自动解码，附 permanent 判定） | `--env CODE` |
| `rule-create <project>` | 创建 HTTP 规则（HttpRuleRequest JSON 文件） | `--file F`（必填）、`--env CODE`（解析为 environmentId） |
| `rule-update <project> <id>` | 更新规则（**全量 PUT**；`--merge` 先取现值合并再提交，推荐） | `--file F`、`--merge`、`--env CODE` |
| `rule-enable <project> <id>` | 启用（**缺省 permanent=true 长期**；`--minutes N` 设 TTL，上限 7 天） | `--minutes N` |
| `rule-disable <project> <id>` | 停用 | `--reason TEXT` |
| `rule-diagnostics <project>` | 规则诊断 | `--env CODE`（必填） |
| `logs <project>` | 调用日志（分页） | `--type HTTP\|METHOD\|MQ\|CACHE`、`--env`、`--matched true\|false`、`--trade-batch`、`--rule-id`、`--trace-id`、`--header K:V`、`--path`、`--instance-id`、`--page`（默认 0）、`--size`（默认 20） |
| `log-export <project>` | 日志 CSV 导出（同 logs 筛选，无分页） | 同上 + `--out F`（缺省 stdout） |
| `active <project>` | 当前生效规则面板 | `--env CODE` |
| `probe <project>` | 运行时 `/mock/{code}{path}` 调试；HIT=0、MISS/错误=1（MISS 详情照常展示） | `--path`（必填）、`--method`（默认 POST）、`--env`（X-Mock-Env，默认 dev）、`--header K:V`（可重复）、`--scenario`（X-Mock-Scenario）、`--batch`（X-Trade-Batch）、`--body JSON\|@file` |

| `frontend init <project>` | 生成前端 `mock.config.json`（路径取自平台真实规则）+ 打印可复制的接入片段；只读平台，不写业务数据 | `--env CODE`（缺省默认环境）、`--out DIR`、`--force`、`--print-only`、`--sdk-path P`、`--config-token T` |

> SDK 1.2.0 起 `mock-frontend-sdk` 包内自带 `npx mock-frontend-sdk init/check`（不依赖本仓库 CLI 与平台可达性之外的环境，另支持 Next.js/Webpack 代理模板与 SDK 升级提示）；本仓库 CLI 的 `frontend init/check` 继续保留，两者生成同一字段结构的 `mock.config.json`。
| `frontend check <project>` | 原样打印 SDK 会看到的配置答案（含 `code`/`hint`/`message`），用于接入排障；`enabled=true` 退出 0 | `--env CODE`、`--config-token T` |

命令行之外，管理台左侧「前端接入」页（「探针接入」下方）用同一份平台答案生成 `mock.config.json`、Vite/入口片段与 5 步清单，可直接粘贴；接入报错的处置见 [docs/mock-client-errors.md](mock-client-errors.md)。

## 示例

```bash
bin/mockctl status
bin/mockctl projects
bin/mockctl envs trade
bin/mockctl rules trade --env dev
bin/mockctl rule trade 70                      # /query 基础契约规则详情
bin/mockctl logs trade --trade-batch E2E-local-20261215-125223 --size 50
bin/mockctl logs trade --header 'X-Mock-Scenario: pay-timeout' --matched true
bin/mockctl log-export trade --type HTTP --out /tmp/mock-logs.csv

# 创建规则（载荷=HttpRuleRequest；permanent=true 否则默认 24h TTL）
bin/mockctl rule-create trade --file /tmp/rule.json --env dev
# 更新（推荐 --merge：先 GET 现值合并，避免全量 PUT 缺省字段回落默认值）
bin/mockctl rule-update trade 227 --file /tmp/patch.json --merge --env dev
bin/mockctl rule-enable trade 227 --permanent
bin/mockctl rule-disable trade 227 --reason 维护窗口

# 运行时调试：带场景头命中场景规则，回显 X-Mock-Rule-Id / X-Mock-Trace-Id
bin/mockctl probe trade --path /query --method POST --env dev \
    --scenario fb-status-drift --body '{"orderNo":"X"}' --batch CLI-TEST
```

```bash
# 前端接入脚手架：生成 mock.config.json + 接入片段（路径来自平台真实规则）
bin/mockctl frontend init trade --env dev --out ../shop-web
# 接入排障：看 SDK 拉到的原始答案（认证模式缺 token 会显示 403 code/hint）
bin/mockctl frontend check trade --env dev --config-token read-only-dev-token
```

## 域语义备忘（与契约一致）

- **permanent 判定**：API 响应不回显 permanent 字段，以 `expiresAt == null` 判定永久；创建时 permanent/expiresAt 均缺省 → 24h TTL。`rule` 详情已附解码后的 `permanent` 布尔。
- **场景机制**：无独立 scenario 端点；场景=规则 `matchHeaders`（如 `X-Mock-Scenario: pay-timeout`）+ 高 priority；无场景头回落基础规则。
- **更新语义**：PUT 全量覆盖，缺省字段回落默认值（enabled=true、statusCode=200 等）；仅 expiry 与 environmentId 有"省略保留"特例。**改现有规则务必 `--merge`**。
- **冲突**：同环境他人规则条件全同 → 409 + conflicts[]（stderr 展示）；本 CLI 不暴露 force 跳过（避免误覆盖他人规则）。
- 生产环境（production=true）禁止新建/启用规则（服务端强制）。

## 范围裁剪（v1 决策）

覆盖闭环核心域：projects / environments / http-rules（创建/更新/启停/诊断）/ logs / stats / active-rules / 运行时 probe。
**未包装**（留待后续按需补）：METHOD 规则、MQ、Cache、录制转规则、规则模板、导入导出（multipart）、OpenAPI 导入导出、协作版本/回滚、成员管理、急停/恢复（影响共享状态，刻意不暴露）、回收站、maintenance cleanup（删除类）。
理由：闭环与日常排障只依赖 HTTP 规则 + 日志 + probe；其余域前端操作成熟且使用频率低，先不硬凑。

## 实测记录

见 `closedloop-iteration/reports/cli/`（m01–m19：查询、创建/启停/merge 更新/probe HIT与MISS、日志批次筛选、404 负例、自建测试规则清理验证）。