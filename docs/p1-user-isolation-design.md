# P1 按用户隔离 / 共享环境 owner 授权：权限边界与迁移设计

状态：已实施（2026-12-08，按 §12 分三步提交）；每环境 Mock Token 已在后续批次落地（项目级 token 进入兼容期）
日期：2026-12-08
适用范围：认证模式（`mock.auth.enabled` 生效）；本机免登录模式保持单用户无隔离。

## 1. 现状与约束

已存在的事实（代码位置）：

| 能力 | 现状 |
| --- | --- |
| 项目归属 | `Project.owner` 存登录名；创建时写入 `CurrentUser.username()`（`ProjectService#create`） |
| 项目可见性 | 认证模式下列表按 `owner` 过滤（`ProjectController#list`），单资源由 `ProjectGuard#requireProject` 校验 owner，否则 403 |
| 本机模式 | `AuthMode.isLocalMode()` 时 `ProjectGuard` 直接放行，固定身份 `local` |
| 环境 | `Environment` 仅有 projectId/code/name/isDefault，无 owner/可见性；同项目成员共享全部环境 |
| 角色 | `AppUser.role` 仅 `ADMIN` / `USER`；`USER` 由 `MOCK_USER_USER` 注入，没有账号管理界面 |
| 令牌 | Agent Token / Mock Token 是项目级；`GET /tokens` 只校验项目归属，任何有项目访问权的人都可取全量 |
| 审计 | `ActivityEvent` 与 `InvocationLog` 已带 environmentId / environment code |

结论：当前只有“项目 owner”一层硬边界；环境只是命名空间，没有授权层。共享项目时要么把整个项目交给别人（含所有环境与令牌），要么完全看不到。

## 2. 目标与非目标

目标：

1. 同一项目内，每个登录用户拥有个人环境 `dev-{user}`，默认只有本人可写，其他成员不可见。
2. 共享环境（`default`、`test`、`prod` 等）由环境 owner 显式授权给项目成员，权限分查看 / 编辑。
3. 所有按环境生效的资源（HTTP 规则、方法规则、MQ 规则、缓存 key、日志、统计、活动流、规则版本、回收站）在 API 层按同一套权限过滤，不依赖前端隐藏。
4. 存量数据无损迁移：现有环境默认成为共享环境，现有项目 owner 成为唯一有权用户；不自动批量建个人环境。
5. 本机免登录模式行为不变。

非目标（本批不做）：

- 每环境独立的 Agent Token（Mock Token 已下沉到环境；Agent Token 仍为项目级，单列）。
- 账号增删改查、密码重置、LDAP/OAuth。
- 环境级配额、计费、审批流。
- 项目 owner 转移之外的团队级组织模型。

## 3. 权限模型

### 3.1 三层对象

```
Project (owner, project_members)
  └── Environment (owner, visibility=PRIVATE|SHARED, environment_members)
        └── 规则 / 缓存 key / 日志 / 统计 / 活动 / 版本 / 回收站
```

- `project_members(project_id, username, role)`：`role ∈ OWNER | EDITOR | VIEWER`。项目 owner 不重复写成员表，视为隐式 OWNER。
- `environment.owner`：共享环境的责任人；个人环境 owner 即使用者。可为空（迁移前遗留），空视为项目 owner。
- `environment.visibility`：`PRIVATE`（仅 owner、项目 owner 可见）/ `SHARED`（项目成员按角色或显式授权可见）。
- `environment_members(environment_id, username, permission)`：`permission ∈ VIEW | EDIT`；只对 `SHARED` 环境有意义，作为对项目角色的加授/细调。

### 3.2 身份

| 模式 | 身份 | 判定 |
| --- | --- | --- |
| 本机免登录 | `local` | 短路放行，所有项目/环境可读写；不建成员行、不建个人环境 |
| 认证 - ADMIN | 登录名，`ROLE_ADMIN` | 平台运维角色：**完全跨项目读写，不要求项目成员身份**；仍受登录会话约束 |
| 认证 - USER | 登录名，`ROLE_USER` | 仅 owner / 成员 / 被授权环境可见 |

### 3.3 动作矩阵

“项目 owner”= `projects.owner`；“环境 owner”= `environment.owner`（为空时回退项目 owner）。ADMIN 在所有项目中按“项目 owner”一列执行。

| 动作 | 项目 owner | 项目 EDITOR | 项目 VIEWER | 环境被授 EDIT | 环境被授 VIEW | 无关用户 |
| --- | --- | --- | --- | --- | --- | --- |
| 列项目 / 读项目 | 是 | 是 | 是 | — | — | 否（列表不出现，单资源 403） |
| 改 / 删项目、改 webhook | 是 | 否 | 否 | 否 | 否 | 否 |
| 查看 / 轮换 / 停用 Token | 是 | 否（仅掩码） | 否 | 否 | 否 | 否 |
| 列环境 | 全部 | 共享 + 自己被授 + 自己个人 | 同左但只读 | 该环境 | 该环境 | 不出现 |
| 建共享环境 | 是 | 否 | 否 | 否 | 否 | 否 |
| 建/删个人环境 | 自己的 | 自己的 | 自己的 | — | — | — |
| 改环境名/描述、删环境 | 是 | 环境 owner 时是 | 否 | 否 | 否 | 否 |
| 授权/撤销环境成员 | 是 | 自己拥有的共享环境 | 否 | 否 | 否 | 否 |
| 规则 / 缓存 读写 | 全部环境（含他人个人环境） | 有权环境 | 只读 | 该环境 | 只读 | 否 |
| 日志 / 统计 / 活动 / 版本 / 回收站 | 全部环境 | 有权环境 | 有权环境只读 | 该环境 | 该环境只读 | 否 |
| 导入 / 导出 | ADMIN 或项目 owner | 否 | 否 | 否 | 否 | 否 |

规则：

- 不可见资源一律 404（避免枚举）；可见但权限不足 403。环境 code 未知维持现有 404，不回落默认。
- 默认环境 `default` 为 `SHARED`，项目成员默认按项目角色获得访问，不因个人环境隔离而失去。
- 项目 owner 始终可以看到并读写所有环境（含他人个人环境），用于排障；个人环境对其他成员不可见（404）。
- 删除仍受现有引用保护：环境被规则/缓存引用返回 409（`ProjectService#deleteEnvironment`）。
- 环境 owner 不能移除项目 owner 的访问；共享环境至少保留一个 owner，最后一个 owner 不可删除授权，只能转移。

## 4. `dev-{user}` 个人环境

- 命名：`dev-` + slug(username)，slug = 小写、字母数字保留、其余折叠为 `-`、去首尾 `-`、最长 40。编码冲突时追加 `-2`、`-3`（以 `owner` 列判断归属，不以编码判断）。
- 创建：懒创建。用户首次在项目内列环境或访问环境资源时，幂等确保存在；不在迁移脚本里批量生成，避免存量项目膨胀。
- 属性：`visibility=PRIVATE`、`owner=username`、`isDefault=false`、不可设为默认环境。
- 可见性：owner 与项目 owner 可见；其他项目成员列表不出现，直接访问 404。
- 删除：owner 可删（仍需通过引用检查）；项目 owner 可删任意个人环境（运维兜底）。
- 个人环境不参与导出：导出包只包含共享环境及其规则；个人环境默认跳过并在 dry-run 计数中单列“跳过个人环境 N 个”。（避免把 A 的个人调试数据灌进 B。）
- Agent 侧：Agent 可用 `X-Mock-Env: dev-alice` 拉取规则，但这要求项目 token，见 §8 风险。

## 5. 共享环境 owner 授权

- 创建共享环境时，创建者成为 `environment.owner`（项目 owner 创建则 owner 可留空=项目 owner）。
- 环境 owner 可授权本项目已有用户：`VIEW` / `EDIT`；可撤销、可改权限。
- 授权对象必须是现存账号（按用户名精确匹配，大小写敏感，与登录一致）。不新增账号管理 API；前端用文本输入 + 用户名提示。
- 项目 owner 可改任何共享环境 owner、可绕过授权直接读写。
- 环境 owner 离职/账号不可用时的兜底：项目 owner 可强制转移 owner；不依赖被授权人操作。
- 个人环境不开放 `environment_members`。

## 6. 双模式兼容

| 检查点 | 本机模式 | 认证模式 |
| --- | --- | --- |
| `ProjectGuard#requireProject` | 直接放行 | owner / 成员 |
| 环境访问解析 | 全部放行 | 按 §3 矩阵 |
| 自动建个人环境 | 否 | 是（懒创建） |
| 迁移回填 | 跳过（没有账号） | 执行 |
| 现有脚本 | 不需登录，行为不变 | 需按新矩阵补成员/授权断言 |

实现上保留单一入口：`AccessControlService`（或扩展 `ProjectGuard`），内部先判 `authMode.isLocalMode()` 短路，再查成员/环境授权。所有 controller 已统一走 `ProjectGuard`（HTTP/Method/MQ/Cache/Log/Collaboration/Template/Portability/Project），在此扩展即可覆盖，不需要逐个 controller 重写。

## 7. 数据模型与迁移

### 7.1 新增表（均带唯一约束与索引）

```sql
project_members(
  id, project_id, username, role, created_at, updated_at,
  UNIQUE(project_id, username), INDEX(username)
)

environment_members(
  id, environment_id, username, permission, created_at, updated_at,
  UNIQUE(environment_id, username), INDEX(username)
)
```

`mock_environments` 增列：

```sql
owner       VARCHAR(128) NULL,
visibility  VARCHAR(16) NOT NULL DEFAULT 'SHARED'
```

### 7.2 回填（`SchemaMigrations`，幂等）

1. 每个项目：若 `project_members` 无 OWNER 行，插入 `(project_id, projects.owner, 'OWNER')`。
2. 每个环境：`owner = 项目 owner`（仅当为空）；`visibility` 维持 `SHARED`。
3. 不改 `projects.owner`，不重命名环境，不新建 `dev-*`。
4. 建索引：`idx_project_members_user`、`idx_env_members_user`、`idx_env_visibility`。
5. 列非空约束：`visibility` 可 `NOT NULL DEFAULT 'SHARED'`；`owner` 保持可空（空=项目 owner），避免 Hibernate 加列失败。
6. 回填日志输出行数，便于验收；重复启动不重复插入。

### 7.3 迁移后的等价性

迁移完成后，存量行为必须与现在完全一致：

- 项目 owner 能看到并操作自己的全部环境；
- 其他用户仍看不到项目（成员表只有 owner）；
- 默认环境仍是默认环境，`X-Mock-Env` 语义不变；
- 本机模式无任何变化。

## 8. 风险与取舍

| 风险 | 影响 | 处理 |
| --- | --- | --- |
| 项目令牌是项目级 | 能取到 Agent/Mock Token 的成员可绕过环境授权，读写任意环境 | 已收紧 `GET /tokens` 为项目 owner（+ADMIN）；Mock 与 Agent Token 均已改为每环境独立并按目标环境校验；旧 Mock token 兼容期只映射默认环境，旧 Agent token 兼容期可写全部环境（已确认 A 方案），两者均计划 2027-06-30 前关闭 |
| 日志/活动含他环境请求体 | 只按 UI 过滤会泄露 | 服务端按可见环境集合过滤；无环境参数时对非项目 owner 只返回可见环境；项目 owner 全量 |
| 个人环境命名冲突 | 两个用户 slug 相同 | 以 `owner` 判定归属，编码冲突追加序号；编码不可改，避免日志漂移 |
| 迁移半完成（只加表不收紧） | 一段时间内仍无隔离 | 分两阶段发布：先 schema+回填（行为不变），再启用校验；回填脚本幂等可重跑 |
| 环境删除/授权竞态 | 授权指向已删环境 | 外键式清理：删环境时同事务删 `environment_members`；授权校验实时查 |
| 用户被移除后个人环境遗留 | 数据占用 | 项目 owner 可删；不自动删，避免误删调试数据 |
| ADMIN 跨项目读取 | 越权与审计争议 | 已确认需要：ADMIN 完全跨项目读写；所有操作仍记入活动流与审计字段 |
| 回收站/版本按资源回查环境 | 权限绕过 | 所有按 ID 的读写先解析到 environmentId，再做环境校验；不能只查 projectId |
| 性能 | 每请求多次查询 | 单请求内缓存 `projectId → access`、环境集合；列表查询用 join 一次取可见环境 |

## 9. API 变更草案

新增：

```
GET    /api/projects/{id}/members                 项目成员（owner/成员可见）
POST   /api/projects/{id}/members                 {username, role} 仅项目 owner
PUT    /api/projects/{id}/members/{username}      {role}
DELETE /api/projects/{id}/members/{username}

GET    /api/projects/{id}/environments/{envId}/members     共享环境授权
POST   /api/projects/{id}/environments/{envId}/members     {username, permission}
PUT    /api/projects/{id}/environments/{envId}/members/{username}  {permission}
DELETE /api/projects/{id}/environments/{envId}/members/{username}

POST   /api/projects/{id}/environments/personal   幂等确保 dev-{user} 存在并返回

GET    /api/projects/{id}/environments/{envId}/mock-token        仅项目 owner，返回完整环境 token
POST   /api/projects/{id}/environments/{envId}/mock-token/rotate 轮换并重新启用
POST   /api/projects/{id}/environments/{envId}/mock-token/revoke 立即吊销
GET    /api/projects/{id}/environments/{envId}/agent-token        仅项目 owner，返回完整环境 Agent Token
POST   /api/projects/{id}/environments/{envId}/agent-token/rotate 轮换并重新启用
POST   /api/projects/{id}/environments/{envId}/agent-token/revoke 立即吊销
```

调整：

- `GET /api/projects`：返回 owner + 成员项目；`Project` DTO 增加 `access`（OWNER/EDITOR/VIEWER）。
- `GET /api/projects/{id}/environments`：只返回可见环境；DTO 增加 `owner`、`visibility`、`access`（MANAGE/EDIT/VIEW）、`personal`。
- `GET /api/projects/{id}`：成员可读；非成员 403（保持现状语义）。
- `GET /api/projects/{id}/tokens`：仅项目 owner。
- 环境相关规则/缓存/日志接口：环境 code 必须解析为可见环境；未知 404、无权 403。
- 导出：仅共享环境；预览结果增加 `skippedPersonalEnvironments`。

## 10. 前端改动

- 顶部环境选择器只渲染可见环境；个人环境标注“个人”，共享环境标注 owner。
- 环境管理页：共享环境显示授权成员列表（新增/改权限/移除）；个人环境不显示授权入口。
- 项目列表显示“我的 / 共享给我”，成员项目只显示其角色允许的操作。
- Token 面板：非项目 owner 只显示掩码与说明，不提供“显示完整令牌”按钮；环境管理表显示每环境 token 归属与有效/吊销状态，项目级 Mock Token 标注 Deprecated 兼容期。
- 日志页：环境筛选只列可见环境；默认不跨环境聚合（项目 owner 可看全部）。
- 无权限访问时展示 403/404 对应空态，不泄露资源是否存在。

## 11. 验收设计

新增 `scripts/verify-user-isolation.sh`（认证模式，临时实例，使用 `MOCK_ADMIN_USER` + `MOCK_USER_USER` 两个账号即可覆盖）：

1. 迁移等价性：存量项目 owner 登录可见全部旧环境；第二用户看不到该项目。
2. 项目共享：owner 把 user1 加为 EDITOR，user1 可见项目与共享环境；移除后立即不可见。
3. 个人环境：admin、user1 各自懒创建 `dev-admin` / `dev-user1`；互相列表不可见，直连 404。
4. 共享环境授权：admin 的环境授权 user1 VIEW，user1 不能写规则（403）；升为 EDIT 后可写；撤销后 403。
5. 默认环境：成员未授权也可用 `default`（按项目角色）；未知环境仍 404，不回落。
6. 规则/缓存/MQ/日志/统计/活动/版本/回收站：逐项按 §3 矩阵断言读写与过滤。
7. 令牌：user1 调 `/tokens` 403；owner 200；环境 token 的跨环境/轮换/吊销由 `verify-environment-tokens.sh` 单独覆盖。
8. 导出：只含共享环境；个人环境规则不出现。
9. 本机模式回归：`verify-local-noauth.sh` 通过，且不产生个人环境/成员行。
10. 迁移脚本幂等：同一库重启两次，成员/owner 回填行数不增长。

回归：现有 `verify-security.sh`（第二用户 403）、`verify-import-export.sh`（99 项）、`verify-environments.sh`（64 项）、`verify-mq-cache-environments.sh`（67 项）全部通过；前端构建通过。

## 12. 实施拆分建议（后续编码，不在本设计批）

1. **schema + access service + 回填**：新增表/列、`AccessControlService`、列表过滤、迁移与等价性测试。行为仍是“owner 可见”，不加新限制。
2. **环境授权 + 个人环境 + 写校验**：成员/环境授权 API、懒创建、写路径 403、日志/活动过滤、令牌收紧。
3. **前端 + 端到端脚本 + README**：环境选择器/管理页/成员面板、`verify-user-isolation.sh`、文档与全量回归。

每步独立 commit，工作区 clean；阶段末跑两种模式全量回归 + 前端构建。

## 13. 已确认口径（2026-12-08）

1. **ADMIN**：完全跨项目读写，不限项目（覆盖原“默认不跨项目”设计）。
2. **项目 EDITOR**：默认拥有全部共享环境的写权限，环境授权只用于加授或把个别环境调整为只读。
3. **个人环境**：项目 owner 可读写他人个人环境，便于排障；其他项目成员不可见（直连 404）。

以上口径已按三步实施并提交：schema/回填、授权与写校验、前端与端到端脚本。
