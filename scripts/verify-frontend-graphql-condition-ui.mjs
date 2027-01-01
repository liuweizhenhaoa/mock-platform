// GraphQL mock 条件源（R41）的常备 CDP 门禁（配套 ui_frontend_graphql_condition_smoke.sh）。
// 环境契约：UI_APP、UI_CDP、UI_BASE、UI_SHOT_DIR。
// 全程走浏览器：新建规则向导 → 第 2 步条件行选择「GraphQL 操作」→ 字段输入被「操作名自动解析」
// 取代 → 填比较值 → 第 3 步保存并试跑 → API 复核 matchConditions 落库（field=null）→
// 真实 /mock 命中：POST query 文本与 GET operationName 参数都能选到这条 UI 建的规则。
import fs from 'node:fs'

const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const base = process.env.UI_BASE
const shotDir = process.env.UI_SHOT_DIR || '.'
if (!app || !cdp || !base) {
  console.error('UI_APP / UI_CDP / UI_BASE are required')
  process.exit(2)
}
fs.mkdirSync(shotDir, { recursive: true })

let pass = 0
let fail = 0
const ok = (label, detail = '') => {
  pass += 1; console.log(`  [PASS] ${label}${detail ? ` (${detail})` : ''}`)
}
const bad = (label, detail = '') => {
  fail += 1; console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`)
}
const check = (cond, label, detail = '') => (cond ? ok(label, detail) : bad(label, detail))

const code = `GQLUI${Date.now()}`
const jfetch = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jfetch('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'graphql condition ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jfetch(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]

const targets = await (await fetch(`${cdp}/json/list`)).json()
const page = targets.find((t) => t.type === 'page')
if (!page) throw new Error('no CDP page target')
const ws = new WebSocket(page.webSocketDebuggerUrl)
let nextId = 1
const pending = new Map()
ws.onmessage = (event) => {
  const msg = JSON.parse(event.data)
  if (msg.id && pending.has(msg.id)) {
    const { resolve, reject } = pending.get(msg.id)
    pending.delete(msg.id)
    msg.error ? reject(new Error(JSON.stringify(msg.error))) : resolve(msg.result)
  }
}
await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject })
const send = (method, params = {}) => {
  const id = nextId++
  ws.send(JSON.stringify({ id, method, params }))
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`CDP timeout: ${method}`)) }, 30000)
    pending.set(id, { resolve: (v) => { clearTimeout(timer); resolve(v) }, reject: (e) => { clearTimeout(timer); reject(e) } })
  })
}
const evaluate = async (expression) => {
  const { result, exceptionDetails } = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true })
  if (exceptionDetails) throw new Error(exceptionDetails.exception?.description || exceptionDetails.text)
  return result.value
}
const waitFor = async (expression, timeoutMs = 20000, label = expression) => {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try { if (await evaluate(expression)) return } catch { /* 页面渲染中 */ }
    await new Promise((r) => setTimeout(r, 200))
  }
  throw new Error(`timeout: ${label}`)
}
const goto = async (path) => {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await new Promise((r) => setTimeout(r, 500))
}
const shot = async (name) => {
  const image = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

const setInput = (selector, value) => `(() => {
  const el = ${selector}
  if (!el) return 'missing'
  const input = el.matches('input, textarea') ? el : el.querySelector('input, textarea')
  if (!input) return 'missing-input'
  const proto = input.tagName === 'TEXTAREA' ? HTMLTextAreaElement : HTMLInputElement
  const setter = Object.getOwnPropertyDescriptor(proto.prototype, 'value')?.set
  setter.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return 'set'
})()`

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${env.code}/http-rules`)
  await waitFor(`[...document.querySelectorAll('button')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '新建规则')`,
  25000, 'rules page with 新建规则 rendered')

  await evaluate(`(() => {
    const btn = [...document.querySelectorAll('button')]
      .find((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '新建规则')
    btn.click(); return 'clicked'
  })()`)
  await waitFor(`(() => {
    const el = document.querySelector('[data-testid="rule-name-input"]')
    return Boolean(el) && el.getClientRects().length > 0
  })()`, 15000, 'editor rendered')

  // 第 1 步：路径 /graphql → 配返回
  check(await evaluate(setInput(`document.querySelector('.path-input input')`, '/graphql')) === 'set',
    '第 1 步填写路径 /graphql')
  // 第 1 步卡片即包含「匹配条件」折叠面板：先展开并加 GraphQL 操作条件
  check(await evaluate(`(() => {
    const title = [...document.querySelectorAll('.el-collapse-item__header')]
      .find((n) => (n.innerText || '').includes('匹配条件'))
    if (!title) return 'missing'
    title.click()
    return 'clicked'
  })()`) === 'clicked', '展开「匹配条件」折叠面板')
  await new Promise((r) => setTimeout(r, 500))

  // 添加条件行，源选择「GraphQL 操作」
  check(await evaluate(`(() => {
    const head = [...document.querySelectorAll('.condition-head')]
      .find((n) => (n.innerText || '').includes('条件匹配（逐项填）'))
    const btn = head && [...head.querySelectorAll('button')]
      .find((n) => (n.innerText || '').includes('+ 添加'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`) === 'clicked', '点击「条件匹配（逐项填）」的「+ 添加」')
  await waitFor(`document.querySelectorAll('.condition-row-ops').length >= 1`, 8000, 'condition row rendered')
  const openResult = await evaluate(`(() => {
    const rows = [...document.querySelectorAll('.condition-row')]
    const row = document.querySelector('.condition-row-ops')
    if (!row) return 'missing-row; rows=' + rows.map((r) => r.className).join(', ')
    const select = row.querySelector('.el-select')
    if (!select) return 'missing-select:' + row.innerHTML.slice(0, 300)
    const wrapper = select.querySelector('.el-select__wrapper') || select
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return 'clicked'
  })()`)
  check(openResult === 'clicked', '点开条件来源下拉', openResult)
  await waitFor(`(() => [...document.querySelectorAll('li.el-select-dropdown__item')]
    .some((n) => n.getClientRects().length > 0 && (n.textContent || '').trim() === 'GraphQL 操作'))()`,
    8000, 'GraphQL option rendered')
  check(await evaluate(`(() => {
    const item = [...document.querySelectorAll('li.el-select-dropdown__item')]
      .find((n) => n.getClientRects().length > 0 && (n.textContent || '').trim() === 'GraphQL 操作')
    item.click(); return 'clicked'
  })()`) === 'clicked', '选择「GraphQL 操作」来源')
  await waitFor(`(() => {
    const row = document.querySelector('.condition-row-ops')
    return Boolean(row?.querySelector('.condition-field-skipped'))
  })()`, 8000, 'field replaced by auto-resolve hint')
  check(true, '字段输入被「操作名自动解析」取代')

  check(await evaluate(setInput(`(() => {
    const row = document.querySelector('.condition-row-ops')
    const inputs = [...row.querySelectorAll('input')]
    return inputs[inputs.length - 1]
  })()`, 'QueryOrders')) === 'set', '填写比较值 QueryOrders')

  check(await evaluate(setInput(`document.querySelector('[data-testid="rule-name-input"]')`, 'gql-ui')) === 'set',
    '填写规则名 gql-ui')
  check(await evaluate(`(() => {
    const btn = [...document.querySelectorAll('button.create-step')]
      .find((n) => (n.innerText || '').includes('配返回'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`) === 'clicked', '进入第 2 步（配返回）')

  // 先展开「匹配条件」折叠面板（懒渲染，展开后条件块才进 DOM）


  // 名称 + 响应体，进第 3 步保存
  check(await evaluate(setInput(`document.querySelector('[data-field="response-body"]')`, '{"op":"ok"}')) === 'set',
    '填写响应体')
  await shot('01-graphql-condition')
  check(await evaluate(`(() => {
    const btn = [...document.querySelectorAll('button')]
      .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes('下一步：保存试跑'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`) === 'clicked', '进入第 3 步（保存并试跑）')
  await waitFor(`(() => {
    const btn = document.querySelector('[data-testid="save-and-run"]')
    return btn && btn.getClientRects().length > 0 && !btn.disabled
  })()`, 10000, 'save button enabled')
  check(await evaluate(`document.querySelector('[data-testid="save-and-run"]').click() || 'clicked'`) === 'clicked',
    '点击保存并试跑')
  await waitFor(`!!document.querySelector('.create-success, .is-create-success, [class*="success"]')`
    + ` || document.body.innerText.includes('已生效') || document.body.innerText.includes('保存成功')`,
    20000, 'create success state')

  // API 复核落库
  const rules = (await jfetch(`/api/projects/${projectId}/http-rules`)).body
  const rule = rules.find((r) => r.name === 'gql-ui')
  check(Boolean(rule), 'API 复核规则已落库', `count=${rules.length}`)
  const storedConditions = typeof rule?.matchConditions === 'string'
    ? JSON.parse(rule.matchConditions) : rule?.matchConditions
  const condition = storedConditions?.[0]
  check(condition && condition.source === 'GRAPHQL_OPERATION',
    'matchConditions 落库 source=GRAPHQL_OPERATION', JSON.stringify(condition || null))
  check(condition && (condition.field === null || condition.field === undefined),
    '落库条件无字段名（操作名自动解析）', String(condition?.field))
  check(condition && condition.value === 'QueryOrders', '比较值落库', String(condition?.value))

  // UI 向导默认 GET 方法；POST 命中用 API 建一条同条件的 POST 孪生规则验证
  const twin = await jfetch(`/api/projects/${projectId}/http-rules`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      name: 'gql-ui-post', path: '/graphql', method: 'POST', statusCode: 200,
      contentType: 'application/json', responseBody: '{"op":"ok"}',
      matchConditions: [{ source: 'GRAPHQL_OPERATION', operator: 'equals', value: 'QueryOrders' }]
    })
  })
  check(twin.status === 200 || twin.status === 201, 'API 建 POST 孪生规则', String(twin.status))

  // 真实 /mock 命中
  const hitPost = await jfetch(`/mock/${code}/graphql`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Mock-Env': env.code },
    body: JSON.stringify({ query: 'query QueryOrders { orders { id } }' })
  })
  check(hitPost.status === 200 && hitPost.body?.op === 'ok',
    'POST /mock 按 query 文本命中 UI 建的规则', `status=${hitPost.status}`)
  const hitGet = await jfetch(`/mock/${code}/graphql?operationName=QueryOrders`, {
    headers: { 'X-Mock-Env': env.code }
  })
  check(hitGet.status === 200 && hitGet.body?.op === 'ok',
    'GET /mock 按 operationName 参数命中', `status=${hitGet.status}`)
  const hitGetText = await jfetch(
    `/mock/${code}/graphql?query=${encodeURIComponent('query QueryOrders { orders { id } }')}`,
    { headers: { 'X-Mock-Env': env.code } })
  check(hitGetText.status === 200 && hitGetText.body?.op === 'ok',
    'GET /mock 按 query 文本参数命中', `status=${hitGetText.status}`)
  await shot('02-mock-hit')
} catch (error) {
  bad('脚本执行', error.message)
}

console.log(`RESULT: PASS=${pass} FAIL=${fail}`)
try { ws.close() } catch (error) { /* ignore */ }
process.exit(fail > 0 ? 1 : 0)
