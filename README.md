# Mock Platform（团队内部 Mock 平台 MVP）

一个可独立运行的前后端 Mock 平台，覆盖四类 Mock 能力：

1. **HTTP 接口 Mock**：统一入口 `/mock/{projectCode}/**`，支持路径/方法/请求头/Query 匹配，可配置状态码、响应体、Content-Type、延迟。
2. **Java 方法 Mock**：通过 ByteBuddy `-javaagent` 拦截指定类的静态/实例方法，返回平台配置的 JSON；附带可运行的 demo。
3. **消息 Mock**：内置 Topic 模拟，支持消息投递、消费、规则自动回复、消息记录查询（不依赖 Kafka/RabbitMQ）。
4. **缓存 Mock**：内置 Redis 风格的 key/value 读写、TTL、删除与清空（不依赖 Redis）。

并提供 Web 管理台：登录、项目/环境管理、四类规则 CRUD、调用日志、在线调试。

> **运行模式（默认本机免登录）**
>
> 默认以**本机单用户模式**运行：打开 Web 管理台直接进入控制台，不出现登录页；所有请求使用固定身份 `local`，界面显示“本机用户”，`owner` / `createdBy` / `updatedBy` 也记录为 `local`。
>
> 只有**显式配置认证**（`MOCK_ADMIN_PASSWORD` / 第二账号，或 `MOCK_AUTH_ENABLED=true`）时才启用登录；`app_users` 里的历史账号会保留，但不再自动触发认证。绑定非 `127.0.0.1` / `::1` 且没有任何认证配置时，进程会明确拒绝启动。默认仍只绑 `127.0.0.1`。
>
> **本机单用户模式仅适合本机单用户使用；多人共用或对外访问必须开启认证。** 免登录模式没有跨用户 / 跨项目的授权边界，任何能访问该端口的人都能读写全部项目。非 loopback 绑定但未配置账号时，进程会明确拒绝启动。

---

## 1. 技术栈、端口与鉴权

| 层 | 技术 |
| --- | --- |
| 后端 | Java 17（目标字节码）、Spring Boot 3.3.5、Spring Security 6、Spring Data JPA、H2 文件库、Jakarta Validation、springdoc-openapi、Lombok |
| Java Agent | ByteBuddy 1.15.11、Jackson 2.17.2，`maven-shade-plugin` 打可执行 agent jar |
| 前端 | Vue 3、Vite 5、Element Plus、Pinia、Vue Router、Axios |
| 构建 | Maven 3.9、Node 22 / npm 10 |

默认端口与地址（均可通过环境变量覆盖）：

- 后端：`127.0.0.1:8081`（`BACKEND_PORT`、`SERVER_ADDRESS`）
- 前端：`127.0.0.1:5173`（`FRONTEND_PORT`）
- Swagger UI：`http://localhost:8081/swagger-ui.html`（认证模式下需登录；本机免登录模式可直接访问）
- H2 控制台：已关闭（`spring.h2.console.enabled=false`）

鉴权与隔离（P0）：

- **模式判定（认证 opt-in）**：默认 `local`（本机单用户、免登录）。只有显式配置才启用 `authenticated`：`MOCK_AUTH_ENABLED=true`，或配置了 `MOCK_ADMIN_PASSWORD`（或第二账号）。**历史 `app_users` 账号会保留，但不再作为认证开关**。监听非 `127.0.0.1` / `::1` 且无认证配置时拒绝启动；`MOCK_AUTH_ENABLED=false` 不能覆盖已配置的凭据。
- **免登录模式安全边界**：固定身份 `local`（显示名“本机用户”，角色 `ADMIN`）；`owner` / `createdBy` / `updatedBy` 记 `local`；不做项目归属校验（没有跨用户 / 跨项目授权边界）。为避免反向代理绕过，Host 不是 `localhost` / `127.0.0.1` / `[::1]`，或请求带 `X-Forwarded-For` 时直接返回 403 `LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED`，提示“请开启认证后从外部访问”。
- **认证模式**：除 `/api/health`、`/api/auth/login`、`/api/auth/me`、`/mock/**`、`/api/agent/**`（Agent Token 在 Controller 内校验）外，所有 `/api/**`、`/v3/api-docs/**`、`/swagger-ui/**` 都要求登录会话。
- **账号初始化**：默认 `local` 模式不再创建 `admin/admin123`。启用认证时优先使用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD`（配置的密码不强制修改；仍禁止把新密码设为 `admin123`）。仅显式 `MOCK_AUTH_ENABLED=true` 且未设置密码时，启动日志会打印一次随机临时口令，并要求首次登录强制改密。已存在的账号不会被环境变量静默重置。
- **从旧版本升级**：`app_users` 中已有的账号**保留且不清空**，但不再让实例自动进入认证模式；升级后若仍希望登录，请显式设置 `MOCK_ADMIN_PASSWORD`（或 `MOCK_AUTH_ENABLED=true`）再重启。恢复免登录不需要删除账号。
- **非 loopback 启动保护**：绑定 `0.0.0.0` / 具体网卡但未配置账号时，启动直接失败并提示配置 `MOCK_ADMIN_PASSWORD` 或 `MOCK_AUTH_ENABLED=true`，不会静默裸奔。
- 可选第二账号（用于隔离验证/多人）：同时设置 `MOCK_USER_USER` 与 `MOCK_USER_PASSWORD` 才会创建，角色 `USER`，首次登录不要求改密。
- 修改密码：`POST /api/auth/change-password`，提交 `oldPassword` / `newPassword`；新密码至少 8 位且不能是 `admin123`，使用 BCrypt 保存，旧密码立即失效。本机免登录模式下该接口返回 400。
- 会话 cookie：`HttpOnly`、`SameSite=Lax`；CORS 只允许 `MOCK_CORS_ALLOWED_ORIGINS`（默认 `http://localhost:5173,http://127.0.0.1:5173`），不允许 `*`，允许 credentials。所有改变状态的 `/api/**`、`/mock/**` 请求还会校验 `Origin` / `Referer`（跨站来源返回 403 `CSRF_ORIGIN_REJECTED`），两种模式都生效。
- **项目归属与成员**：认证模式下项目有 `owner`，并可通过 `project_members` 共享给 `EDITOR` / `VIEWER`；平台 `ADMIN` 可跨项目读写。单项目配置（改名、删除、Webhook）与 Token 仍仅项目 owner（或 ADMIN）。本机免登录模式下不校验归属，所有项目均可见可改。
- **审计字段**：Project、HTTP/方法规则、MQ Topic/MQ Rule、缓存条目均带只读的 `createdBy` / `updatedBy`，创建/更新时自动记录当前身份（`local` 或真实登录用户）；字段结构在两种模式下保持一致。
- Java Agent：每个环境有独立 `agentToken`，Agent 请求 `/api/agent/**` 必须带目标环境的 `X-Agent-Token`（或 `token` 参数），否则 401；唯一例外是本机免登录模式下来自回环的请求（可省略 token，响应头 `X-Agent-Token-Mode: LOCAL_LOOPBACK`）。上报的 `environment` 必须与 token 所属环境一致。项目级旧 Token 在兼容期内仍可写全部环境（详见 5.3）。
- Token 脱敏：项目/环境列表与所有普通响应只返回 `agentTokenMasked` / `mockTokenMasked`（`****` + 后四位）和启用状态。完整项目 Agent Token 通过 `GET /api/projects/{id}/tokens`，完整环境 Mock/Agent Token 通过 `GET /api/projects/{id}/environments/{envId}/mock-token` / `.../agent-token` 显式获取（认证模式均要求项目 owner 或 ADMIN）；日志、错误信息和列表响应都不包含完整 Token。免登录模式不放松该策略。
- `/mock/**`：默认仅在 `127.0.0.1` 监听时公开；一旦监听非 loopback 地址（或设置 `mock.require-token=true`），必须携带目标环境的独立 `mockToken`（`X-Mock-Token` 或 `?token=`），否则 401。旧项目级 token 仅在兼容期内、且只对默认环境有效（详见 5.3）。

> 本机实际运行时 JDK 为 21，`pom.xml` 以 `release=17` 编译，因此产物可在 Java 17+ 运行。

---

## 2. 目录与模块

```
mock-platform/
├── pom.xml                 # Maven 聚合父工程（backend / mock-agent / mock-annotations / demo-app）
├── start.sh                # 一键启动后端 + 前端（默认 8081/5173）
├── stop.sh                 # 停止由 start.sh 启动的进程
├── scripts/
│   ├── demo-method.sh      # Java Agent 方法 Mock 演示（自动获取 agent token）
│   ├── verify-all.sh           # 四类 Mock 端到端验收（自动识别模式）
│   ├── verify-security.sh      # 鉴权/隔离/CORS/监听地址/Agent Token 验收（认证模式）
│   ├── verify-local-noauth.sh  # 本机免登录模式 + 认证门禁验收（临时多端口实例）
│   ├── verify-auth-mode-policy.sh # 历史账号不触发认证 / 显式认证 / 非 loopback 拒绝验收
│   ├── verify-legacy-upgrade.sh # 旧库缺 environment_id 的补列/回填/收紧验收（临时 18086）
│   ├── verify-hardening.sh     # 强制改密 + Token 脱敏/显式获取验收（临时 8083）
│   ├── verify-http-completeness.sh # Body 匹配 + 多值响应头 + 规则排序验收（自动识别模式）
│   ├── verify-observability.sh # 命中原因/规则 ID/耗时/脱敏 验收（自动识别模式）
│   ├── verify-environments.sh  # 环境隔离验收（自动识别模式）
│   ├── verify-import-export.sh # 导入导出验收（需认证实例 + 普通用户）
│   ├── verify-rule-templates.sh # 规则模板版本/导出导入验收（自动识别模式）
│   ├── verify-mq-cache-environments.sh # MQ 规则/缓存环境隔离验收（自动识别模式）
│   ├── verify-user-isolation.sh # 用户隔离/个人环境/共享环境授权验收（需认证实例 + 第二账号）
│   ├── verify-environment-tokens.sh # 每环境 Mock Token/旧项目 Token 兼容验收（临时 18082）
│   ├── verify-agent-status.sh  # 心跳/在线离线/规则校验验收（临时 8083）
│   ├── verify-annotation-mock.sh # @Mock 注解自动发现验收（临时 8086 + 可选 UI 冒烟）
│   └── verify-annotation-ui.mjs  # @Mock 草稿确认的 1280x800 UI 冒烟（CDP）
├── backend/
│   └── src/main/java/com/example/mockplatform/
│       ├── controller/     # REST 接口 + /mock 统一入口
│       ├── service/        # HTTP/方法/MQ/缓存/日志/项目等业务逻辑
│       ├── repository/     # Spring Data JPA Repository
│       ├── entity/         # JPA 实体
│       ├── dto/            # 请求/响应记录类型
│       ├── security/       # SecurityConfig、CurrentUser、ProjectGuard、AgentTokenAuth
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

### 请求链路

```
浏览器 (Vue @5173, 会话 cookie)
   │  /api/**、/mock/**（Vite dev proxy -> 127.0.0.1:8081）
   ▼
Spring Boot (127.0.0.1:8081)
   ├── /api/auth/**  -> 登录/登出/当前用户（session）
   ├── /api/**       -> Spring Security 鉴权 -> Controller -> ProjectGuard 归属校验
   ├── /mock/{projectCode}/** -> 公开，HttpMockService 匹配规则 -> 响应/日志
   └── /api/agent/** -> Agent Token 校验 -> 下发方法规则、接收命中上报

业务 JVM (demo-app) -- -javaagent:mock-agent.jar=token=... --> /api/agent/rules
                                                          └────> /api/agent/hits
```

---

## 3. 启动

### 3.1 前置：Maven 与 npm 源

本机中央仓库不可达时，使用项目外的本地 Maven 与镜像配置：

```bash
~/tools/apache-maven-3.9.11/bin/mvn -v
~/tools/apache-maven-3.9.11/bin/mvn -B -s ~/tools/maven-settings-aliyun.xml package -DskipTests
```

`start.sh` 会优先使用 `~/tools/apache-maven-3.9.11/bin/mvn` 和 `~/tools/maven-settings-aliyun.xml`（可用 `MVN` / `MVN_SETTINGS` 覆盖），找不到时退回 PATH 上的 `mvn`。npm 依赖建议使用国内镜像：

```bash
cd frontend && npm install --registry=https://registry.npmmirror.com
```

### 3.2 一键启动（推荐）

```bash
cd /path/to/mock-platform
./start.sh
```

脚本行为：

- 三个 jar 任一缺失时执行 `mvn -B -q package -DskipTests`（优先本地 Maven + aliyun 镜像）；
- `frontend/node_modules` 缺失时执行 `npm install`；
- 启动后端（`127.0.0.1:8081`）并等待 `/api/health` 就绪；
- 启动 Vite 开发服务器（`127.0.0.1:5173`）；
- PID 写入 `logs/backend.pid`、`logs/frontend.pid`。

访问：

- Web 管理台：<http://localhost:5173>（默认本机免登录，直接进入控制台；配置账号后才会出现登录页）
- 后端健康检查：<http://localhost:8081/api/health>

停止：

```bash
./stop.sh
```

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

### 3.3 手动启动

后端：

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

前端（另开终端）：

```bash
cd /path/to/mock-platform/frontend
npm install --registry=https://registry.npmmirror.com
npm run dev            # 默认代理到 http://127.0.0.1:8081
# 后端换端口时：BACKEND_PORT=8082 npm run dev
```

前端生产构建：

```bash
cd frontend
npm run build          # 输出 frontend/dist
```

### 3.4 数据持久化与备份

- 默认使用 H2 文件库：`jdbc:h2:file:./data/mockdb`（相对启动目录，即项目根目录 `data/mockdb.mv.db`）。
- 首次启动自动初始化 `DEMO` 项目及示例规则；已存在 `DEMO` 时不会重复插入。
- 历史数据会在启动时补齐 `owner=admin` 与 `agentToken`。
- H2 控制台已关闭；需要排查数据时请先停服务并复制 `data/` 目录，再用 H2 工具离线打开。
- 清空数据：停止后端后删除 `data/` 下数据库文件，重启即可重新初始化。
- P0 改造前的备份位于 `backups/mockdb-20261207-150625.mv.db`（与原始 `data/mockdb.mv.db` 一致）。

### 3.5 切换 MySQL（可选）

已提供 `application-mysql.yml`，但未在真实 MySQL 上验证：

```bash
MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_DB=mock_platform \
MYSQL_USER=root MYSQL_PASSWORD=yourpass \
java -jar backend/target/mock-platform-backend.jar --spring.profiles.active=mysql
```

需要 MySQL 8 与已创建的数据库（`ddl-auto=update` 自动建表）。

---

## 4. 登录与访问 API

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

# 项目列表：仅掩码 Token + 状态，含 owner、createdBy/updatedBy
curl -s -b "$COOKIE" "$BASE/api/projects"

# 显式获取完整 Agent Token（仅项目 owner）；mockToken 字段已 deprecated
curl -s -b "$COOKIE" "$BASE/api/projects/1/tokens"

# 每环境 Mock Token：列出环境后按环境 id 获取完整值
curl -s -b "$COOKIE" "$BASE/api/projects/1/environments" | jq '.[] | {id,code,name,owner,mockTokenMasked,mockTokenEnabled,isDefault}'
curl -s -b "$COOKIE" "$BASE/api/projects/1/environments/<envId>/mock-token" | jq '{environmentCode,token,enabled,owner}'
```

Token 管理（认证模式需登录且为项目 owner；本机免登录模式直接可操作）：

```bash
# 项目级旧 Agent Token（兼容期）：轮换后旧值立即 401；新接入请用环境 Agent Token
curl -s -b "$COOKIE" -X POST "$BASE/api/projects/1/agent-token/rotate" | jq '{agentTokenMasked,agentTokenEnabled,updatedBy,updatedAt}'
curl -s -b "$COOKIE" "$BASE/api/projects/1/tokens" | jq '{agentToken,agentTokenDeprecated,agentTokenScope,mockToken,mockTokenDeprecated,mockTokenScope}'

# 环境级 Token：reveal / rotate / revoke（Mock 与 Agent 同构）
curl -s -b "$COOKIE" "$BASE/api/projects/1/environments/2/agent-token" | jq '{environmentCode,enabled,token}'
curl -s -b "$COOKIE" -X POST "$BASE/api/projects/1/environments/2/agent-token/rotate" | jq '{environmentCode,enabled,token}'

# 吊销 / 启用 Agent Token
curl -s -b "$COOKIE" -X POST "$BASE/api/projects/1/agent-token/disable"
curl -s -b "$COOKIE" -X POST "$BASE/api/projects/1/agent-token/enable"

# 轮换 / 吊销环境 Mock Token（旧值立即失效；轮换会重新启用）
curl -s -b "$COOKIE" -X POST "$BASE/api/projects/1/environments/<envId>/mock-token/rotate" | jq '{environmentCode,token,enabled}'
curl -s -b "$COOKIE" -X POST "$BASE/api/projects/1/environments/<envId>/mock-token/revoke" | jq '{environmentCode,tokenMasked,enabled}'
```

管理台「项目 / 环境」页的 `Token` 菜单在点击「查看 / 复制」时才请求 `/tokens`；环境管理表中的每环境 `Token` 按钮同理。完整 Token 只保存在当前弹窗内，复制后 30 秒自动隐藏，关闭弹窗立即清空，不写入 `localStorage` 或 Pinia。轮换与吊销仍有二次确认。

后续章节的 `/api/**` curl 在认证模式下默认已执行上面的登录并带上 `-b "$COOKIE"`；本机免登录模式无需 cookie。`/mock/**` 与健康检查两种模式都无需登录。

---

## 5. 新项目从 0 到 1 接入

以项目编码 `PAY` 为例：

1. **打开管理台**：打开 <http://localhost:5173>。默认本机免登录直接进入控制台；若已启用认证，用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` 登录，临时口令按提示修改。
2. **创建项目**：进入「项目 / 环境」→「新建项目」，编码填 `PAY`（仅字母数字下划线短横线）。保存后项目列表会出现该项目，并自动生成 `agentToken`。
3. **拿到项目编码与 id**：

   ```bash
   curl -s -b "$COOKIE" "$BASE/api/projects" | jq '.[] | {id,code,name,owner,agentTokenMasked,agentTokenEnabled}'
   curl -s -b "$COOKIE" "$BASE/api/projects/<项目 id>/tokens" | jq '{agentToken}'
   curl -s -b "$COOKIE" "$BASE/api/projects/<项目 id>/environments" | jq '.[] | {id,code,isDefault,mockTokenMasked,mockTokenEnabled}'
   curl -s -b "$COOKIE" "$BASE/api/projects/<项目 id>/environments/<默认环境 id>/mock-token" | jq '{environmentCode,token}'
   ```

4. **让 HTTP Mock 生效**：在「HTTP Mock」页新建规则，或在命令行创建：

   ```bash
   curl -s -b "$COOKIE" -X POST "$BASE/api/projects/<projectId>/http-rules" \
     -H 'Content-Type: application/json' \
     -d '{"name":"pay query","path":"/pay/orders/{id}","method":"GET","statusCode":200,
          "contentType":"application/json","responseBody":"{\"paid\":true}","delayMs":50,
          "priority":0,"enabled":true}'
   curl -s "$BASE/mock/PAY/pay/orders/123"
   ```

   本机 `127.0.0.1` 监听时无需 Token。**开放局域网必须开启 Token**：`server.address` 非 loopback（或设置 `mock.require-token=true`）后，请求必须带 `X-Mock-Token: <目标环境 token>`，非默认环境同时带 `X-Mock-Env: <环境编码>`，否则 401。环境 token 在「项目 / 环境」→「环境管理」→ 行内 `Token` 查看/复制；旧项目 token 仅兼容期内对默认环境有效（详见 5.3）。

   业务侧只需把目标服务地址从真实服务切到 `http://<mock-host>:8081/mock/PAY`（路径保持不变），无需登录。

5. **方法 Mock（可选）**：在「方法 Mock」页按“类名 + 方法名 + 参数匹配”配置规则，业务 JVM 增加启动参数：

   ```bash
   java -javaagent:/path/to/mock-agent.jar=server=http://localhost:8081,projectCode=PAY,token=<PAY 的 agentToken>,refreshSeconds=3,heartbeatSeconds=10 \
     -cp ... com.example.YourMain
   ```

   `refreshSeconds=0` 表示仅启动时拉取一次。Token 在「项目 / 环境」页点 `Token` 查看/复制。Agent 启动即上报心跳，项目页可看到在线状态、PID/主机、加载规则数和规则校验失败清单。

6. **MQ / 缓存 Mock**：在「消息 Mock」「缓存 Mock」页创建 Topic/规则、读写缓存。当前仅提供 REST 模拟（无 Kafka/Redis SDK 适配），业务代码可通过一层轻量 Adapter 把本地发送/读取切换到平台 REST 接口。

7. **看日志**：业务调用后进入「调用日志」，可按 HTTP/METHOD/MQ/CACHE 与环境过滤，核对命中规则与请求/响应摘要。

---

## 5.1 环境（P0-6）

环境用于在同一项目内隔离不同阶段（如 dev / test / prod）的规则。

- **编码（code）不可变**：创建后不可修改、项目内唯一，`X-Mock-Env` 只接受编码，不接受显示名；显示名可随时修改，改名不影响已有引用。
- **默认环境**：每个项目自动创建且仅有一个默认环境（`code=default`）。请求未携带 `X-Mock-Env` 时使用默认环境。
- **未知环境不回落**：携带 `X-Mock-Env` 但环境不存在时返回 HTTP 404，响应体 `matched=false`、`missReason=ENV_NOT_FOUND`，并记录带请求环境名的调用日志；绝不静默使用默认环境。
- **严格隔离**：请求环境 A 只匹配 `environmentId=A` 的 HTTP / 方法 / MQ 规则与缓存 key，不做默认环境兜底，也没有“所有环境生效”的全局规则。新建规则默认归属当前环境，`environmentId` 必须属于当前项目且非空。
- **存量数据**：启动时自动把 `environmentId` 为空或不属于本项目的规则（含 MQ 规则、缓存 key）迁移到项目默认环境，并补齐缺失的默认环境。
- **删除保护**：默认环境不可删除；删除其他环境前检查 HTTP / 方法 / MQ 规则与缓存 key 引用，存在引用返回 409 并给出数量，无引用才允许删除，不会留下悬空 `environmentId`。
- **Agent**：方法规则只加载 Agent 参数 `environment` 对应环境的规则；未传时使用默认环境，环境不存在时规则拉取/心跳返回明确错误。
- **MQ / 缓存**：Topic 与消息记录仍为项目级容器；自动回复规则与缓存 key 随环境隔离，同名规则/key 可在不同环境共存，未知环境 404 不回落。缓存条目唯一约束为 `(project_id, environment_id, cache_key)`。

---

## 5.2 按用户隔离与共享环境授权（P1）

同一项目内的多个登录用户各自拥有调试空间，同时共享环境可以按人授权。本机免登录模式（固定身份 `local`）不受影响。

- **角色**：项目 owner（`projects.owner`，隐式 OWNER）> EDITOR > VIEWER；平台 ADMIN 可跨项目读写。项目 owner 可添加/移除成员、修改成员角色，OWNER 不能通过成员 API 授予。
- **ADMIN**：完全跨项目读写，不要求是项目成员；仍不能绕过登录。
- **EDITOR / VIEWER**：`EDITOR` 默认可写本项目全部共享环境，`VIEWER` 默认只读；共享环境可对单个成员加授 `EDIT` / `VIEW`，覆盖项目角色的默认权限（可升可降）。
- **个人环境**：编码 `dev-{username}`，`visibility=PRIVATE`。项目编辑者首次列环境时懒创建；项目 owner 通过 `POST /api/projects/{id}/environments/personal` 显式创建（幂等）。其他成员在列表中看不到，直接访问返回 404；个人环境不可授权、不参与导出。项目 owner 可读写成员的个人环境，用于排障。
- **共享环境写权限**：创建共享环境、删除环境、改名、授权仅项目 owner；环境 owner 可管理自己拥有的共享环境。环境不可见 = 404，可见但权限不足 = 403，未知环境编码仍为 404 且不回落默认。
- **可观测数据**：HTTP / 方法 / MQ 规则、缓存 key、调用日志、统计、活动流、规则版本、回收站均按当前用户可见环境过滤；项目 owner 与 ADMIN 看全部。MQ Topic 与消息记录仍为项目级。
- **Token**：项目级 `GET /api/projects/{id}/tokens`、项目 Agent Token 轮换/吊销仅项目 owner（或 ADMIN）；Mock 与 Agent Token 均已下沉到环境，管理接口为 `GET|POST /api/projects/{id}/environments/{envId}/mock-token[...]` 与 `.../agent-token[...]`，同样仅项目 owner（或 ADMIN）。其他成员在列表只能看到脱敏值，前端不展示完整 Token 入口。
- **成员 API**：`/api/projects/{id}/members`（CRUD）、`/api/projects/{id}/environments/{envId}/members`（共享环境授权 CRUD）。移除成员会同步清理其全部环境授权。
- **验收**：认证实例（含 `MOCK_USER_USER` / `MOCK_USER_PASSWORD`）上运行 `BASE_URL=http://127.0.0.1:8083 bash scripts/verify-user-isolation.sh`，覆盖允许与拒绝两类路径。

---

## 5.3 每环境 Token（Mock / Agent）与旧 Token 迁移（P1）

`/mock/**` 与 `/api/agent/**` 的凭证都与目标环境绑定，项目级 token 不再能跨环境调用/上报。

### 5.3.1 环境 Mock Token

- **生成**：每个环境（含默认、共享、个人环境）都有独立的 64 字符 `mockToken`。新建环境时生成；升级存量库时启动回填，无需手工补数据。
- **绑定**：`X-Mock-Token`（或 `?token=`）必须与 `X-Mock-Env` 指向的环境匹配。默认环境可省略 `X-Mock-Env`；非默认环境必须显式携带，且 token 必须是该环境的。跨环境使用返回 401；`X-Mock-Env` 不存在仍返回 404。
- **展示**：环境列表只返回 `mockTokenMasked`（`****` + 后四位）和 `mockTokenEnabled`；完整值仅项目 owner（或 ADMIN）通过 `GET /api/projects/{id}/environments/{envId}/mock-token` 获取。管理台“环境管理”表的 `Mock Token` 列显示归属、掩码和有效/已吊销状态。
- **轮换 / 吊销**：`POST .../mock-token/rotate` 立即生成新值并重新启用，旧值马上 401；`POST .../mock-token/revoke` 立即失效，恢复需再次轮换。两个接口均仅项目 owner（或 ADMIN），其他用户 403。
- **旧项目 Token 兼容期**：`GET /api/projects/{id}/tokens` 仍返回项目级 `mockToken`，但响应带 `mockTokenDeprecated=true`、`mockTokenScope="default"`。该 token 继续可用，**只映射默认环境**；非默认环境一律 401。
- **Deprecated 标记**：使用旧 token 时，`/mock` 响应头带 `X-Mock-Token-Mode: LEGACY_PROJECT_DEFAULT_ENV` 和 `X-Mock-Token-Deprecated`，调用日志的 `diagnostics` 记录 `tokenMode` 与 `tokenDeprecated=true`；使用环境 token 时响应头为 `X-Mock-Token-Mode: ENVIRONMENT`。
- **兼容开关**：`mock.legacy-project-token-compat`（环境变量 `MOCK_LEGACY_PROJECT_TOKEN_COMPAT`，默认 `true`）。设为 `false` 后旧项目 token 立即 401，适合在预发环境提前验证。

### 5.3.2 环境 Agent Token

- **生成**：每个环境都有独立的 64 字符 `agentToken`；新建环境与启动回填行为与 Mock Token 一致。环境列表只返回 `agentTokenMasked` / `agentTokenEnabled`，完整值仅项目 owner（或 ADMIN）通过 `GET /api/projects/{id}/environments/{envId}/agent-token` 获取；“环境管理”表新增 `Agent Token` 列，同一 `Token` 弹窗可查看/复制/轮换/吊销两类 Token。
- **绑定**：Agent 的规则拉取、心跳、注解上报、命中上报都先解析 `environment`（缺省为默认环境），再用 token 校验。环境 token 只接受**本环境**的上报；跨环境返回 401；未知环境编码先返回 404，不会回落到默认环境。请求头 `X-Agent-Token` 或 `?token=` 均可。本机免登录模式下，来自回环且未带 token 的 Agent 请求按本机信任放行（`X-Agent-Token-Mode: LOCAL_LOOPBACK`）；认证/共享实例仍必须携带 token。
- **轮换 / 吊销**：`GET|POST .../agent-token[...]` 与 Mock Token 同构，仅项目 owner（或 ADMIN）；轮换后旧值立即 401，吊销后需再次轮换恢复。吊销项目级旧 Token 不会影响环境 token，反之亦然。
- **旧项目 Agent Token 兼容期**：`GET /api/projects/{id}/tokens` 仍返回项目级 `agentToken`，响应带 `agentTokenDeprecated=true`、`agentTokenScope="all"`。兼容期内该 token **仍可写本项目全部环境**（这是已确认的 A 方案）；新接入必须使用环境 Agent Token。
- **Deprecated 标记**：使用旧项目 token 时，`/api/agent/**` 响应头带 `X-Agent-Token-Mode: LEGACY_PROJECT_ALL_ENV` 和 `X-Agent-Token-Deprecated: true`，后端同时写 WARN 日志；使用环境 token 时响应头为 `X-Agent-Token-Mode: ENVIRONMENT`。
- **兼容开关**：`mock.legacy-agent-token-compat`（环境变量 `MOCK_LEGACY_AGENT_TOKEN_COMPAT`，默认 `true`）。设为 `false` 后旧项目 Agent Token 立即 401。

### 5.3.3 迁移与截止

- **迁移指引**：
  1. 在“项目 / 环境”→“环境管理”逐个环境点 `Token`，分别复制环境 Mock Token 与环境 Agent Token；或调用对应 reveal 接口。
  2. Mock 调用方改为 `X-Mock-Token: <目标环境 token>`，非默认环境同时带 `X-Mock-Env: <环境编码>`。
  3. Agent 参数改为 `token=<目标环境 agentToken>`，并确保 `environment=<该环境编码>`；先在一个环境验证响应头为 `X-Mock-Token-Mode: ENVIRONMENT` / `X-Agent-Token-Mode: ENVIRONMENT`，再推广。
  4. 全部迁移完成后，在预发设置 `MOCK_LEGACY_PROJECT_TOKEN_COMPAT=false` 与 `MOCK_LEGACY_AGENT_TOKEN_COMPAT=false` 观察无 401 后，生产再关闭。
- **截止口径**：两类旧 Token 的兼容期都到 **2027-06-30**；到期前通过上述开关关闭，随后在下个次版本移除 `Project.mockToken` / `Project.agentToken` 与相关兼容代码。开关不按系统时间自动过期，避免升级窗口内突然断流；请以运维关闭动作为准。
- **验收**：`./scripts/verify-environment-tokens.sh` 在临时 18082 实例（非 loopback + 强制 token）覆盖生成、跨环境拒绝、未知环境 404、轮换/吊销旧值失效、非 owner 403、旧 Mock token 仅默认环境、旧 Agent token 全部环境与 deprecated 标记。

---

## 6. HTTP Mock

- 统一入口：`/mock/{projectCode}/**`，例如 `/mock/DEMO/api/users/1`。
- 环境选择：请求头 `X-Mock-Env: <环境编码>`；缺省使用项目默认环境，未知编码返回 404 + `missReason=ENV_NOT_FOUND`（详见 5.1）。
- 访问控制：监听 `127.0.0.1` 且未开启 `mock.require-token` 时公开；否则必须带目标环境的 `X-Mock-Token` 或 `?token=`，错误/缺失返回 401。旧项目级 token 兼容期内只对默认环境有效（详见 5.3）。**开放局域网必须开 token。**
- 路径支持：精确匹配、`*` 匹配单段、`{var}` 匹配单段、`**` 匹配任意多段。
- 请求头：值为 `*` 表示只要求存在；否则大小写不敏感地做“包含”匹配。
- Query：值为 `*` 表示只要求存在；否则大小写不敏感地做等值匹配。
- 匹配条件顺序：先 path / method，再 header、query，最后 body。只有全部条件都满足才会命中。
- 命中响应会带 `X-Mock-Rule-Id`、`X-Mock-Delay-Ms` 响应头；调用日志同时记录 `ruleId` / `ruleName` / 规则 owner。
- 有效期：新建规则默认 24 小时（可改 1h/1d/7d/永久）；停用或到期后该路径返回 `404 NO_RULE`，不会回落真实接口。
- 未命中返回 404，JSON 中包含 `"matched": false` 与 `No mock rule matched this request`。

### 6.1 规则排序（同优先级不会误抢）

启用规则按以下顺序逐项比较，取第一条全部条件命中的规则：

1. `priority` 降序；
2. 有 body 匹配（`bodyMatchType != NONE`）优先于无 body；
3. header + query 条件数量多者优先；
4. path 字面段数量多者优先；
5. path 通配段（`*` / `**` / `{var}`）数量少者优先；
6. `id` 升序。

因此同 path / method / priority 下，通用规则不会抢掉更具体的 body 规则。日志和 `X-Mock-Rule-Id` 可直接看到实际命中的规则。

### 6.2 Body 匹配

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

### 6.3 响应头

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

### 6.4 示例

种子数据：

```bash
# 200 + 示例 JSON + 20ms 延迟（无需登录）
curl -i http://localhost:8081/mock/DEMO/api/users/1

# Query 命中 keyword=mock
curl 'http://localhost:8081/mock/DEMO/api/search?keyword=mock'

# 未命中 -> 404 明确提示
curl -i http://localhost:8081/mock/DEMO/not-exists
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
  -H 'Content-Type: application/json' \
  --data-binary '{"type":"create"}'

# 命中 cancel 规则；请求可带额外字段（JSON 子集）
curl -i -X POST http://localhost:8081/mock/DEMO/orders \
  -H 'Content-Type: application/json' \
  --data-binary '{"type":"cancel","reason":"user"}'
```

> 项目 id 以 `GET /api/projects` 返回为准；DEMO 首次初始化通常为 `1`。body 规则与通用规则同 priority 时，body 规则按“具体度”优先。

---

## 7. Java 方法 Mock（Agent）

### 7.1 配置规则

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
- `returnJson` 必须是合法 JSON；Agent 用 Jackson 转换为方法真实返回类型。
- 同一类/方法配置多条时按 `priority` 降序生效。

### 7.2 使用 Agent

```bash
cd /path/to/mock-platform
./scripts/demo-method.sh
```

脚本会优先使用 `MOCK_AGENT_TOKEN`；未设置时用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` 登录，并通过 `GET /api/projects/{id}/tokens` 读取项目级 `agentToken`（兼容期可写全部环境；账号必须先完成首次改密，或使用临时 `MOCK_SKIP_PASSWORD_CHANGE=true` 实例）。需要环境级隔离时，从环境管理复制目标环境的 Agent Token 并通过 `MOCK_AGENT_TOKEN` 传入。

等价命令：

```bash
java -javaagent:mock-agent/target/mock-agent.jar=server=http://localhost:8081,projectCode=DEMO,token=<agentToken>,environment=default,refreshSeconds=3 \
  -cp demo-app/target/classes com.example.demo.DemoMain
```

Agent 参数（`-javaagent:...=` 后以逗号分隔）：

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | `false` 时 Agent 完全 no-op：不拉规则、不织入、不上报心跳/注解/命中 |
| `base_url` / `server` | `http://localhost:8081` | 平台地址；规则拉取、心跳、注解与命中上报都走它 |
| `config` / `configFile` | `MOCK_AGENT_CONFIG` | Java `.properties` 配置文件路径；文件键名与下表一致（也可写 `base_url`/`project`） |
| `project` / `projectCode` | `DEMO` | 拉取哪个项目的规则 |
| `token` / `agentToken` | 无 | **目标环境**的 Agent Token（请求头 `X-Agent-Token`）。回环 + 本机免登录模式可省略；非 loopback 必填。兼容期内旧项目 Agent Token 仍可用且可写全部环境（详见 5.3） |
| `environment` / `env` | 默认环境 | 只加载该项目指定环境的方法规则；必须与 token 所属环境一致，编码不存在时拉取/心跳明确报错 |
| `refreshSeconds` | `3` | 规则刷新周期；`0` 表示只在启动时拉取一次 |
| `heartbeatSeconds` | `10` | 心跳周期，范围 1–3600 秒；启动立即上报一次，之后按周期上报 |

配置文件示例（token 从环境变量引用，不要求明文）：

```properties
enabled=true
base_url=http://127.0.0.1:8081
project=PAY
environment=staging
token=${MOCK_TOKEN}
refreshSeconds=3
heartbeatSeconds=10
```

```bash
MOCK_TOKEN=<目标环境 agentToken> \
  java -javaagent:mock-agent/target/mock-agent.jar=config=/etc/mock-agent.properties \
  -cp demo-app/target/classes com.example.demo.DemoMain
```

**配置优先级（低 → 高）**：内置默认值 < 配置文件 < 环境变量 < `-javaagent` 启动参数。显式启动参数始终覆盖同名环境变量与文件键。支持的环境变量：`MOCK_AGENT_CONFIG`、`MOCK_AGENT_ENABLED`、`MOCK_AGENT_BASE_URL`（或 `MOCK_AGENT_SERVER`）、`MOCK_AGENT_PROJECT`、`MOCK_AGENT_ENVIRONMENT`（或 `MOCK_AGENT_ENV`）、`MOCK_AGENT_TOKEN`、`MOCK_AGENT_AGENT_ID`、`MOCK_AGENT_REFRESH_SECONDS`、`MOCK_AGENT_HEARTBEAT_SECONDS`。

**访问行为矩阵**：

| 场景 | 结果 |
| --- | --- |
| `enabled=false` | 不启动任何线程、不拉规则、不上报；即使 `base_url` 不可用也不报错 |
| `base_url` 为 loopback（`localhost` / `127.0.0.1` / `::1`）且 token 为空 | 允许；本机免登录模式的服务端只信任回环请求，响应头 `X-Agent-Token-Mode: LOCAL_LOOPBACK` |
| `base_url` 非 loopback 且 token 为空 | Agent 启动即抛 `IllegalStateException` 退出，绝不静默上报 |
| 显式配置 token | 按现有 `X-Agent-Token` 校验；`environment` 必须与 token 所属环境一致，否则 401/404 |
| 本机免登录 + 回环 + 显式 token | 仍按 token 校验，错误 token 一样 401，不会因来自本机而降级 |
| 认证/共享实例 + 无 token | 服务端 401（即使请求来自回环也不放行） |

**从旧 `token=...` 迁移**：

1. 旧写法继续兼容，无需立即改：`server=...,projectCode=...,token=<agentToken>,environment=...`。
2. 推荐先把 token 放到环境变量（或密钥注入），配置文件中写 `token=${MOCK_TOKEN}`，避免明文进入仓库/进程参数。
3. `server=` 可继续使用，也可替换为等价的 `base_url=`；`projectCode=` 可替换为 `project=`。
4. 删除启动参数里的 `token=` 前，先确认 `MOCK_AGENT_TOKEN` 或 `token=${MOCK_TOKEN}` 已生效（启动日志只打印 `token=<set>`）。
5. 共享/认证环境必须保留 token；只有本机免登录模式且 `base_url` 为 loopback 时才允许省略。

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

- 静态方法与实例方法均支持；未命中规则或返回值转换失败时回退调用原方法。
- Agent 启动时按规则中的类名/方法名织入；修改已有方法的匹配条件或返回值可按 `refreshSeconds` 热更新；新增类或给已织入类新增方法需要重启业务 JVM。
- 命中会上报 `METHOD` 类型调用日志，可在“调用日志”页查看。

Agent 相关 API（Token 必填；本机免登录 + 回环请求除外）：

```bash
curl -H "X-Agent-Token: $AGENT_TOKEN" \
  'http://localhost:8081/api/agent/rules?projectCode=DEMO'

curl -X POST http://localhost:8081/api/agent/hits \
  -H "X-Agent-Token: $AGENT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"projectCode":"DEMO","className":"com.example.demo.UserService","methodName":"getUser","args":"1","ruleId":1,"returned":"{...}"}'
```

也支持 `?token=<agentToken>` 查询参数；缺失或错误返回 401（本机免登录模式下来自回环的请求可不带 token）。环境 token 只能访问其所属环境；使用旧项目 token 时响应头带 `X-Agent-Token-Mode: LEGACY_PROJECT_ALL_ENV` 与 `X-Agent-Token-Deprecated: true`。

### 7.3 Agent 心跳与规则校验（P0-5）

Agent 启动后立即向 `POST /api/agent/heartbeat` 上报，之后按 `heartbeatSeconds` 周期上报；请求同样使用目标环境的 `X-Agent-Token`（旧项目 Token 兼容期内可用；本机免登录 + 回环可不带）。心跳失败（网络错误、401、超时等）只写本地日志，不抛出异常、不影响业务方法返回，也不会阻断启动；心跳线程是 daemon 线程。

心跳字段：`projectCode`、`agentId`（每个 JVM 一个 UUID）、`pid`、`hostname`、`startedAt`、`lastRefreshAt`、`heartbeatSeconds`、`loadedRules`、`instrumentedClasses`、`version`、`environment`、`ruleStatuses[]`（`ruleId` / `status` / `message`）。

平台按 `(projectId, agentId)` 保存 `AgentStatus`，`GET /api/projects/{id}/agents` 返回当前项目的 Agent 列表（需登录且校验项目 owner）：

| 字段 | 含义 |
| --- | --- |
| `online` | `lastHeartbeatAt` 未超过 TTL 时为 `true` |
| `offlineReason` | 在线为空；离线为 `HEARTBEAT_TIMEOUT`；无任何记录时列表为空（UI 显示“未接入/从未上报”） |
| `ttlSeconds` | 默认 `3 × heartbeatSeconds`；设置 `MOCK_AGENT_OFFLINE_AFTER_SECONDS`（配置项 `mock.agent.offline-after-seconds`）为正数时覆盖 |
| `lastHeartbeatAgeSeconds` | 距最后一次心跳的秒数 |
| `loadedRules` / `instrumentedClasses` | Agent 已加载的规则数 / 已实际织入的类数 |
| `pid` / `host` / `version` | JVM 进程号、主机名、agent jar 版本 |
| `ruleStatuses` | 最近一次上报的逐规则校验结果 |

**在线判定**：默认 3 个心跳周期没有上报即离线（默认 10 秒周期 → 30 秒 TTL）。离线分为两种情况：从未收到任何心跳时接口返回空数组，UI 显示“未接入/从未上报”；收到过心跳但超时则返回 `offlineReason=HEARTBEAT_TIMEOUT`，UI 显示最后心跳时间和“心跳超时”。

**规则校验**：方法规则保存时平台只做格式校验（必填、正则、`returnJson` 合法性），不访问业务 classpath，也**不会因为 Agent 离线而拒绝保存**。新规则或修改后的规则立即重置为：

- `validationStatus=UNVERIFIED`，`validationMessage=等待 Agent 校验`，`validatedAt=null`。

在线 Agent 在启动或每次刷新规则后，用目标 JVM 的 ClassLoader 检查类、方法是否存在，并随心跳上报；平台按 `ruleId` 回填：

| `validationStatus` | Agent `status` | 含义 |
| --- | --- | --- |
| `VALID` | `LOADED` | 类与方法存在，规则已加载 |
| `INVALID` | `CLASS_NOT_FOUND` | Agent classpath 中不存在该类 |
| `INVALID` | `METHOD_NOT_FOUND` | 类存在，但不存在该名字的方法 |
| `INVALID` | `ARG_TYPE_MISMATCH` | 方法存在，但没有任何重载能接受规则的参数匹配值（启发式，见下） |
| `INVALID` | `VALIDATION_ERROR` | 其他反射/链接异常 |

`ARG_TYPE_MISMATCH` 判定依据（规则参数文本与现有拦截语义一致）：

- `NONE`：只要方法名存在即可；
- `EQUALS`：匹配值若是 JSON 数组（以 `[` 开头且可解析），则要求存在参数个数等于数组长度的重载；否则要求存在 1 个参数的重载（0 参数和多参数方法无法产生该文本）；
- `CONTAINS` / `REGEX`：参数文本可能是单个参数值或多参数 JSON 数组，只要存在至少 1 个参数的重载即可；`REGEX` 额外允许仅 0 参数的重载在正则能匹配空串时通过。

校验状态在「方法 Mock」列表中显示徽标，编辑弹窗显示规则 ID、类/方法、状态、原因和最后上报时间；失败清单在「项目 / 环境」页展示类名、方法、原因、最后上报时间，支持按当前项目过滤和关键字搜索。**Agent 未接入或离线时，界面统一显示“未接入/离线，无法校验”，即使历史上报过 `LOADED` 也不会显示为当前通过。**

> 校验只针对启动/刷新时 Agent 收到的启用规则。禁用规则不参与上报；重新启用或修改后会先回到 `UNVERIFIED`，由下一次刷新回填。多个 Agent 同时连接同一项目时，`mock_method_rules` 保存最后一次上报结果，不做按 Agent 的聚合；UI 的在线判断为“至少一个 Agent 在线”。

### 7.4 `@Mock` 注解自动发现（草稿确认制）

业务侧只需给类或方法加 `@Mock`，Agent 启动时会扫描 classpath 中的注解并上报平台，平台为每个方法生成一条**未启用草稿**；人工在「方法 Mock」页确认返回值并启用后才参与命中。注解依赖位于独立模块 `mock-annotations`：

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

- Agent 在 `premain` 阶段扫描 `java.class.path` 中的字节码（目录与 jar），只解析注解元数据，**不上传源码或方法体**；上报字段仅包含类名、方法名、签名、参数类型、返回类型、`environment`、`agentId` 和注解里可选的返回 JSON。
- `@Mock` 标在类上时，该类所有声明方法（跳过构造器、静态初始化块、桥接/抽象/原生方法）都生成草稿；方法级注解优先，注解值也以方法级为准。
- 上报接口：`POST /api/agent/annotations`，使用目标环境的 `X-Agent-Token`（或 `?token=`），请求体中的 `environment` 必须与该 token 所属环境一致；旧项目 Token 兼容期内可写全部环境。请求体示例：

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

- 新草稿固定为 `source=ANNOTATION`、`enabled=false`、`validationStatus=UNVERIFIED`、`annotationState=ACTIVE`、`annotationConfirmed=false`，因此不参与 Agent 规则下发，也不会命中。
- 默认返回值按返回类型生成占位：对象/未知类型 `{}`、数组与集合 `[]`、`String` `""`、`char` `" "`、`boolean` `false`、数字 `0`、`void` `null`；若注解里带了合法 JSON，则直接作为初始值并标记 `annotationValueProvided=true`。
- 唯一键：`project + environment + agent + class + method + paramTypes`（平台另有 `annotationKey` 唯一索引）。重复启动、重复扫描只刷新 `lastReportedAt`/签名/返回类型，不重复建行，也**不覆盖用户已确认或已编辑的返回值**。
- `owner` 记录的是 Agent 身份而非登录用户：默认由 `host + projectCode + environment + 主类` 派生稳定 `agentId`（重启不变，便于识别注解移除），也可在 Agent 参数中显式传 `agentId=`。心跳仍使用每个 JVM 独立的 UUID，两者互不影响。
- 多 Agent 上报同一逻辑规则时合并为一行，保留最后上报者与时间；不会按 Agent 复制规则。

**确认、启用与保护**

- UI 的「确认/编辑」弹窗会锁定环境、类名、方法名与参数匹配（均由代码决定），并展示来源 `@Mock`、Agent 身份、签名与“未确认草稿”提示。
- 未确认草稿不能直接启用：不传 `confirmAnnotation=true` 返回 400「注解草稿需人工确认返回值后才能启用」；确认了但仍使用生成占位值返回 400「请先填写确认后的返回值」；两者都满足后才允许 `enabled=true`。
- 保存草稿（`confirmAnnotation` 为空/false）只更新内容，不改变启用状态；确认并启用后，Agent 在下一次规则刷新（`refreshSeconds>0`）或重启时生效。

**注解移除（孤立规则）**

- 下一次扫描若缺少某个已上报签名，平台把对应注解规则标为 `annotationState=ORPHANED` 并记录 `orphanedAt`，**不自动删除**；UI 展示“注解已移除”，支持一键停用或删除，孤立规则禁止直接启用（400「注解已从代码移除（孤立规则）」）。
- 注解恢复后再次扫描，规则回到 `ACTIVE` 并清空 `orphanedAt`，已确认的返回值保留。

**与手工规则冲突**

- 同一 `class#method` 已存在手工规则时，不新建注解行，而是给手工规则打上 `annotationState=CONFLICT`、Agent/签名/上报时间等关联信息，并保持手工规则的返回值、启用状态与匹配条件不变；UI 展示“与手工规则冲突”，提示人工决定保留手工规则还是删除后重新扫描。
- 手工规则若修改类名/方法名或环境，平台会自动清除该关联，避免指向错误方法。

**限制**

- 扫描只发生在业务 JVM 启动时：**新增或删除 `@Mock` 方法后必须重启业务 JVM** 才会被发现；平台不会热加载 classpath。
- 注解值必须是合法 JSON 且能按返回类型反序列化；非法值会回退为占位草稿，仍需人工填写确认。
- 默认稳定 `agentId` 包含主机名与主类；同一台机器上多个业务进程若主类、项目、环境都相同，会共享一个注解身份，建议显式传 `agentId=` 区分。
- 注解规则启用后与手工方法规则使用同一套匹配逻辑；参数类型以 Agent 上报的 `paramTypes` 精确定位重载，平台不允许修改。
- 草稿只存在于平台数据库；删除项目/环境会级联清理规则，删除注解不会删除平台规则。

---

## 8. 消息 Mock（MQ）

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
curl -b "$COOKIE" -X POST http://localhost:8081/api/mq/topics/$TOPIC_ID/consume

# 6) 消息记录（项目级，最近 200 条，含自动回复）
curl -b "$COOKIE" http://localhost:8081/api/mq/topics/$TOPIC_ID/messages
```

语义：

- 每条投递保存一条 `PRODUCED` 记录；命中第一条启用规则后生成一条 `CONSUMED` 自动回复记录（按规则 id 升序匹配）。
- 投递只匹配目标环境的启用规则；同名规则可以同时存在于多个环境。
- 未知 `environment`（查询、投递、规则引用）一律 404；非本项目 `environmentId` 返回 400。
- `consume` 将尚未消费的 `PRODUCED` 消息标记为已消费并返回。
- 投递与消费均写入 `MQ` 类型调用日志，日志环境列记录实际使用的环境编码。

---

## 9. 缓存 Mock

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

## 10. 管理台

路径（Vite 开发服务器）：

| 页面 | 路径 |
| --- | --- |
| 登录 | `/login` |
| 项目与环境 | `/` |
| HTTP 规则 | `/http-rules` |
| 方法规则 | `/method-rules` |
| 消息 Mock | `/mq` |
| 缓存 Mock | `/cache` |
| 调用日志 | `/logs` |
| 在线调试 | `/debug` |
| 生效中的 Mock | `/active-rules` |
| 活动流 | `/activity` |
| 回收站 | `/recycle` |

功能要点：

- 本机免登录模式下 `/api/auth/me` 直接返回已认证的 `local` 身份，路由守卫不会跳到 `/login`，首屏即控制台；顶部显示“本机用户 / 本机免登录”，不提供退出按钮。认证模式下未登录访问任意页面会跳转 `/login`；临时口令（`mustChangePassword=true`）会强制进入 `/change-password`，改密成功后进入控制台。路由守卫以 `/api/auth/me` 的 `authenticated` 与 `mode` 字段为准，而不是只看 HTTP 状态。
- 免登录模式不改变危险操作二次确认：删除规则/项目/Topic/缓存、轮换或吊销 Token 仍然弹窗确认。
- 顶部切换当前项目与环境，状态存 localStorage；项目只能看到自己的。环境下拉展示名称、编码与默认标记。
- 项目支持新增/编辑/删除；项目行的「环境」按钮打开环境管理：编码不可改、显示名/描述可编辑、可切换默认、默认环境禁删、被规则引用的环境删除返回 409。项目列表仅展示掩码 Token 与有效性。点击 `Token` → 「查看 / 复制」时才请求完整 Token，复制后 30 秒自动隐藏，关闭弹窗立即清空；不写入 localStorage 或状态仓库。
- HTTP/方法/MQ Topic/MQ 规则/缓存均可直接在页面操作。HTTP/方法规则列表展示并可筛选环境，新建规则默认当前环境；HTTP 规则编辑支持 Body 匹配类型/值、可重复响应头条目；列表展示 Body 匹配方式与响应头数量。
- 「在线调试」自动带上当前环境的 `X-Mock-Env`（编码）；MQ / 缓存页跟随当前环境，规则与 key 会自动按环境筛选。
- “在线调试”支持从规则回填 method/path/query/body，手工填写任意请求体并查看真实响应头与响应体。
- “调用日志”支持按类型（HTTP/METHOD/MQ/CACHE）、命中情况（命中/未命中）与环境过滤、分页，列表展示环境、规则 ID、未命中原因与耗时；“详情”抽屉可查看请求头、请求体、请求/响应摘要。
- “在线调试”可直接向 `/mock/{projectCode}/...` 发请求并查看状态码、耗时、响应头、响应体。
- 任意 API 返回 401 时会自动回登录页。
- 顶部新增「生效中的 Mock」「活动流」「回收站」；项目编辑可配置协作 Webhook。

### 10.1 日志模型与排障

四类 Mock 共用一张 `invocation_logs` 表，新增字段：

| 字段 | 说明 |
| --- | --- |
| `environment` | 本次请求解析出的环境编码（未知环境记录请求值），MQ/CACHE 为空 |
| `ruleId` / `ruleName` | 实际命中的规则；未命中或无规则的场景为空 |
| `missReason` | 未命中原因，`matched=false` 时必填 |
| `requestHeaders` | HTTP 请求头（按行）；METHOD/MQ/CACHE 可为空 |
| `requestBody` | 请求体 / 方法参数 / 消息内容 / 缓存写入值，最多 4KB |
| `durationMs` | 该次 Mock 的实际处理耗时（HTTP 含延迟；最小 1ms） |

`matched` 统一语义：**只有真正返回 Mock 结果才为 `true`**。项目不存在、无规则、参数不匹配、转换失败、缓存未命中/过期等一律为 `false` 且带 `missReason`：

- HTTP：`PROJECT_NOT_FOUND`、`MOCK_TOKEN_INVALID`、`NO_RULE`、`HEADERS_MISMATCH`、`QUERY_MISMATCH`、`BODY_MISMATCH`、`BODY_INVALID`、`BODY_TOO_LARGE`、`DELAY_INTERRUPTED`
- METHOD：`NO_RULE`、`ARGS_MISMATCH`、`CONVERSION_FAILED`
- MQ：`NO_RULE`、`NO_RULE_MATCH`、`NO_MESSAGE`
- CACHE：`KEY_NOT_FOUND`、`EXPIRED`

安全约定：

- `Authorization`、`Cookie`、`X-Agent-Token`、`X-Mock-Token` 等请求头，以及 JSON/表单中 `password`、`token`、`secret`、`apiKey` 等字段统一写成 `***`；登录密码不会进入调用日志。
- 请求体按 UTF-8 截断到 4KB；`multipart/*`、`application/octet-stream`、图片/音视频/压缩包等二进制内容只记录 `[binary omitted: ...]`。
- 日志写入使用独立事务并吞掉异常：日志失败只打后端 `WARN`，不会把正常 Mock 响应变成 500。
- METHOD 未命中上报做节流：同一 `类#方法 + 原因` 每 5 秒最多一条，避免高频透传调用刷爆日志。
- HTTP 请求体按需读取：默认只读 4KB 日志预览；当前环境存在 body 规则时在同一 buffer 上追加读取到 1MB + 1 字节用于匹配与超限判断，不会二次打开输入流；超过 1MB 的 body 规则记录 `BODY_TOO_LARGE`。

`GET /api/projects/{id}/logs` 兼容原有参数并新增：

```bash
# 只看未命中
curl -b cookie.txt "http://127.0.0.1:8081/api/projects/1/logs?type=HTTP&matched=false&page=0&size=20"
```

### 10.2 协作、版本与生效管理（P0-9）

**有效期与语义**

- HTTP / 方法规则支持 `expiresAt`、`permanent`。共享环境（当前所有环境）新建 HTTP/方法规则默认 24 小时，可改为 1 小时 / 1 天 / 7 天 / 永久；编辑默认“保持当前有效期”。MQ 规则同样按环境生效，默认永久，也可显式设置。
- 到期由后台每分钟扫描一次自动停用并写活动流；同时规则匹配前会过滤已过期规则，不存在“过期后最多再服务 60 秒”的窗口。
- 剩余 10 分钟内到期的规则在「生效中的 Mock」和概览上提示续期。
- **HTTP 停用/到期**：命中该路径返回 `404 NO_RULE`，**不会回落真实接口**；恢复默认同样是无规则，不代理。
- **方法停用/到期**：Agent 放行真实方法；没有规则时同样调用真实方法。
- 删除单条 HTTP/方法/MQ 规则进入回收站保留 30 天；删除与停用都会弹出 5 秒撤销通知。

**身份字段（认证 / 免登录共用）**

- 项目 `owner`、规则 `createdBy`/`updatedBy`、版本与活动流 `actor`、回收站 `deletedBy` 共用同一身份来源，字段结构不因运行模式改变。
- 开启认证时写真实登录用户名；免登录模式写固定本机身份 `local`，界面统一显示“本机用户”，**不写 null**。
- 活动流按操作人筛选时，输入 `local` 或 `本机用户` 等价。

**协作可见性**

- 概览提示“当前环境有 N 条生效 Mock，其中 M 条不是你创建的”；「生效中的 Mock」展示规则名、owner、创建/更新时间、最近命中与剩余有效期。
- 环境应急全停：确认弹窗显示影响条数，执行后逐条停用并写活动流（项目级总闸不提供）。解除全停只恢复最近一次全停停用的规则，已恢复、已删除、已过期或已手动启用的规则不会被改动；批量解除前会再次确认恢复条数。
- 调用日志与调试面板展示命中规则 owner；日志详情提供「查看规则」「停用这条规则」「临时开启 1 小时」「申请停用」。停用申请写入活动流。
- 保存时若同环境存在 **他人** 创建的同方法/同 path+method 规则，返回 409 并列出 owner，可选择「查看」或「仍然创建」（`?force=true`）。
- 活动流记录新增、修改、启用/续期、停用、到期、删除、恢复、回滚、停用申请、应急全停、解除全停；可按环境、操作人、操作类型、资源类型筛选。
- 项目可配置 Webhook；规则变更在事务提交后异步 POST `event=rule-change`，失败不影响保存。

**规则模板（项目共享）**

- HTTP / 方法 Mock 的新建或编辑弹窗均可「存为模板」「从模板填充」，并通过「管理模板」应用、编辑、查看版本或删除。
- 模板保存规则字段（HTTP：路径、方法、匹配条件、响应、优先级；方法：类名、方法名、参数匹配、返回 JSON、优先级），不含环境、有效期与凭据；应用后仍需选择环境并保存。
- 模板为项目级共享，删除项目时一并清理；同名模板返回 409；模板类型创建后不可修改，需要时新建。
- 每次创建、编辑或导入覆盖都会生成不可变版本（摘要、操作人、时间），可在「版本」中回看历史内容。
- 模板包导出/导入（管理员）：`GET /rule-templates/export`、`POST /rule-templates/import/dry-run`、`POST /rule-templates/import/execute`。导入先 dry-run 预览新增/覆盖数量与同名冲突；execute 支持 `merge`（覆盖同名并生成新版本）和 `copy`（同名自动改名「(副本)」）；非法包整包校验失败、不写入任何模板。

**版本与回收站**

- 每次 HTTP/方法/MQ 规则保存生成版本快照（变更摘要、操作人、时间），可对比任意相邻版本并回滚；回滚本身生成新版本。
- 快照与回收站不保存 Token、密码等凭据；MQ Topic 删除不进入规则回收站。回收站列表展示删除人、保留天数与规则来源（手工 / 注解，注解含 annotationKey 与 agentId）。
- REST 入口统一在 `/api/projects/{projectId}` 下：`/active-rules`、`/emergency-stop`、`/activity`、`/recycle`、`/rules/{resourceType}/{ruleId}/versions|versions/{versionId}/diff|rollback`。

---

## 11. 验收与自测

### 11.1 四类 Mock 验收

先启动后端，然后：

```bash
cd /path/to/mock-platform
./scripts/verify-all.sh
```

脚本会先读取 `/api/auth/me`：本机免登录模式（`mode=local`）直接以 `local` 身份运行，认证模式则用 `MOCK_ADMIN_USER` / `MOCK_ADMIN_PASSWORD` 登录。两种模式覆盖同样的 28 项检查：
- 健康检查、DEMO 项目存在；
- HTTP：创建规则、`createdBy`（`local` 或登录用户）、更新后 `updatedBy`、状态码、响应体、延迟、`X-Mock-Rule-Id`、请求头+Query 匹配、缺失请求头 404、未命中提示；
- 缓存：SET/GET、TTL 到期、删除、删除后未命中；
- MQ：Topic/规则创建、自动回复、消费、未命中不回复、消息记录持久化；
- Java Agent：实例方法 Mock、静态方法 Mock、`RESULT: PASS`；
- 调用日志包含 HTTP/METHOD/MQ/CACHE 四类。

脚本会自动删除本次创建的 HTTP 规则、MQ Topic，不影响已有数据。

> 认证模式下若使用临时口令，必须先改密。若脚本提示 `mustChangePassword=true`，请先在 UI 完成改密，或使用独立临时实例并设置 `MOCK_SKIP_PASSWORD_CHANGE=true`。所有脚本都支持 `BASE_URL` 与 `MOCK_ADMIN_*` / `MOCK_USER_*` 覆盖。

### 11.2 安全验收

认证模式需要配置管理员并启用第二账号以便真实验证跨用户隔离（临时实例可跳过首次改密）：

```bash
MOCK_ADMIN_USER=admin MOCK_ADMIN_PASSWORD='change-me' \
MOCK_USER_USER=user1 MOCK_USER_PASSWORD=user1pass \
MOCK_SKIP_PASSWORD_CHANGE=true \
./start.sh

./scripts/verify-security.sh
```

`MOCK_SKIP_PASSWORD_CHANGE=true` 仅用于临时验收实例；正常实例请先改密，不要保留该开关。

检查项：

- 未登录访问 `/api/projects` → 401；
- 匿名访问 `/swagger-ui/index.html` 被拒，H2 控制台不可用；
- 错误密码 → 401，正确登录 → 200，会话 `/api/auth/me` 可用且 `mode=authenticated`；
- 第二账号无法读取/修改他人项目的规则、统计（403/404）；
- `createdBy` / `updatedBy` 记录真实操作人（项目、规则）；
- Agent Token：无/错误 → 401；环境 Agent Token 跨环境上报 → 401，未知环境 → 404；轮换后旧 Token 401、新 Token 200；吊销后 401；重新启用后 200；轮换会刷新 `updatedAt`；旧项目 Agent Token 兼容期内可写全部环境并带 deprecated 响应头；
- `./scripts/verify-environment-tokens.sh` 覆盖 Mock/Agent 两类环境 Token 的 reveal/rotate/revoke、跨环境拒绝、未知环境 404、非 owner 403；
- 临时实例（8082 + 0.0.0.0 + `mock.require-token=true`）验证 `/mock` 无 Token 401、正确 Token 200、错误 Token 401，测完立即停止；
- 非法 Origin 的 CORS 预检被拒，`http://localhost:5173` 被允许；
- 后端只监听 `127.0.0.1`，不监听 `*`。

### 11.2.1 本机免登录与认证门禁验收

```bash
cd /path/to/mock-platform
./scripts/verify-local-noauth.sh
```

脚本使用 8095-8098 独立端口和临时 H2，不触碰 8081。覆盖：

- 免登录：`/api/auth/me` 返回 `mode=local` / `username=local` / `displayName=本机用户`；不登录即可访问 `/api/projects`；
- 身份语义：新建项目/规则的 `owner`、`createdBy`、`updatedBy` 均为 `local`；关闭认证后启动种子数据也是 `local`；
- 免登录模式没有跨项目授权边界：任意项目及其 Token 均可读取；
- 反代绕过：伪造 `Host: evil.example` 或携带 `X-Forwarded-For` → 403 `LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED`；`localhost` / `127.0.0.1` / `[::1]` Host 正常；
- CSRF：跨站 `Origin` 的 POST → 403 `CSRF_ORIGIN_REJECTED`，loopback Origin 正常；
- Token 脱敏/显式获取在免登录模式不放松；`/api/auth/login` 与改密接口返回 400 `AUTH_DISABLED`；
- 非 loopback 绑定且无账号 → 启动明确失败；`MOCK_AUTH_ENABLED=true` 且无密码 → 临时口令 + 强制改密；配置密码 → 必须登录且不强制改密；
- 本机身份是请求级的无状态身份：`/api/**` 与 `/mock/**` 响应不会附带 `JSESSIONID`，Mock 响应的多值 `Set-Cookie` 不会被额外 Cookie 污染。

### 11.2.2 历史账号与认证开关验收

```bash
./scripts/verify-auth-mode-policy.sh
```

脚本使用独立临时端口（默认 18091）与临时 H2，验证：配置密码后账号落库 → 停止后**不带任何认证配置重启同一库**，实例回到 `local`、`/api/auth/login` 返回 400 `AUTH_DISABLED`、数据仍可读写；再加 `MOCK_AUTH_ENABLED=true` 重启，历史账号仍可登录；非 loopback 且无认证配置时启动仍被拒绝。历史账号不会被删除或重置。

### 11.2.3 旧库升级验收

```bash
./scripts/verify-legacy-upgrade.sh
```

脚本使用独立临时端口（默认 18086）与临时 H2：先正常建库并写入种子数据，停库后删掉 `mock_http_rules` / `mock_method_rules` / `mq_rules` / `cache_entries` 的 `environment_id` 列，模拟“有数据但缺列”的旧库；再次启动后校验四列被重新添加、行数不变、全部回填到默认环境并收紧为 `NOT NULL`。常驻 8081/5173 不受影响。

`verify-all.sh`、`verify-environments.sh`、`verify-http-completeness.sh`、`verify-observability.sh` 会读取 `/api/auth/me` 自动选择身份，两种模式均可直接运行；`verify-security.sh` 与 `verify-import-export.sh` 依赖多用户边界，只适用于认证实例。

### 11.3 日志与排障验收

```bash
cd /path/to/mock-platform
./scripts/verify-observability.sh
```

脚本只依赖 `bash` + `curl`，JSON 断言优先用 `jq`，没有 `jq` 时自动改用 `python3`；不使用 GNU `date`，可直接在 macOS 运行。覆盖：

- HTTP：命中时 `ruleId`/`ruleName`/耗时（含 delay）、请求头与请求体脱敏；未命中 `NO_RULE`；请求头不匹配 `HEADERS_MISMATCH`；
- METHOD：Agent 命中上报 `ruleId`/`ruleName`/耗时；`getUser("999")` 产生 `ARGS_MISMATCH`；临时规则返回不可反序列化的 JSON 时记录 `CONVERSION_FAILED` 且仍回退真实方法；
- MQ：有规则自动回复时记录 `ruleId`/耗时；无规则命中记录 `NO_RULE_MATCH`；消费记录耗时；
- CACHE：SET/GET 耗时非 0；缺失 `KEY_NOT_FOUND`、过期 `EXPIRED`；
- Logs API 的 `type`、`matched` 过滤与新字段返回；日志中不出现 `Authorization`、`password` 明文。

### 11.4 密码与 Token 加固验收

```bash
cd /path/to/mock-platform
./scripts/verify-hardening.sh
```

脚本在 `127.0.0.1:8083` 启动独立 H2 临时实例（不影响 8081），覆盖 49 项检查：

- 首次登录 `mustChangePassword=true`；改密前 `/api/projects` 返回 403 `PASSWORD_CHANGE_REQUIRED`，`/api/auth/me` 可用；
- 弱密码、默认密码 `admin123`、错误的旧密码均返回 400；改密成功后旧密码 401、新密码 200 且不再要求改密；
- 项目列表只含 `agentTokenMasked` / `mockTokenMasked` / `agentTokenEnabled`，不出现完整 Token；
- 完整 Token 只能经 owner 的 `GET /api/projects/{id}/tokens` 获取；未登录 401，非 owner 403；
- 轮换/吊销/启用仍然生效，轮换响应不含完整 Token；
- `?token=` 在调用日志中写成 `token=***`，完整 Token 与密码不出现在日志或后端日志文件。

最终常驻实例可用 `RESIDENT_URL=http://127.0.0.1:8081 ./scripts/verify-hardening.sh` 追加检查：`admin/admin123` 登录 200 且 `mustChangePassword=true`、列表 API 403、匿名 `/tokens` 401。该检查不会修改常驻实例的密码。

### 11.4.1 每环境 Mock Token 验收

```bash
cd /path/to/mock-platform
./scripts/verify-environment-tokens.sh
```

脚本在 `127.0.0.1:18082` 启动独立实例（绑定 `0.0.0.0` 且 `mock.require-token=true`，临时 H2），覆盖 48 项检查：

- 每个环境生成 64 字符 token；列表只出现掩码和启用状态，不出现完整字段；
- 默认环境 token 无 `X-Mock-Env` 可用；非默认环境 token 必须配合本环境编码；
- 环境 A token 打环境 B、非默认 token 打默认环境均 401；未知 `X-Mock-Env` 仍 404；
- 轮换后旧值 401、新值 200；吊销后立即 401；
- 非 owner 查看/轮换/吊销环境 token 均 403，未知环境 id 404；
- 旧项目 token 仅默认环境 200，响应带 `X-Mock-Token-Mode: LEGACY_PROJECT_DEFAULT_ENV` 与 `X-Mock-Token-Deprecated`，调用日志 `diagnostics` 带 `tokenMode`/`tokenDeprecated`；跨环境 401。

### 11.5 HTTP 完整性验收

```bash
cd /path/to/mock-platform
BASE_URL=http://127.0.0.1:8083 ./scripts/verify-http-completeness.sh
```

脚本需要一个已完成首次改密的账号；临时验收实例可用 `MOCK_SKIP_PASSWORD_CHANGE=true` 启动。脚本覆盖：

- 同 POST path / 同 priority 下，EXACT 不同 body 分别命中；通用规则 + body 规则同优先级时 body 规则优先；
- CONTAINS、JSON 子集（嵌套对象允许额外字段、数组长度/下标、类型一致）命中与不命中；
- 非法 JSON 规则保存 400；请求非法 JSON 记录 `BODY_INVALID`；body 不匹配 `BODY_MISMATCH`；超过 1MB `BODY_TOO_LARGE`；
- 命中响应真实返回 `Location`、两条 `Set-Cookie`、`X-Custom`；`Content-Length` 等 hop-by-hop 头保存返回 400；
- `responseHeaders` 中的 `X-Mock-Rule-Id` 被忽略，平台值不被覆盖；`Content-Type` 以顶层字段为准；
- 404 响应不带规则响应头；日志含命中 `ruleId` 与未命中 `missReason`。

### 11.6 Agent 状态与规则校验验收

```bash
cd /path/to/mock-platform
./scripts/verify-agent-status.sh
```

脚本自动在 `127.0.0.1:8083` 启动独立 H2 临时实例（`MOCK_SKIP_PASSWORD_CHANGE=true`，`mock.agent.offline-after-seconds=4`），启动长驻 demo Agent，结束后清理，不影响 8081。覆盖：

- 启动前 `GET /api/projects/{id}/agents` 为空（从未上报）；启动后在线、PID 与 JVM 一致、hostname/version、`loadedRules` 与 `instrumentedClasses` 正确；
- 心跳 Token：错误/缺失 → 401，未知 `projectCode` → 404；
- 种子规则 → `VALID/LOADED`；错误类名 → `CLASS_NOT_FOUND`；错误方法名 → `METHOD_NOT_FOUND`；`EQUALS [1,2]` 打到单参数方法 → `ARG_TYPE_MISMATCH`；
- 修改规则立即返回 `UNVERIFIED` 且清空旧结果，下一个心跳恢复 `VALID/LOADED`；
- 停止 Agent 后按 TTL 变为离线，`offlineReason=HEARTBEAT_TIMEOUT`，最后心跳时间与规则状态仍保留。

### 11.7 环境隔离验收

```bash
BASE_URL=http://127.0.0.1:8085 ./scripts/verify-environments.sh
```

脚本针对隔离实例执行 64 项检查（默认不指向常驻 8081），覆盖：

- 项目创建后自动且仅有一个默认环境；环境编码重复 400；
- 未指定环境的新规则归属默认环境；`X-Mock-Env` 只认编码；
- dev/prod 严格隔离：prod 无规则时不会命中 dev 规则；未带请求头使用默认环境；
- 未知环境 404 + `matched=false` + `missReason=ENV_NOT_FOUND`，不回落默认；
- 跨项目 `environmentId` 被拒绝；
- 环境改名后编码与规则引用不变；
- 默认切换；默认环境删除 409；被引用环境删除 409 且带数量；无引用环境可删除；
- 方法规则/`/api/agent/rules` 按环境过滤，未知环境明确 404；心跳记录环境；
- 日志按环境筛选并记录 `ENV_NOT_FOUND`；统计带环境且 MQ 保持项目级；
- 所有 HTTP / 方法规则 `environmentId` 非空。

### 11.7.1 MQ / 缓存环境隔离验收

```bash
BASE_URL=http://127.0.0.1:8085 ./scripts/verify-mq-cache-environments.sh
```

脚本执行 67 项检查（默认不指向常驻 8081），覆盖：

- MQ 规则省略 `environmentId` 归属默认环境；同名规则可在默认/dev 并存；
- 规则列表不带环境返回全部、带环境只返回该环境；未知环境 404，非本项目 `environmentId` 400；
- 投递只匹配目标环境规则（同名规则按环境返回不同回复），未知环境 404；默认环境不会命中 dev 规则；
- 缓存同名 key 在默认/dev 保存不同值，读取、列表、删除、清空均按环境作用；未知环境 404，清空 dev 不影响默认环境；
- 统计 `cacheEntries` 随环境计数，`mqTopics` 保持项目级；
- 被 MQ 规则或缓存 key 引用的环境删除返回 409 并带数量；
- 导出 MQ 规则携带环境 code；旧导出包（无 `environment` 字段）可导入并归入默认环境；包内未知环境整包 400 不落库；
- 存量数据迁移：启动时把 `environment_id` 为空的 MQ 规则/缓存 key 回填到默认环境并恢复非空约束。

### 11.8 构建验证

```bash
cd /path/to/mock-platform
~/tools/apache-maven-3.9.11/bin/mvn -B -s ~/tools/maven-settings-aliyun.xml package -DskipTests
cd frontend && npm run build
```

### 11.9 导入导出验收（P0-7）

```bash
BASE_URL=http://127.0.0.1:8084 ./scripts/verify-import-export.sh
```

脚本要求在隔离的**认证模式**实例运行（`MOCK_ADMIN_PASSWORD` + `MOCK_SKIP_PASSWORD_CHANGE=true`，并设置 `MOCK_USER_USER=user1 MOCK_USER_PASSWORD=user1pass` 以验证管理员限制）。本机免登录模式缺少第二用户与权限边界，脚本会直接退出并提示。覆盖 96 项检查：

- 导出仅包含 `schemaVersion` / `exportedAt` / `platformVersion` 以及项目、环境、HTTP/方法规则、MQ Topic 与回复规则；不含 Agent/Mock Token、owner/审计字段、缓存值、MQ 消息与日志；规则通过环境 code 引用；
- 仅有管理员可导出与导入，普通用户全部 403；
- 缺失或不支持的 `schemaVersion` 返回 400 `UNSUPPORTED_SCHEMA_VERSION`；任一字段非法时整包 400，返回文件/规则/字段明细且不落库；
- dry-run 与 execute 的新增/覆盖/跳过数量完全一致；
- 同名项目合并按「环境 code + 规则 name + method/path」匹配，二次导入全部跳过；新建副本自动生成 `-2` 后缀并标记 `(副本)`；
- 导入只会新增或覆盖文件内出现的配置，**绝不会删除目标项目中不在文件里的规则、环境或 Topic**；不存在双向同步或镜像语义；
- 合并/导入后重新生成 Agent Token 并提示重新接入；
- 默认环境冲突时保留目标项目现有默认环境，并在预览冲突与结果说明中注明；
- 超过 20MB 返回结构化 413 `IMPORT_FILE_TOO_LARGE`，非法 JSON 返回 400。

### 11.10 `@Mock` 注解自动发现验收

```bash
# 默认启动隔离后端（8086，临时 H2）并跑 API 验收
./scripts/verify-annotation-mock.sh

# 同时构建/预览前端、启动无头 Chrome，验证 1280x800 下的草稿确认流程
RUN_UI_SMOKE=1 ./scripts/verify-annotation-mock.sh
```

脚本不读取 `BASE_URL`，始终使用临时实例，覆盖 101 项检查：

- Agent 启动扫描 7 个注解方法，生成 7 条 `source=ANNOTATION` 草稿；全部 `enabled=false`、`UNVERIFIED`、`ACTIVE`，带稳定 `agentId` 与 `annotationKey`；
- 占位值按返回类型生成（对象 `{}`、boolean `false`、int `0`、String `""`），注解提供的 JSON 原样保留并标记 `annotationValueProvided=true`；
- 上报/规则 JSON 不含源码或方法体；`GET /api/agent/rules` 不返回禁用草稿；
- 未确认启用、确认但仍用占位值均返回 400；编辑并确认后启用成功，Agent 下一次刷新即命中；
- 重载方法按 `paramTypes` 只 mock 被确认的 `overloaded(int)`，`overloaded(String)` 保持真实；类级注解只命中已确认方法；
- 重启幂等：`created=0`、`refreshed=7`、规则数不变、已确认返回值不被覆盖；
- 第二个 Agent 上报同一批规则时合并，不重复建行，最后上报者成为 owner；
- 手工规则同 `class#method` 时标记 `CONFLICT`，不新建重复行、不覆盖手工返回值；
- `environment=dev` 的扫描只落在 dev，默认环境仍是 7 条；
- 缺失/错误 Token 返回 401，未知项目 404，空注解列表因 `@NotEmpty` 返回 400；
- 真实编译“删除一个 `@Mock`”的类并重启 Agent 后，该规则变 `ORPHANED` 且禁止启用；恢复注解后回到 `ACTIVE`、清空 `orphanedAt`；
- 可选 UI 冒烟：在 1280x800 下打开 `classLevelNumber` 草稿，验证 6 个只读字段、草稿警告、占位值确认拦截、填写 `42` 后确认启用，并观察业务 JVM 输出 `classNumber=42`；截图保存在临时目录。

### 11.11 已知限制（MVP 范围）

- 账号持久化在 H2 的 `app_users` 表，首次启动按环境变量创建，之后不会被环境变量覆盖；改密通过 UI 或 `/api/auth/change-password`。多用户需显式设置 `MOCK_USER_USER` / `MOCK_USER_PASSWORD`，暂不支持任意多账号与用户管理。
- 审计字段 `createdBy` / `updatedBy` 为只读展示，不支持编辑；本机免登录模式记录 `local`，认证模式记录真实用户，启动回填按当前模式使用 `local` 或管理员账号。
- **本机免登录模式没有跨用户 / 跨项目授权边界**：任何能访问该端口的人都能读写全部项目；仅适合本机单用户。多人或对外访问必须先配置账号并开启认证。
- 免登录模式的 Host / `X-Forwarded-For` 拦截用于阻止常见反代绕过，但无法覆盖所有代理改写方式；需要对外访问时仍应直接启用认证，而不是依赖该拦截。
- Agent Token 轮换/吊销：环境 Token 只影响该环境的 Agent 上报；项目级旧 Token 的轮换/吊销只影响兼容路径。吊销期间 Agent 无法拉取规则或上报命中，恢复需启用或轮换。
- `/mock/**` 的环境 mockToken 仅在非 loopback 或显式开启时生效；反向代理/容器场景请确认实际 `server.address` 与 `mock.require-token` 配置。旧项目 Mock token 仅兼容期内对默认环境有效、旧项目 Agent token 兼容期内可写全部环境，均计划 2027-06-30 前关闭（`MOCK_LEGACY_PROJECT_TOKEN_COMPAT=false` / `MOCK_LEGACY_AGENT_TOKEN_COMPAT=false`），随后移除。
- 会话保存在单实例内存，重启后需重新登录；多实例部署需引入共享会话或改为 Token 鉴权。
- MQ 与缓存均为单进程内存 + H2 模拟，仅适用于本地/团队内开发联调；不支持多实例共享。
- Java Agent 仅织入启动时规则涉及的类；新增类需重启业务 JVM。已加载类在 attach 时通过 retransform 生效。
- `@Mock` 扫描只在业务 JVM 启动时执行：新增/删除注解方法必须重启业务 JVM；扫描只上传元数据，不上传源码。注解草稿默认禁用，必须人工确认返回值后才能启用；删除注解只会标为 `ORPHANED`，不会自动删除规则。
- 导入/导出（P0-7）只覆盖手工方法规则的字段；注解规则的 `source` / `annotationState` / `agentId` / `paramTypes` 不会写入导出包，导入后会成为手工规则。跨项目迁移注解规则时，请在目标环境让 Agent 重新扫描并确认。
- 方法返回值转换基于 Jackson 尽力而为：泛型擦除、复杂泛型、无法反序列化的类型会回退真实方法；`void` 返回 `null`。
- 方法参数匹配基于参数文本（单参数 `String.valueOf`，多参数 JSON 数组），不区分参数类型；`ARG_TYPE_MISMATCH` 只按重载参数个数做启发式判断，不解析真实参数类型/泛型。
- Agent 状态按 `(projectId, agentId)` 保留历史；业务 JVM 重启会产生新行，旧行会继续显示但为离线，暂不自动清理。多 Agent 同一项目的规则校验结果以最后一次上报为准，不按 Agent 分别保存。
- 心跳与命中上报失败只记录本地日志，不重试排队；Agent 离线期间平台不会把历史 `VALID` 显示为当前通过。
- HTTP 匹配不支持正则；请求头为包含匹配，Query 为等值匹配（均忽略大小写）；body 支持 EXACT / CONTAINS / JSON 子集，不支持 JSONPath、通配符或正则。
- HTTP body 匹配只读取请求最多 1MB；超出后 body 规则不命中（`BODY_TOO_LARGE`），无 body 条件的规则仍可命中。
- 每条 MQ 消息最多触发一条自动回复规则。
- 未命中日志中的 METHOD 上报有 5 秒节流，短时间内的重复透传只保留一条，不代表实际调用次数。
- 请求体日志上限 4KB；HTTP 请求体默认只读 4KB，只有当前环境存在 body 规则时才继续读取到 1MB + 1 字节用于匹配与超限判断。
- 不存在的项目代码会以 `project_id=null` 记录 `PROJECT_NOT_FOUND`，该记录不在任何项目的日志页展示（项目本身不存在），只用于本地排障。
- MySQL profile 已提供但未在真实 MySQL 实例上验证；H2 文件库不支持多进程同时写。
- 环境隔离覆盖 HTTP / 方法 / MQ 规则与缓存 key；MQ Topic 与消息记录仍为项目级容器。缓存按 `(project, environment, key)` 唯一，切换环境互不影响。
- **历史应急全停无法批量解除**：升级前记录的 `EMERGENCY_STOP` 只保存了停用条数，没有保存规则 id，因此「解除全停」按钮会显示 0 并在旁提示原因，需要到规则列表中逐条手动启用；升级后新发起的应急全停会保存规则明细，可正常一键解除。
- 环境编码创建后不可改；如需更换编码请新建环境并迁移规则（当前不提供一键迁移）。
- 导入只支持 `schemaVersion: 1` 的 JSON；导出/导入不含 Agent/Mock Token、owner/审计字段、缓存值、MQ 消息与调用日志，导入后必须用新 Token 重新接入 Agent。
- 同名项目合并按「环境 code + 规则 name + method/path（方法规则为类名+方法名+参数匹配）」匹配；副本模式自动追加 `-2` 等后缀，重复导入前请先确认目标项目。
- 前端生产包约 1.20MB（gzip 395KB），Vite 仅提示 chunk 过大，未做代码分包；不影响 MVP 使用。
- HTTP 请求体按需读取：先读 4KB 日志预览；仅当当前环境存在 body 规则时才继续读取到 1MB 上限。无 body 规则的大请求不会整包缓冲。

---

## 12. 常用命令速查

```bash
cd /path/to/mock-platform

./start.sh                      # 一键启动（8081/5173，仅 127.0.0.1）
./stop.sh                       # 停止
./scripts/verify-all.sh         # 四类 Mock 验收（先登录）
./scripts/verify-security.sh    # 鉴权/隔离/CORS/监听地址验收
./scripts/verify-observability.sh # 日志排障验收
./scripts/verify-hardening.sh   # 强制改密 + Token 脱敏验收（临时 8083）
./scripts/verify-environment-tokens.sh # 每环境 Mock Token + 旧 token 兼容验收（临时 18082）
./scripts/verify-http-completeness.sh # Body 匹配 + 多值响应头验收
./scripts/verify-agent-status.sh # 心跳/在线离线/规则校验验收（临时 8083）
./scripts/verify-annotation-mock.sh # @Mock 注解自动发现验收（临时 8086）
RUN_UI_SMOKE=1 ./scripts/verify-annotation-mock.sh # 含 1280x800 UI 冒烟
BASE_URL=http://127.0.0.1:8084 ./scripts/verify-import-export.sh # 导入导出验收（隔离实例）
./scripts/verify-rule-templates.sh # 规则模板版本 + 导入导出验收
./scripts/demo-method.sh        # 方法 Mock 演示（自动读取 agent token）

curl http://localhost:8081/api/health
curl http://localhost:8081/mock/DEMO/api/users/1
curl -b /tmp/mock-platform.cookie http://localhost:8081/api/projects
```
