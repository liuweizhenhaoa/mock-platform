// 示例项目（R34）的常备 CDP 门禁（配套 ui_frontend_sample_project_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、UI_SHOT_DIR。
// 全程走浏览器：项目页点「创建示例项目」→ 提示条与跳转 → 规则页能看到示例规则 → 场景页能看到
// 「下单支付成功」；再用真实 /mock 请求验证示例规则可直接命中。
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
  pass += 1; if (detail) console.log(`  [PASS] ${label} (${detail})`); else console.log(`  [PASS] ${label}`)
}
const bad = (label, detail = '') => {
  fail += 1; console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`)
}
const check = (cond, label, detail = '') => (cond ? ok(label, detail) : bad(label, detail))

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
    pending.set(id, {
      resolve: (v) => { clearTimeout(timer); resolve(v) },
      reject: (e) => { clearTimeout(timer); reject(e) }
    })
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
const apiJson = async (path) => {
  const res = await fetch(`${base}${path}`)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })

  // 1) 项目页有「创建示例项目」入口
  await goto('/projects')
  await waitFor(`document.body.innerText.includes('项目与成员')`, 20000, 'projects page rendered')
  const buttonText = await evaluate(`(() => {
    const host = document.querySelector('[data-testid="create-sample-project"]')
    const btn = host?.matches('button') ? host : host?.querySelector('button')
    return btn ? btn.innerText.trim() : ''
  })()`)
  check(buttonText === '创建示例项目', '项目页提供「创建示例项目」按钮', buttonText)
  await shot('01-projects-page')

  // 2) 点击创建：提示条 + 自动进入示例项目概览
  await evaluate(`(() => {
    const host = document.querySelector('[data-testid="create-sample-project"]')
    const btn = host?.matches('button') ? host : host?.querySelector('button')
    btn.click()
  })()`)
  await waitFor(`location.pathname.includes('/p/sample-shop/e/default/')`, 20000, 'navigates into sample-shop/default')
  const landed = await evaluate(`location.pathname`)
  check(landed.startsWith('/p/sample-shop/e/default/'), '创建后自动进入示例项目默认环境', landed)
  const toast = await evaluate(`[...document.querySelectorAll('.el-message')].map((n) => n.innerText).join(' | ')`)
  check(toast.includes('示例项目：电商下单链路') && toast.includes('9 条规则') && toast.includes('1 个场景'),
    '提示条给出项目名与规则/场景数量', toast)
  await waitFor(`document.body.innerText.includes('电商下单链路') || document.body.innerText.includes('sample-shop')`,
    15000, 'overview shows the sample project')
  await shot('02-sample-overview')

  // 3) 平台数据：9 条规则、1 个场景
  const projects = await apiJson('/api/projects')
  const sample = (projects.body || []).find((item) => item.code === 'sample-shop')
  check(Boolean(sample), '项目列表出现 code=sample-shop 的示例项目', sample?.name)
  const rules = await apiJson(`/api/projects/${sample.id}/http-rules?environment=default`)
  check(rules.status === 200 && rules.body.length === 9, '示例项目默认环境有 9 条规则', String(rules.body?.length))
  const scenarios = await apiJson(`/api/projects/${sample.id}/scenarios?environment=default`)
  check(scenarios.status === 200 && scenarios.body.length === 1 && scenarios.body[0].name === '下单支付成功',
    '示例项目带 1 个「下单支付成功」场景', scenarios.body?.[0]?.name)

  // 4) 规则页能看到示例规则（多 Case 支付与通配推荐）
  await goto('/p/sample-shop/e/default/http-rules')
  await waitFor(`[...document.querySelectorAll('button')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '规则分析')`, 25000, 'rules page rendered')
  await waitFor(`document.body.innerText.includes('/api/pay') && document.body.innerText.includes('/api/recommend/**')`,
    15000, 'sample rules visible in rules page')
  // 切到「按规则」视图，核对 9 条示例规则名称都在页面上
  await evaluate(`(() => {
    const btn = [...document.querySelectorAll('[data-testid="rules-view-switch"] label, [data-testid="rules-view-switch"] .el-radio-button')]
      .find((node) => (node.innerText || '').includes('按规则'))
    if (btn) (btn.querySelector('input') || btn).click()
  })()`)
  await waitFor(`document.querySelectorAll('.rule-item').length === 9`, 15000, 'rule view lists 9 sample rules')
  const rulesText = await evaluate(`document.body.innerText`)
  check(rulesText.includes('支付成功（Case success）') && rulesText.includes('支付失败（Case declined）'),
    '规则页展示支付的两个 Case 规则')
  check(rulesText.includes('支付默认兜底') && rulesText.includes('优惠券（延迟 300ms）'),
    '规则页展示兜底与延迟示例规则')
  await shot('03-sample-rules')

  // 5) 场景页能看到示例场景
  await goto('/p/sample-shop/e/default/scenarios')
  await waitFor(`document.body.innerText.includes('下单支付成功')`, 20000, 'scenarios page shows sample scenario')
  check(true, '场景切换页展示「下单支付成功」示例场景')
  await shot('04-sample-scenarios')

  // 6) 真实 /mock 请求：动态模板与多 Case
  const pay = async (headers) => {
    const res = await fetch(`${base}/mock/sample-shop/api/pay`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Mock-Env': 'default', ...headers },
      body: '{}'
    })
    return { status: res.status, body: await res.json().catch(() => ({})) }
  }
  const success = await pay({ 'X-Mock-Case': 'success' })
  const declined = await pay({ 'X-Mock-Case': 'declined' })
  const fallback = await pay({})
  check(success.status === 200 && success.body?.data?.payStatus === 'SUCCESS', 'X-Mock-Case: success 命中支付成功', JSON.stringify(success.body))
  check(declined.status === 200 && declined.body?.code === 1001 && declined.body?.message === '银行卡余额不足',
    'X-Mock-Case: declined 命中支付失败', JSON.stringify(declined.body))
  check(fallback.status === 200 && fallback.body?.data?.payStatus === 'PENDING', '不带 Case 头走默认兜底 PENDING', JSON.stringify(fallback.body))
  const loginRes = await fetch(`${base}/mock/sample-shop/api/auth/login`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Mock-Env': 'default' }, body: '{}'
  })
  const login = await loginRes.json().catch(() => ({}))
  check(loginRes.status === 200 && login?.data?.token && !String(login.data.token).includes('{{'),
    '登录动态模板 {{random.uuid}} 已渲染', String(login?.data?.token).slice(0, 12))
} catch (error) {
  bad('脚本执行', error.message)
}

console.log(`RESULT: PASS=${pass} FAIL=${fail}`)
try { ws.close() } catch (error) { /* ignore */ }
process.exit(fail > 0 ? 1 : 0)
