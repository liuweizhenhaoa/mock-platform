# 用 mockctl 切换 HTTP 场景

同一环境的两个测试会话可以向同一个接口发送相同参数，分别得到支付成功和拒绝。每次激活产生独立快照和一枚临时令牌。无需修改共享 HTTP 规则。

使用配套版本的后端和单文件 `bin/mockctl`。认证沿用 [CLI 配置](cli.md)。多人部署请启用认证并使用各自账号，免登录模式只有一个 local 身份。管理操作要求目标环境 EDIT 权限。

## 试跑两个场景

下面用 DEMO 项目的 dev 环境。保存为 pay.json。

```json
{
  "scenarios": [
    {
      "code": "ok",
      "name": "正常支付",
      "rules": {
        "user": {"method":"GET","path":"/scenario/user","response":{"id":42}},
        "pay": {"method":"POST","path":"/scenario/pay","response":{"paid":true}}
      }
    },
    {
      "code": "blocked",
      "name": "拒付",
      "extends": "ok",
      "overrides": {"pay":{"statusCode":422,"response":{"paid":false}}}
    }
  ]
}
```

```sh
export MOCK_PROJECT=DEMO MOCK_ENV=dev
bin/mockctl scenario import --file pay.json
bin/mockctl scenario list
bin/mockctl scenario show blocked
bin/mockctl scenario use ok --session a --ttl 30m
bin/mockctl scenario use blocked --session b
bin/mockctl scenario verify --session a
bin/mockctl scenario verify --session b
bin/mockctl scenario logs --session b
bin/mockctl scenario current --session a
bin/mockctl scenario off --session a
bin/mockctl scenario off --session b
```

在关闭会话前，将 use 输出的 X-Mock-Scenario-Token 与 X-Mock-Env 一起发到平台。下例中 TOKEN 为会话 a 或 b 的值，前者返回 200，后者返回 422。

```sh
curl -i -X POST "${MOCK_BASE_URL:-http://127.0.0.1:8081}/mock/DEMO/scenario/pay" \
  -H 'X-Mock-Env: dev' -H "X-Mock-Scenario-Token: $TOKEN"
```

## 命令约定

- 全局参数放在 scenario 前，如 `bin/mockctl --json scenario current`。项目和环境可用编码或 ID。示例为 `bin/mockctl scenario use DEMO blocked --env dev`。也可用 --project 替代项目位置参数。会话名默认取 MOCK_SESSION 或 default。场景编码和会话名使用 1–64 位英文字母、数字、下划线或短横线。
- create --file 接受单个场景，import --file 一次创建最多 50 个，update --file 完整替换已有定义。--file - 从标准输入读取。整批原子写入，创建遇到重名或更新遇到缺失时全部回滚。
- 每个场景 1–100 条规则。rules 新增，overrides 按名称覆盖已有规则的顶层字段。extends 在同一文件内展开，支持先写子项。以后单独更新父项不会改变已导入的子项。response 接受原生 JSON，responseBody 用于原始字符串。其他条件、延迟等字段与 HTTP 规则相同。暂不支持 targetHost、响应序列或单条规则的有效期。
- use 按编码激活。TTL 默认 30m，支持 1s 至 24h。同一账号和环境下同名会话再次 use 会令旧令牌失效，需更新请求头。更新场景定义后再次 use 才能看到新版本。off 关闭指定会话。
- verify 只向平台 /mock 路径发请求，核对 HIT、规则 ID 和 HTTP 状态，包含预期的 4xx/5xx。未验证业务分支或响应内容。动态路径、ANY 方法及匹配条件可传 --samples samples.json，例如 `{"pay":{"path":"/scenario/pay","method":"POST","headers":{"X-Channel":"app"},"query":{"id":"42"},"body":{"amount":100}}}`。logs 按当前快照每条规则的负数 ID 读取最近 10 条命中日志。
- 会话令牌是临时访问凭据，勿共享或提交到仓库。已有日志的可见性仍按环境授权。服务端不允许场景请求同时使用 Idempotency-Key。无效或过期令牌返回 403，场景内未匹配返回 404，不回落到共享规则。没有会话头的请求沿用原逻辑。
- 当前只对直接到达 /mock 的 HTTP 请求生效。共享业务应用需自行向下游透传该请求头。此版本不改变 Java Agent、前端 SDK 或业务系统的真实请求回退策略。

## 验证

`mvn -pl backend -am test` 运行后端测试。另可在全新一次性 DEMO 后端上运行 `python3 scripts/verify-scenario-cli.py 8081`，会创建测试场景并保留定义，勿对共享环境运行。
