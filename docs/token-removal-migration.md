# Token 功能移除与配置注册迁移说明

更新时间：2026-12-08
适用分支：`feature/agent-config-driven`

本说明对应一类不可回滚风险较低的改造：**彻底停止使用 Token，接入改为「配置文件声明」**。数据库不删列、不删表、不改存量数据；旧值保留为只读废弃位，随时可以回滚到上一版本代码而不丢数据。

## 1. 结论

- 平台不再生成、展示、轮换、吊销或校验任何 Token。
- Agent 只认配置：`base_url`、`project`、`environment`、`enabled`（可选 `agentId`）。
- `/mock/**` 不再校验 `X-Mock-Token`；环境隔离只依赖 `X-Mock-Env`。
- 旧的全局开关 `MOCK_REQUIRE_AGENT_TOKEN`、`mock.require-token`、项目级/环境级 Token、兼容期开关全部不再生效。
- 登录认证（本机免登录 / 账号密码）没有变化，本次只移除 Token 子系统。

## 2. 数据库处理（可回滚）

采用「保留列、停止读写」方案，不做 `DROP COLUMN` / `DROP TABLE`。

| 表 | 列 | 处理 |
| --- | --- | --- |
| `projects` | `agent_token` | 保留；实体字段 `@Deprecated` + `@JsonIgnore`，不再生成/读取/返回 |
| `projects` | `agent_token_disabled` | 保留；不再写入 |
| `projects` | `mock_token` | 保留；兼容列，不再读写 |
| `environments` | `mock_token` / `mock_token_disabled` / `mock_token_updated_at` | 保留；不再生成或校验 |
| `environments` | `agent_token` / `agent_token_disabled` / `agent_token_updated_at` | 保留；Agent 请求不再携带或校验 |

说明：

- `spring.jpa.hibernate.ddl-auto=update` 只会新增列，不会删除列；旧库升级后列仍在，存量 Token 值原样保留。
- 现有 Token 数据**建议保留**：不参与鉴权、不返回给前端，仅作为回滚依据。若合规要求物理清理，请先备份 `data/mockdb.mv.db`，再手工执行 `ALTER TABLE ... DROP COLUMN`，并确认不再需要回滚。
- 回滚方式：切回上一版本代码即可恢复旧逻辑，列与数据仍完整；因为新版没有写入 Token，回滚后需要按旧流程重新轮换一次 Token 才能保证值可控。
- 本仓库没有独立的 SQL migration 目录；升级只需替换应用包并启动。

## 3. 接口与代码影响面

### 已删除

| 范围 | 内容 |
| --- | --- |
| 项目 API | `GET /api/projects/{id}/tokens` |
| 项目 API | `POST /api/projects/{id}/agent-token/rotate|disable|enable` |
| 环境 API | `GET|POST /api/projects/{id}/environments/{envId}/mock-token[/rotate|/revoke]` |
| 环境 API | `GET|POST /api/projects/{id}/environments/{envId}/agent-token[/rotate|/revoke]` |
| 后端类 | `AgentTokenAuth`、`MockTokenAuth` 及对应测试 |
| 后端 DTO | `ProjectTokens`、`EnvironmentMockToken`、`EnvironmentAgentToken` |
| 服务逻辑 | 项目/环境新建时的 Token 生成、启动回填、轮换/吊销、导入后重新生成 |
| 配置项 | `mock.legacy-project-token-compat`、`mock.legacy-agent-token-compat`、`mock.require-token` 的实际校验行为 |
| Agent 端 | 读取/校验/发送 Token、`X-Agent-Token` 头、`MOCK_AGENT_TOKEN`、`token` 参数、占位符解析与相关测试 |
| 前端 | `/tokens` 路由、`TokensView.vue`、导航 Token 入口、项目/环境 Token 列与弹窗、Token API 封装、命令中的 `token=` |
| 文档 | README 中 Token 使用与验收段落 |

### 保留/废弃

| 范围 | 状态 |
| --- | --- |
| 数据库 Token 列 | 保留，只读废弃（见第 2 节） |
| Agent 配置里的 `token` / `agentToken` | 解析时接受并忽略，日志提示一次；不再发送 |
| `MOCK_AGENT_TOKEN` 环境变量 | 不再读取 |
| 前端旧书签 `/tokens` | 路由已删除，会落到 404/项目页；不再提供页面 |
| 旧验收脚本 | 见第 5 节，部分仍包含 Token 断言，需后续改写 |

## 4. 接入方迁移步骤

1. 升级平台与 Agent jar。
2. 删除启动参数/配置中的 `token=`、`agentToken=`、`MOCK_AGENT_TOKEN`；保留或补齐 `base_url`、`project`、`environment`。
3. 确认每个来源声明的 `environment` 与期望落点一致；未知环境会返回 404，不会回落默认环境。
4. HTTP 调用方删除 `X-Mock-Token` / `?token=`；非默认环境继续使用 `X-Mock-Env`。
5. 如需区分个人/共享/多环境，依赖配置声明与 `X-Mock-Env`，不要再寻找凭证入口。

示例：

```bash
java -javaagent:mock-agent.jar=base_url=http://mock.internal:8081,project=PAY,environment=staging \
  -jar your-app.jar
```

```bash
curl -H 'X-Mock-Env: staging' http://mock.internal:8081/mock/PAY/orders/1
```

## 5. 遗留项与风险

- `scripts/` 下仍有多个脚本通过 `/tokens` 获取 Agent Token（`demo-method.sh`、`verify-agent-status.sh`、`verify-annotation-mock.sh`、`verify-environment-tokens.sh`、`verify-hardening.sh`、`verify-security.sh`、UI 冒烟脚本等）。它们在新版上会失败或跳过，需后续改为配置注册；`verify-environment-tokens.sh` 已不适用，建议直接删除。
- Docker/Helm/CI 若注入了 `MOCK_AGENT_TOKEN` 或 `MOCK_REQUIRE_AGENT_TOKEN`，可安全移除；新版不会读取。
- 安全边界变化：Agent 与 `/mock/**` 不再有凭证校验。**只能部署在可信内网**；公网暴露必须在网关/反代层启用认证与访问控制。
- 旧版本 Agent 连新版平台仍可用：它携带的 Token 会被忽略。新版 Agent 连旧版平台会失败（旧平台仍要求 Token），因此升级顺序应优先升级平台，或同批升级。
- 数据库 Token 列若长期保留，可能出现新的非空/唯一约束误用；当前实体已不再写入，暂无风险。

## 6. 本轮验证方式

- 后端集成测试：`mvn -pl backend -am test`（H2 + MockMvc）。
- Agent 模块测试：`mvn -pl mock-agent -am test`。
- 前端构建：`npm run build`。
- 真实 socket 端到端：独立端口 + 临时 H2，覆盖无 Token 心跳/规则拉取/命中、按 `environment` 落数据、`enabled=false` 不上报；不触碰常驻 8081/5173。
