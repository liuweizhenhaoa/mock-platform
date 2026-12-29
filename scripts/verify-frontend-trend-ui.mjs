// 近 24h 趋势弹窗的常备 CDP 门禁（verify-all 调用，配套 ui_frontend_trend_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。脚本自建一次性临时项目（正常命中 x2 + reset 故障 x1 + 未命中 x1），
// 验证「一眼看明白 + 可下钻」：顶栏入口、五档窗口切换（60 分钟柱 / 7 天柱）、人话汇总 + 故障提示、
// 图例、「只看故障注入」下钻到 /logs?fault=true 且列表只剩故障行。结束删除临时项目。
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

const checks = []
let pass = 0
let fail = 0
const ok = (label, detail = '') => {
  pass += 1; checks.push({ label, ok: true, detail }); console.log(`  [PASS] ${label}${detail ? ` (${detail})` : ''}`)
}
const bad = (label, detail = '') => {
  fail += 1; checks.push({ label, ok: false, detail }); console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`)
}

// ---- API 种子：临时项目 + 1 正常规则 + 1 reset 故障规则 + 1 次未命中 ----
const code = `TR${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'trend gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const envId = (envs.body.find((e) => e.code === 'default') || envs.body[0]).id
const mkRule = async (name, path, fault) => (await jget(`/api/projects/${projectId}/http-rules`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    name, path, method: 'ANY', statusCode: 200, contentType: 'application/json',
    responseBody: '{"ok":true}', priority: 10, enabled: true, environmentId: envId, permanent: true,
    ...(fault ? { faultInjection: { mode: fault, holdMs: 500 } } : {})
  })
})).body
const ruleOk = await mkRule('trend-ok', '/api/trendok', '')
const ruleBad = await mkRule('trend-reset', '/api/trendbad', 'reset')
const mockGet = async (path) => {
  try {
    const res = await fetch(`${base}/mock/${code}${path}`, { headers: { 'X-Mock-Env': 'default' } })
    await res.arrayBuffer() // 不排空响应体时服务端链路可能被打断，日志行会缺
  } catch { /* reset 断连是预期 */ }
}
await mockGet('/api/trendok')
await mockGet('/api/trendok')
await mockGet('/api/trendbad')
await mockGet('/api/trendnone')
if (!ruleOk?.id || !ruleBad?.id) throw new Error('rule seeding failed')
console.log(`seeded project=${projectId} ok=${ruleOk.id} reset=${ruleBad.id}`)

// ---- CDP ----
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
    try { if (await evaluate(expression)) return } catch { /* 页面跳转中 */ }
    await new Promise((r) => setTimeout(r, 200))
  }
  throw new Error(`timeout: ${label}`)
}
const goto = async (path) => {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await new Promise((r) => setTimeout(r, 400))
}
const shot = async (name) => {
  const image = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

try {
  await send('Page.enable')
  await goto('/projects')
  await evaluate(`localStorage.setItem('mock.projectId', ${JSON.stringify(String(projectId))})`)
  await goto('/http-rules')
  await waitFor(`Boolean(document.querySelector('[data-testid="ecw-root"]'))`, 25000, 'workbench renders')
  await waitFor(`Boolean(document.querySelector('[data-testid="ecw-trend"]'))`, 15000, 'trend entry in traffic bar')
  ok('「时间趋势」入口出现在按接口顶栏')

  await evaluate(`document.querySelector('[data-testid="ecw-trend"]').click(); 'clicked'`)
  await waitFor(`document.querySelectorAll('[data-testid="ht-dialog"] .ht-col').length`, 15000, 'chart buckets render')
  const cols = await evaluate(`document.querySelectorAll('[data-testid="ht-dialog"] .ht-col').length`)
  cols === 24 ? ok('小时视图 24 根柱子', String(cols)) : bad('小时视图柱数', `got ${cols}`)
  const totals = await evaluate(`document.querySelector('[data-testid="ht-totals"]')?.textContent || ''`)
  // 顶栏入口按「当前接口卡片」下钻打开，命中数按该规则计，这里验文案结构与故障提示
  const want = /近 24 小时 \d+ 次命中/.test(totals) && totals.includes('其中 1 次被故障注入')
  want ? ok('汇总文案说人话且带故障提示', totals.trim()) : bad('汇总文案', totals.trim())
  const legend = await evaluate(`document.querySelector('[data-testid="ht-dialog"] .ht-legend')?.textContent || ''`)
  legend.includes('被故障注入') ? ok('图例含故障注入说明') : bad('图例缺故障说明', legend.trim())
  await shot('trend-hour')

  const radioCount = await evaluate(`document.querySelectorAll('[data-testid="ht-granularity"] input').length`)
  radioCount === 5 ? ok('档位切换有 5 档（1 小时/6 小时/24 小时/7 天/30 天）', String(radioCount))
    : bad('档位数量', `got ${radioCount}`)
  await evaluate(`(() => { const inputs = document.querySelectorAll('[data-testid="ht-granularity"] input'); inputs[0].click(); return inputs.length })()`)
  await waitFor(`document.querySelectorAll('[data-testid="ht-dialog"] .ht-col').length === 60`, 15000, 'minute buckets 60')
  ok('切到近 1 小时后是 60 根柱子')
  await shot('trend-minute')

  await evaluate(`(() => { const inputs = document.querySelectorAll('[data-testid="ht-granularity"] input'); inputs[3].click(); return inputs.length })()`)
  await waitFor(`document.querySelectorAll('[data-testid="ht-dialog"] .ht-col').length === 7`, 15000, 'day buckets 7')
  const dayTitle = await evaluate(`document.querySelector('[data-testid="ht-dialog"] .el-dialog__title')?.textContent || ''`)
  dayTitle.includes('近 7 天') ? ok('切到近 7 天是 7 根按天平齐的柱子', dayTitle.trim())
    : bad('天档标题', dayTitle.trim())
  const dayTotals = await evaluate(`document.querySelector('[data-testid="ht-totals"]')?.textContent || ''`)
  dayTotals.includes('近 7 天') ? ok('天档汇总文案跟随档位', dayTotals.trim()) : bad('天档汇总文案', dayTotals.trim())
  await shot('trend-day')

  const drillFault = await evaluate(`(() => { const b = document.querySelector('[data-testid="ht-drill-fault"]'); if (!b) return 'missing'; b.click(); return 'clicked' })()`)
  drillFault === 'clicked' ? ok('有故障时出现「只看故障注入」下钻按钮') : bad('下钻按钮缺失', drillFault)
  await waitFor(`location.pathname === '/logs' && new URLSearchParams(location.search).get('fault') === 'true'`,
    15000, 'logs route with fault filter')
  ok('下钻跳转日志页且地址栏带 fault=true', await evaluate('location.search'))
  await waitFor(`Boolean(document.querySelector('.log-fault-filter input'))`, 15000, 'fault checkbox mounts')
  const checked = await evaluate(`document.querySelector('.log-fault-filter input').checked`)
  checked ? ok('日志页「只看故障注入」勾选框已勾上') : bad('勾选框未勾上')
  await waitFor(`document.querySelectorAll('.md-item').length >= 1`, 15000, 'fault list rows load')
  await new Promise((r) => setTimeout(r, 500)) // 等空态/渲染稳定
  const rows = await evaluate(`document.querySelectorAll('.md-item').length`)
  rows === 1 ? ok('列表只剩那条被故障注入的记录', `rows=${rows}`) : bad('故障列表行数', `rows=${rows}`)
  await shot('logs-drill')
} catch (error) {
  bad('异常中断', error.message)
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  ws.close()
  console.log(JSON.stringify({ passed: pass, failures: fail, checks }))
  console.log(`\nTREND-UI RESULT PASS=${pass} FAIL=${fail}`)
}
process.exit(fail === 0 ? 0 : 1)
