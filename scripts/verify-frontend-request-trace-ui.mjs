// 命中追踪的常备 CDP 门禁（配套 ui_frontend_request_trace_smoke.sh，backlog R28）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目与两条规则（按页查询订单 / 命中规则测试）由本脚本经 API 创建，
// 随后全程走浏览器完成：调试台发未命中请求 → 未命中卡片显示最接近候选与提示（不再静默）→
// 打开追踪解释看到未命中原委与全量候选 → 未知/空追踪号报错 → 再查真实追踪号恢复 →
// 发命中请求 → 追踪解释说明命中规则（无最近候选）→ 调用日志页按追踪号查询同样可解释。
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

const code = `TUI${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'request trace ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code
const createRule = async (payload) => {
  const res = await jget(`/api/projects/${projectId}/http-rules`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ environmentId: env.id, permanent: true, enabled: true, ...payload })
  })
  if (res.status !== 200 && res.status !== 201) throw new Error(`rule seed HTTP ${res.status}`)
  return res.body
}
const queryRule = await createRule({
  name: '按页查询订单', path: '/orders/list', method: 'GET', matchQuery: { page: '1' },
  statusCode: 200, contentType: 'application/json', responseBody: '{"ok":true,"from":"A"}', priority: 5
})
const headerRule = await createRule({
  name: '租户头规则', path: '/orders/list', method: 'GET', matchHeaders: { 'X-Tenant': 'acme' },
  statusCode: 200, contentType: 'application/json', responseBody: '{"ok":true,"from":"B"}', priority: 1
})
const hitRule = await createRule({
  name: '命中规则测试', path: '/orders/hit', method: 'GET', statusCode: 200,
  contentType: 'application/json', responseBody: '{"ok":true,"hit":true}', priority: 2
})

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
const click = (selector) => `(() => {
  const el = document.querySelector(${JSON.stringify(selector)})
  if (!el || !el.getClientRects().length) return 'missing'
  el.click()
  return 'clicked'
})()`
const clickExpr = (expr) => `(() => {
  const el = ${expr}
  if (!el || !el.getClientRects().length) return 'missing'
  el.click()
  return 'clicked'
})()`
const pageText = `(() => document.querySelector('.page')?.innerText.replace(/\\s+/g, ' ') || '')()`

const DIALOG = '请求追踪解释'
const dlgByTitle = (title) => `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(title)}))()`
const dlgExists = `!!${dlgByTitle(DIALOG)}`
const dlgText = `(() => { const d = ${dlgByTitle(DIALOG)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
const setValue = (expr, value) => `(() => {
  const el = ${expr}; if (!el) return 'missing'
  const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype
  Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, ${JSON.stringify(value)})
  el.dispatchEvent(new Event('input', { bubbles: true }))
  return 'set'
})()`
const dlgInput = `(${dlgByTitle(DIALOG)})?.querySelector('.trace-input input')`
const lookupBtn = `(${dlgByTitle(DIALOG)})?.querySelector('.trace-lookup-btn')`
const pathInput = `(() => {
  const item = [...document.querySelectorAll('.request-line .el-form-item')]
    .find((fi) => (fi.querySelector('.el-form-item__label')?.textContent || '').trim() === '路径')
  return item?.querySelector('input') || null
})()`
const sendButton = `(() => [...document.querySelectorAll('button')]
  .find((b) => b.getClientRects().length > 0 && (b.innerText || '').includes('发送请求')))()`
const closeDialogBtn = `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return null
  return [...d.querySelectorAll('.el-dialog__footer button')]
    .find((b) => (b.innerText || '').includes('关闭')) || null
})()`
const traceTagText = `(() => document.querySelector('.trace-tag')?.innerText.trim() || '')()`

try {
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/debug`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('调试台')`,
    15000, 'debug page title')
  await waitFor(`!!(${pathInput})`, 10000, 'path input ready')

  // 1) 未命中：调试台不再静默，卡片展示最接近候选、提示与诊断头
  check(await evaluate(setValue(pathInput, '/orders/list')) === 'set', '填写路径 /orders/list')
  await evaluate(`(${sendButton}).click()`)
  await waitFor(`!!document.querySelector('.miss-card')`, 15000, 'miss card shown')
  let text = await evaluate(pageText)
  check(text.includes('未命中') && text.includes('QUERY_MISMATCH'), '未命中卡片显示原因码', text.slice(0, 240))
  check(text.includes('未命中任何规则') && text.includes(`最接近的是 #${queryRule.id}`),
    '未命中卡片显示后端 hint 并点名最接近候选', text.slice(0, 300))
  check(text.includes(`#${queryRule.id} 按页查询订单`) && text.includes('差 1 个条件'),
    '候选列表展示规则与失败条件数', text.slice(0, 320))
  check(text.includes('缺少查询参数 page'), '候选给出可读失败原因', text.slice(0, 360))
  check(text.includes(`#${headerRule.id} 租户头规则`), '第二条候选同列展示', text.slice(0, 380))
  check(text.includes('x-mock-miss-reason') && text.includes('x-mock-candidate-count'),
    '响应头回显未命中原因与候选数', text.slice(0, 420))
  const missTrace = await evaluate(traceTagText)
  check(missTrace.length >= 8, '未命中响应带平台追踪号', missTrace)
  await shot('01-debug-miss')

  // 2) 追踪解释弹窗（未命中）：点卡片里的「追踪解释」自动查询
  check(await evaluate(click('[data-testid="debug-miss-trace"]')) === 'clicked', '点击未命中卡片的「追踪解释」')
  await waitFor(`${dlgExists} && !!(${dlgByTitle(DIALOG)})?.querySelector('[data-testid="trace-result"]')`,
    15000, 'trace dialog miss result')
  text = await evaluate(dlgText)
  check(text.includes('未命中'), '弹窗展示未命中结论', text.slice(0, 200))
  check(text.includes('未命中任何规则（QUERY_MISMATCH）'), '标题带原因码', text.slice(0, 220))
  check(text.includes('最接近的候选') && text.includes(`#${queryRule.id} 按页查询订单`),
    '弹窗列出最接近候选', text.slice(0, 320))
  check(text.includes('差 1 个条件') && text.includes('缺少查询参数 page'),
    '最接近候选带失败条件与说明', text.slice(0, 360))
  check(text.includes('全部候选（3 条规则）'), '弹窗列出全量候选数', text.slice(0, 380))
  check(text.includes('回退真实服务'), '未命中时提示会回退真实服务', text.slice(0, 400))
  check(text.includes('追踪号来自响应头') || text.includes('查询只读'), '弹窗含只读口径说明', text.slice(0, 420))
  await shot('02-trace-dialog-miss')

  // 3) 弹窗内校验与重新查询：未知追踪号报错 → 空输入报错 → 真实追踪号恢复
  check(await evaluate(setValue(dlgInput, 'no-such-trace-ui-404')) === 'set', '输入未知追踪号')
  check(await evaluate(clickExpr(lookupBtn)) === 'clicked', '点击「追踪」')
  await waitFor(`(${dlgText}).includes('未找到追踪号')`, 10000, 'unknown trace error')
  text = await evaluate(dlgText)
  check(text.includes('未找到追踪号'), '未知追踪号在弹窗内报错', text.slice(0, 220))
  check(!text.includes('全部候选'), '报错后不残留上次结果', text.slice(0, 220))

  check(await evaluate(setValue(dlgInput, '')) === 'set', '清空追踪号')
  await evaluate(`(${lookupBtn}).click()`)
  await waitFor(`(${dlgText}).includes('请输入追踪号')`, 5000, 'empty trace error')
  check((await evaluate(dlgText)).includes('请输入追踪号'), '空追踪号前端即时拦截')

  check(await evaluate(setValue(dlgInput, missTrace)) === 'set', '输入真实未命中追踪号')
  await evaluate(`(${lookupBtn}).click()`)
  await waitFor(`(${dlgText}).includes('全部候选（3 条规则）')`, 15000, 'miss trace requery')
  text = await evaluate(dlgText)
  check(text.includes('未命中任何规则（QUERY_MISMATCH）') && text.includes(missTrace),
    '真实追踪号重新查出未命中原委', text.slice(0, 240))

  check(await evaluate(clickExpr(closeDialogBtn)) === 'clicked', '关闭追踪弹窗')
  await waitFor(`!(${dlgExists})`, 10000, 'trace dialog closed')

  // 4) 命中请求：追踪解释说明命中规则且没有最近候选
  check(await evaluate(setValue(pathInput, '/orders/hit')) === 'set', '填写路径 /orders/hit')
  await evaluate(`(${sendButton}).click()`)
  await waitFor(`!!document.querySelector('.match-banner')`, 15000, 'hit banner shown')
  text = await evaluate(pageText)
  check(text.includes(`规则 #${hitRule.id}「命中规则测试」`), '命中横幅显示命中规则', text.slice(0, 260))
  const hitTrace = await evaluate(traceTagText)
  check(hitTrace.length >= 8 && hitTrace !== missTrace, '命中请求带新的追踪号', hitTrace)
  await shot('03-debug-hit')

  check(await evaluate(click('[data-testid="debug-trace-explain"]')) === 'clicked', '点击工具条的「追踪解释」')
  await waitFor(`${dlgExists} && !!(${dlgByTitle(DIALOG)})?.querySelector('[data-testid="trace-result"]')`,
    15000, 'trace dialog hit result')
  text = await evaluate(dlgText)
  check(text.includes('命中规则'), '命中追踪显示命中结论', text.slice(0, 200))
  check(text.includes(`命中规则 #${hitRule.id}「命中规则测试」`), '命中追踪点明规则', text.slice(0, 240))
  check(text.includes('条件全部满足') || text.includes('这条规则应答'), '命中候选说明全部条件满足', text.slice(0, 320))
  check(!text.includes('最接近的候选'), '命中时不显示最接近候选区', text.slice(0, 320))
  check(!text.includes('回退真实服务'), '命中时不提示回退', text.slice(0, 320))
  await shot('04-trace-dialog-hit')

  check(await evaluate(clickExpr(closeDialogBtn)) === 'clicked', '关闭命中追踪弹窗')
  await waitFor(`!(${dlgExists})`, 10000, 'trace dialog closed after hit')

  // 5) 调用日志页入口：按追踪号查询命中解释
  await goto(`/p/${code}/e/${envCode}/logs`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('调用日志')`,
    15000, 'logs page title')
  check(await evaluate(click('[data-testid="logs-trace-explain"]')) === 'clicked', '点击日志页「追踪解释」')
  await waitFor(dlgExists, 10000, 'logs trace dialog open')
  check(!(await evaluate(dlgText)).includes('全部候选'), '日志页入口初始不自动查询')
  check(await evaluate(setValue(dlgInput, hitTrace)) === 'set', '在日志页弹窗输入命中追踪号')
  await evaluate(`(${lookupBtn}).click()`)
  await waitFor(`(${dlgText}).includes(${JSON.stringify(`命中规则 #${hitRule.id}「命中规则测试」`)})`,
    15000, 'logs trace hit result')
  text = await evaluate(dlgText)
  check(text.includes('命中规则') && text.includes(hitTrace), '日志页追踪解释同样可解释命中', text.slice(0, 260))
  await shot('05-trace-dialog-from-logs')
} catch (error) {
  bad('CDP 流程异常', String(error?.message || error).slice(0, 260))
  try { await shot('99-crash') } catch { /* 截图失败不掩盖首因 */ }
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  console.log(`\n[ui-trace] PASS=${pass} FAIL=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
