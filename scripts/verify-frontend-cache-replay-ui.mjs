// CACHE 日志替代验证路径的常备 CDP 门禁（verify-all 调用，配套 ui_frontend_cache_replay_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。经隔离 API 建一次性项目并种下 get/set 两类 CACHE 日志，验证日志页
// get 行的「重放读取」按钮真实重读并留下新日志、结果行带「原始记录 → 现在」对照、深链跳缓存
// 工作台并按 key 预填搜索，set 行按钮是「为何不能重放」且拒绝行给出 key 现状、不写日志。
// 结束删除临时项目；常驻 8081/5173 全程不参与。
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

// ---- API 种子：临时项目 + 两条缓存（一条带 TTL，一条不过期）+ get/set 日志 ----
const code = `CE${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'cache replay gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const headers = { 'Content-Type': 'application/json' }
const setCache = async (key, value, ttlSeconds) => (await jget(`/api/projects/${projectId}/cache`, {
  method: 'PUT', headers, body: JSON.stringify({ key, value, ttlSeconds })
})).status
if ((await setCache('order:1001', '{"amount":100}', 3600)) > 299) throw new Error('set order:1001 failed')
const read = await jget(`/api/projects/${projectId}/cache/item?key=order:1001`)
if (read.body.found !== true) throw new Error('get order:1001 did not hit')
if ((await setCache('user:9', '{"v":1}', 0)) > 299) throw new Error('set user:9 failed')
const cacheTotal = async () => (await jget(`/api/projects/${projectId}/logs?type=CACHE&page=0&size=1`)).body.totalElements
const seededCount = await cacheTotal()
if (seededCount < 3) throw new Error(`expected set+get+set logs, got ${seededCount}`)
console.log(`seeded project=${projectId} cacheLogs=${seededCount}`)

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
const clickByText = (selector, text) => evaluate(`(() => {
  const el = [...document.querySelectorAll(${JSON.stringify(selector)})].find((n) => n.textContent.trim().includes(${JSON.stringify(text)}))
  if (!el) return 'missing'
  el.click()
  return 'clicked'
})()`)
// 点列表里目标等于某文本的行（.md-item-title 里的 mono 就是 target）。
const openLogRow = (target) => evaluate(`(() => {
  const row = [...document.querySelectorAll('.md-item')].find((r) => {
    const t = r.querySelector('.md-item-title')
    return t && t.textContent.trim() === ${JSON.stringify(target)}
  })
  if (!row) return 'missing'
  row.click()
  return 'clicked'
})()`)
const detailButtonText = () => evaluate(`(() => {
  const b = [...document.querySelectorAll('.md-detail-actions button')].find((n) => /重放读取|为何不能重放/.test(n.textContent))
  return b ? b.textContent.trim() : 'missing'
})()`)
const replayLines = () => evaluate(`[...document.querySelectorAll('.replay-row .replay-line')].map((n) => n.textContent).join(' | ')`)

try {
  await send('Page.enable')
  await goto('/projects')
  await evaluate(`localStorage.setItem('mock.projectId', ${JSON.stringify(String(projectId))})`)
  await goto('/logs')
  await waitFor(`[...document.querySelectorAll('.md-item')].some((r) => r.textContent.includes('get order:1001'))`,
    25000, 'cache get row renders')
  ok('日志页渲染出种子的 CACHE get 行')

  if (await openLogRow('get order:1001') !== 'clicked') throw new Error('get row not clickable')
  await waitFor(`Boolean(document.querySelector('.md-detail-panel')) && document.querySelector('.log-detail-title')?.textContent.trim() === 'get order:1001'`,
    15000, 'detail panel opens for get row')
  const getLabel = await detailButtonText()
  getLabel === '重放读取' ? ok('get 行按钮文案是「重放读取」', getLabel) : bad('get 行按钮文案', getLabel)

  const before = await cacheTotal()
  const ran = await clickByText('.md-detail-actions button', '重放读取')
  if (ran !== 'clicked') throw new Error('replay button not clickable')
  await waitFor(`Boolean(document.querySelector('.el-dialog .replay-row'))`, 20000, 'replay dialog row renders')
  const getNote = await evaluate(`document.querySelector('.el-dialog .replay-note')?.textContent || ''`)
  getNote.includes('缓存 get 记录按当前环境重读一次') ? ok('弹窗说明交代 get 重读会留新日志') : bad('弹窗说明', getNote.slice(0, 60))
  const getTitle = await evaluate(`document.querySelector('.el-dialog .replay-row-title')?.textContent || ''`)
  getTitle.includes('已按当前缓存重读') && getTitle.includes('命中') ? ok('重读答案标题说人话', getTitle.trim()) : bad('重读标题', getTitle.trim())
  const getLines = await replayLines()
  getLines.includes('原始记录 → 现在') && getLines.includes('HIT → HIT') && getLines.includes('order:1001')
    ? ok('结果行带 key 与「原始记录 → 现在」对照', getLines.slice(0, 90)) : bad('结果行', getLines.slice(0, 140))
  const after = await cacheTotal()
  after === before + 1 ? ok('重读在证据链里留下了一条新 CACHE 日志', `${before} -> ${after}`) : bad('重读后的日志数', `${before} -> ${after}`)
  await shot('cache-replay-read')

  const linked = await clickByText('.replay-row-actions button', '到缓存工作台看这个 key')
  if (linked !== 'clicked') throw new Error('deep-link button not found')
  await waitFor(`location.pathname.includes('/cache')`, 15000, 'navigated to cache workbench')
  const urlHas = await evaluate(`(/key=order%3A1001|key=order:1001/.test(location.search))`)
  urlHas ? ok('深链把 key 带进地址栏（可分享/可回退）', 'key=order:1001') : bad('深链参数', 'missing key')
  await waitFor(`document.querySelector('.md-list-search input')?.value === 'order:1001'`, 15000, 'cache search seeded from query')
  ok('缓存工作台按 key 预填了搜索框')
  const rowShown = await evaluate(`(() => {
    const rows = [...document.querySelectorAll('.md-item')].map((r) => r.textContent)
    return rows.length > 0 && rows.every((t) => t.includes('order:1001'))
  })()`)
  rowShown ? ok('列表只剩这个 key，可直接查看当前值') : bad('工作台过滤结果', 'rows do not match key')
  await shot('cache-replay-deeplink')

  await goto('/logs')
  await waitFor(`[...document.querySelectorAll('.md-item')].some((r) => r.textContent.includes('set user:9'))`,
    25000, 'cache set row renders')
  if (await openLogRow('set user:9') !== 'clicked') throw new Error('set row not clickable')
  await waitFor(`document.querySelector('.log-detail-title')?.textContent.trim() === 'set user:9'`, 15000, 'detail panel opens for set row')
  const setLabel = await detailButtonText()
  setLabel === '为何不能重放' ? ok('写记录按钮改口「为何不能重放」', setLabel) : bad('写记录按钮文案', setLabel)

  const beforeRefusal = await cacheTotal()
  const ran2 = await clickByText('.md-detail-actions button', '为何不能重放')
  if (ran2 !== 'clicked') throw new Error('refusal button not clickable')
  await waitFor(`Boolean(document.querySelector('.el-dialog .replay-row'))`, 20000, 'refusal dialog renders')
  const setTitle = await evaluate(`document.querySelector('.el-dialog .replay-row-title')?.textContent || ''`)
  setTitle.includes('缓存写操作不重放') && setTitle.includes('看现状去工作台') ? ok('拒绝标题直述替代路径', setTitle.trim()) : bad('拒绝标题', setTitle.trim())
  const setLines = await replayLines()
  setLines.includes('缓存当前状态') && setLines.includes('user:9') && setLines.includes('有值')
    ? ok('拒绝行带 key 现状（仍在、有值）', setLines.slice(0, 110)) : bad('拒绝行现状', setLines.slice(0, 140))
  const afterRefusal = await cacheTotal()
  afterRefusal === beforeRefusal ? ok('拒绝重放不写任何日志', `${beforeRefusal} -> ${afterRefusal}`) : bad('拒绝后的日志数', `${beforeRefusal} -> ${afterRefusal}`)
  await shot('cache-replay-refusal')
} catch (error) {
  bad('异常中断', error.message)
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  ws.close()
  console.log(JSON.stringify({ passed: pass, failures: fail, checks }))
  console.log(`\nCACHE-REPLAY-UI RESULT PASS=${pass} FAIL=${fail}`)
}
process.exit(fail === 0 ? 0 : 1)
