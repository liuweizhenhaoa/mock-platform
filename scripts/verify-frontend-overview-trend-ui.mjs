// Overview「调用趋势」改走 hit-trend 端点的常备 CDP 门禁（配套 ui_frontend_overview_trend_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。脚本自建一次性临时项目：命中 ×3 + reset 故障 ×1 + 未命中 ×2，
// 然后在 Overview 验证：柱状图与图例数字全部等于 hit-trend 端点的服务端聚合（不再有「只拉
// 最近 200 条日志」的客户端截断口径）、近 1 小时命中率卡同端点、24h/7d 两档柱数正确、
// tooltip 带「含 N 次被故障注入」、旧文案「基于最近 …」消失。结束删除临时项目；
// 常驻 8081/5173 全程不参与。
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

// ---- API 种子：临时项目 + 正常规则×1（命中 3 次）+ reset 故障规则×1（命中 1 次）+ 未命中 2 次 ----
const code = `OV${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'overview trend gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = (envs.body.find((e) => e.code === 'default') || envs.body[0])
const envCode = env.code
const mkRule = async (name, path, fault) => (await jget(`/api/projects/${projectId}/http-rules`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    name, path, method: 'ANY', statusCode: 200, contentType: 'application/json',
    responseBody: '{"ok":true}', priority: 10, enabled: true, environmentId: env.id, permanent: true,
    ...(fault ? { faultInjection: { mode: fault, holdMs: 500 } } : {})
  })
})).body
const ruleOk = await mkRule('ov-ok', '/api/ovok', '')
const ruleBad = await mkRule('ov-reset', '/api/ovbad', 'reset')
if (!ruleOk?.id || !ruleBad?.id) throw new Error('rule seeding failed')
const mockGet = async (path) => {
  try {
    const res = await fetch(`${base}/mock/${code}${path}`, { headers: { 'X-Mock-Env': envCode } })
    await res.arrayBuffer() // 不排空响应体时服务端链路可能被打断，日志行会缺
  } catch { /* reset 断连是预期 */ }
}
await mockGet('/api/ovok'); await mockGet('/api/ovok'); await mockGet('/api/ovok')
await mockGet('/api/ovbad')
await mockGet('/api/ovnone'); await mockGet('/api/ovnone')

// ---- 端点口径基准：Overview 必须显示的六个数（hits 4 / misses 2 / faults 1）----
const hourTrend = await jget(`/api/projects/${projectId}/http-rules/hit-trend?environment=${envCode}&granularity=hour&hours=24`)
const EXPECT = {
  hits: hourTrend.body?.totals?.hits,
  misses: hourTrend.body?.totals?.misses,
  faults: hourTrend.body?.totals?.faults
}
if (EXPECT.hits !== 4 || EXPECT.misses !== 2 || EXPECT.faults !== 1) {
  throw new Error(`endpoint seeding mismatch: ${JSON.stringify(hourTrend.body?.totals)}`)
}
const lastHourBar = (hourTrend.body.buckets || []).at(-1)
console.log(`seeded project=${projectId} env=${envCode} totals=${JSON.stringify(EXPECT)} lastBucket=${lastHourBar?.t}`)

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
  await goto('/')
  await waitFor(`Boolean(document.querySelector('.trend-panel .chart-legend')) && /命中 ${EXPECT.hits}/.test(document.querySelector('.trend-panel .chart-meta')?.textContent || '')`,
    25000, 'overview trend legend matches endpoint')
  ok(`图例命中数与服务端 hour 档一致（${EXPECT.hits} 次）`)

  const missLegend = await evaluate(`document.querySelector('.trend-panel .chart-meta')?.textContent || ''`)
  missLegend.includes(`未命中 ${EXPECT.misses}`) ? ok(`图例未命中数一致（${EXPECT.misses} 次）`) : bad('图例未命中数', missLegend.trim())
  const faultLegend = await evaluate(`[...document.querySelectorAll('.trend-panel .chart-legend')].map((n) => n.textContent).join('|')`)
  faultLegend.includes(`其中故障注入 ${EXPECT.faults}`) ? ok('故障注入图例出现且等于端点 faults', faultLegend.slice(0, 90))
    : bad('故障注入图例', faultLegend.slice(0, 90))

  const headerNote = await evaluate(`document.querySelector('.trend-panel .panel-head p')?.textContent || ''`)
  headerNote.includes('同一服务端口径') && !headerNote.includes('基于最近')
    ? ok('标题口径文案改为「与规则页时间趋势同源」，旧的 200 条截断文案已消失') : bad('标题口径文案', headerNote.trim())

  const hourCols = await evaluate(`document.querySelectorAll('.trend-panel .chart-col').length`)
  hourCols === 24 ? ok('24 小时档渲染 24 根柱子', String(hourCols)) : bad('24 小时档柱数', `got ${hourCols}`)

  const hitCard = await evaluate(`document.querySelector('[data-progress="hit"]')?.textContent || ''`)
  hitCard.includes(`${EXPECT.hits} / ${EXPECT.hits + EXPECT.misses} 次命中`)
    ? ok('命中率卡改读分钟档端点，数字不再来自本地过滤', hitCard.replace(/\s+/g, ' ').slice(0, 60))
    : bad('命中率卡文案', hitCard.replace(/\s+/g, ' ').slice(0, 80))
  const hitRateValue = await evaluate(`document.querySelector('[data-progress="hit"] .progress-value')?.textContent.trim() || ''`)
  hitRateValue === '67%' ? ok('近 1 小时命中率 = 4/6 ≈ 67%', hitRateValue) : bad('命中率数值', hitRateValue)

  await evaluate(`(() => { const cols = document.querySelectorAll('.trend-panel .chart-col'); cols[cols.length - 1].click(); return cols.length })()`)
  await waitFor(`Boolean(document.querySelector('.trend-panel .chart-col.is-selected .chart-tip'))`, 10000, 'tooltip opens on last bar')
  const tipText = await evaluate(`document.querySelector('.trend-panel .chart-col.is-selected .chart-tip')?.textContent || ''`)
  tipText.includes('次调用') && Number(tipText.match(/(\d+) 次调用/)?.[1]) > 0
    ? ok('末柱 tooltip 有真实调用数', tipText.replace(/\s+/g, ' ').slice(0, 80)) : bad('tooltip 读数', tipText.slice(0, 80))
  tipText.includes(`含 ${EXPECT.faults} 次被故障注入`)
    ? ok('tooltip 补了「含 N 次被故障注入」一行') : bad('tooltip 故障行', tipText.replace(/\s+/g, ' ').slice(0, 80))
  await shot('overview-trend-hour')

  const dayToggle = await evaluate(`(() => { const b = [...document.querySelectorAll('.trend-panel .chart-toggle button')].find((n) => n.textContent.includes('7 天')); if (!b) return 'missing'; b.click(); return 'clicked' })()`)
  if (dayToggle !== 'clicked') throw new Error('7 天切换按钮缺失')
  await waitFor(`document.querySelectorAll('.trend-panel .chart-col').length === 7`, 15000, 'day mode renders 7 bars')
  ok('切到 7 天档渲染 7 根按天柱子')
  const dayHeader = await evaluate(`document.querySelector('.trend-panel .panel-head p')?.textContent || ''`)
  dayHeader.includes('按自然日聚合') ? ok('天档标题交代按自然日（UTC 日桶）口径', dayHeader.trim().slice(0, 60)) : bad('天档标题', dayHeader.trim())
  const dayLegend = await evaluate(`document.querySelector('.trend-panel .chart-meta')?.textContent || ''`)
  dayLegend.includes(`命中 ${EXPECT.hits}`) && dayLegend.includes(`未命中 ${EXPECT.misses}`)
    ? ok('天档汇总与小时档同源一致') : bad('天档图例', dayLegend.trim())
  await shot('overview-trend-day')

  await evaluate(`(() => { const b = [...document.querySelectorAll('.trend-panel .chart-toggle button')].find((n) => n.textContent.includes('24 小时')); b.click(); return 'clicked' })()`)
  await waitFor(`document.querySelectorAll('.trend-panel .chart-col').length === 24`, 15000, 'back to hour mode')
  ok('切回 24 小时档柱数恢复（无需刷新页面）')

  // 服务端再打一次流量，刷新后图表必须跟上（证明读的是端点而不是构建期常量）
  await mockGet('/api/ovok')
  await goto('/')
  await waitFor(`/命中 ${EXPECT.hits + 1}/.test(document.querySelector('.trend-panel .chart-meta')?.textContent || '')`,
    20000, 'legend reflects new traffic after reload')
  ok('新流量刷新后反映在图上（命中 +1），端点读数实时')
} catch (error) {
  bad('异常中断', error.message)
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  ws.close()
  console.log(JSON.stringify({ passed: pass, failures: fail, checks }))
  console.log(`\nOVERVIEW-TREND-UI RESULT PASS=${pass} FAIL=${fail}`)
}
process.exit(fail === 0 ? 0 : 1)
