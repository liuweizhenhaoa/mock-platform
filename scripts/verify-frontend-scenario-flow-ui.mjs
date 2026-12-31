// 场景「步骤编排与成员条件」的常备 CDP 门禁（配套 ui_frontend_scenario_flow_smoke.sh，R26）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目由本脚本经 API 种入「两接口兜底 + 各一个可切换 Case」，
// 全程只走浏览器完成：新建场景 → 勾选两个接口 → 切「按步骤顺序」→ 调整步骤上下顺序 → 勾循环
// → 给 /api/sc 配条件 tier 等于 vip → 保存；启用后经 UI_BASE 真实请求验证：条件不满足回落兜底并
// 回显 1/2:condition-false、未轮到的第 2 步回落兜底并回显 2/2:waiting；编辑回填（编排/循环/条件）
// 并补变量 tier=vip 后保存：第 1 步注入 fast（1/2:injected）、第 2 步注入 quick（2/2:injected）、
// 循环回第 1 步再次 1/2:injected。卡片/横幅展示「顺序编排 · 循环」与「条件 1 个」。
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
const ok = (label, detail = '') => { pass += 1; console.log(`  [PASS] ${label}${detail ? ` (${detail})` : ''}`) }
const bad = (label, detail = '') => { fail += 1; console.log(`  [FAIL] ${label}${detail ? `: ${detail}` : ''}`) }
const check = (cond, label, detail = '') => (cond ? ok(label, detail) : bad(label, detail))

// ---- API 种子 ----
const code = `SFO${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'scenario flow ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code
const mkRule = async (name, path, caseName, priority, body) => (await jget(`/api/projects/${projectId}/http-rules`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    name, path, method: 'GET', statusCode: 200, contentType: 'application/json',
    responseBody: body,
    matchHeaders: caseName ? { 'X-Mock-Case': caseName } : {},
    priority, enabled: true, environmentId: env.id, permanent: true
  })
})).body
const fallbackSc = await mkRule('ui-fallback-sc', '/api/sc', null, 0, '{"tier":"base"}')
const fastRule = await mkRule('ui-fast', '/api/sc', 'fast', 10, '{"tier":"fast"}')
const fallbackPay = await mkRule('ui-fallback-pay', '/api/pay', null, 0, '{"tier":"pay-base"}')
const quickRule = await mkRule('ui-quick', '/api/pay', 'quick', 10, '{"tier":"quick"}')
if (!fallbackSc?.id || !fastRule?.id || !fallbackPay?.id || !quickRule?.id) throw new Error('rule seeding failed')

const mockHit = async (path) => {
  const res = await fetch(`${base}/mock/${code}${path}`, { headers: { 'X-Mock-Env': envCode } })
  return {
    status: res.status,
    text: await res.text(),
    step: res.headers.get('X-Mock-Scenario-Step') || '',
    mockCase: res.headers.get('X-Mock-Case') || ''
  }
}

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
const dlgByTitle = (title) => `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(title)}))()`
const pageText = `(() => document.querySelector('.page')?.innerText.replace(/\\s+/g, ' ') || '')()`
const dlgText = (title) => `(() => { const d = ${dlgByTitle(title)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
const clickWhere = (selector, fragment) => `(() => {
  const node = [...document.querySelectorAll(${JSON.stringify(selector)})]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`
const clickInDlg = (title, fragment) => `(() => {
  const d = ${dlgByTitle(title)}; if (!d) return 'missing-dialog'
  const node = [...d.querySelectorAll('button, .el-checkbox, .el-radio, .el-radio-button, [role="button"]')]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  const input = node.matches('.el-checkbox,.el-radio,.el-radio-button') ? node.querySelector('input') : node
  ;(input || node).click()
  return 'clicked'
})()`
const setInputValue = (expr, value) => `(() => {
  const el = ${expr}; if (!el) return 'missing'
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set
    || Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')?.set
  setter.call(el, ${JSON.stringify(value)})
  el.dispatchEvent(new Event('input', { bubbles: true }))
  return 'set'
})()`

try {
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto('/projects')
  await waitFor(`location.pathname === '/projects'`, 15000, 'projects route')
  await goto(`/p/${code}/e/${envCode}/scenarios`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('场景切换')`,
    15000, 'scenarios page title')

  const CREATE = '新建场景'
  check(await evaluate(clickWhere('button', '新建场景')) === 'clicked', '点击「新建场景」')
  await waitFor(`!!${dlgByTitle(CREATE)}`, 10000, 'create dialog open')
  await evaluate(setInputValue(`(${dlgByTitle(CREATE)})?.querySelector('input.el__inner, .el-input__inner')`, '顺序联调'))
  await evaluate(clickInDlg(CREATE, '/api/sc'))
  await new Promise((r) => setTimeout(r, 250))
  await evaluate(clickInDlg(CREATE, '/api/pay'))
  await new Promise((r) => setTimeout(r, 250))

  // 1) 编排区存在且默认自由：循环勾选框禁用
  const dlg0 = await evaluate(dlgText(CREATE))
  check(dlg0.includes('步骤编排与成员条件'), '编辑器出现「步骤编排与成员条件」区', dlg0.slice(0, 80))
  check(dlg0.includes('自由（默认）') && dlg0.includes('按步骤顺序'), '编排模式两个选项可见')
  check(await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; const cb = d?.querySelector('.orchestration-bar .el-checkbox input'); return !!cb && cb.disabled })()`),
    '自由模式下循环勾选框禁用')
  check(await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; const box = d?.querySelector('.when-list'); return !!box && box.querySelectorAll('.when-row').length === 2 })()`),
    '每个已选成员都有一行条件输入')

  // 2) 切到按步骤顺序：步骤列表出现、顺序为勾选顺序
  check(await evaluate(clickInDlg(CREATE, '按步骤顺序')) === 'clicked', '点击「按步骤顺序」')
  await new Promise((r) => setTimeout(r, 300))
  const stepRows = () => `[...(${dlgByTitle(CREATE)})?.querySelectorAll('.step-row') || []]`
  const order0 = await evaluate(`(() => ${stepRows()}.map((r) => r.innerText.replace(/\\s+/g, ' ')).join(' | '))()`)
  check(order0.indexOf('/api/sc') >= 0 && order0.indexOf('/api/pay') > order0.indexOf('/api/sc'),
    '步骤列表按勾选顺序展示 1→2', order0)
  const loopDisabled = await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; const cb = d?.querySelector('.orchestration-bar .el-checkbox input'); return !!cb && cb.disabled })()`)
  check(loopDisabled === false, '按步骤顺序模式下循环勾选框可点')

  // 调整步骤顺序：第一步下移 → /api/pay 变第 1 步；再上移复原
  const clickStepBtn = (idx, label) => `(() => {
    const row = ${stepRows()}[${idx}]; if (!row) return 'missing'
    const btn = [...row.querySelectorAll('button')].find((b) => (b.innerText || '').includes(${JSON.stringify(label)}))
    if (!btn || btn.disabled) return 'disabled'
    btn.click(); return 'clicked'
  })()`
  check(await evaluate(clickStepBtn(0, '下移')) === 'clicked', '点击第 1 步「下移」')
  await new Promise((r) => setTimeout(r, 250))
  const order1 = await evaluate(`(() => ${stepRows()}.map((r) => r.innerText.replace(/\\s+/g, ' ')).join(' | '))()`)
  check(order1.indexOf('/api/pay') < order1.indexOf('/api/sc'), '下移后 /api/pay 成为第 1 步', order1)
  check(await evaluate(clickStepBtn(1, '上移')) === 'clicked', '点击第 2 步「上移」复原')
  await new Promise((r) => setTimeout(r, 250))
  const order2 = await evaluate(`(() => ${stepRows()}.map((r) => r.innerText.replace(/\\s+/g, ' ')).join(' | '))()`)
  check(order2.indexOf('/api/sc') < order2.indexOf('/api/pay'), '上移后恢复 /api/sc 第 1 步', order2)

  // 勾循环
  check(await evaluate(clickInDlg(CREATE, '循环')) === 'clicked', '勾选「循环」')
  await new Promise((r) => setTimeout(r, 200))
  const loopChecked = await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; return !!d?.querySelector('.orchestration-bar .el-checkbox input')?.checked })()`)
  check(loopChecked, '循环勾选生效')

  // 3) 给 /api/sc 配条件 tier 等于 vip（算子默认 equals）
  const whenRow0 = `(${dlgByTitle(CREATE)})?.querySelector('.when-row')`
  check(await evaluate(setInputValue(`${whenRow0}?.querySelector('.when-var .el-input__inner')`, 'tier')) === 'set',
    '成员 /api/sc 条件变量名填写 tier')
  check(await evaluate(setInputValue(`${whenRow0}?.querySelector('.when-value .el-input__inner')`, 'vip')) === 'set',
    '成员 /api/sc 条件比较值填写 vip')
  await shot('01-flow-editor')

  await evaluate(clickInDlg(CREATE, '创建场景'))
  await waitFor(`!${dlgByTitle(CREATE)}`, 12000, 'create dialog close')
  const listText = await evaluate(pageText)
  check(listText.includes('顺序联调'), '场景卡片出现在列表')
  check(listText.includes('顺序编排 · 循环'), '卡片标注「顺序编排 · 循环」', listText.slice(0, 240))
  check(listText.includes('条件 1 个'), '卡片标注「条件 1 个」', listText.slice(0, 240))
  check(listText.includes('当 tier 等于 vip'), '卡片成员带条件徽标', listText.slice(0, 240))
  check(listText.includes('1. GET /api/sc'), '卡片成员带步骤序号 1', listText.slice(0, 160))

  // 4) 启用：条件不满足 → condition-false；未轮到第 2 步 → waiting（均回落兜底）
  check(await evaluate(clickWhere('.scenario-card button', '启用')) === 'clicked', '点击「启用」')
  await waitFor(`!!document.querySelector('.active-banner')`, 12000, 'active banner')
  const bannerText = await evaluate(`(() => { const b = document.querySelector('.active-banner'); return b ? b.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(bannerText.includes('顺序编排 · 循环') && bannerText.includes('条件 1 个'), '横幅标注编排与条件摘要', bannerText.slice(0, 200))

  const hitSc1 = await mockHit('/api/sc')
  check(hitSc1.text.includes('"base"'), '条件不满足：/api/sc 回落兜底 base', hitSc1.text.slice(0, 60))
  check(hitSc1.step === '1/2:condition-false', '条件不满足：回显 1/2:condition-false', hitSc1.step)
  check(hitSc1.mockCase === '', '条件不满足：未注入 Case 头', hitSc1.mockCase)
  const hitPay1 = await mockHit('/api/pay')
  check(hitPay1.text.includes('"pay-base"'), '未轮到第 2 步：/api/pay 回落兜底', hitPay1.text.slice(0, 60))
  check(hitPay1.step === '2/2:waiting', '未轮到第 2 步：回显 2/2:waiting', hitPay1.step)
  await shot('02-flow-active-waiting')

  // 5) 编辑回填：编排/循环/条件都在；补变量 tier=vip 后保存
  check(await evaluate(clickWhere('.scenario-card button', '编辑')) === 'clicked', '点击「编辑」')
  await waitFor(`!!${dlgByTitle('编辑场景')}`, 10000, 'edit dialog')
  const EDIT = '编辑场景'
  const orderedActive = await evaluate(`(() => { const d = ${dlgByTitle(EDIT)}; const btn = [...(d?.querySelectorAll('.orchestration-bar .el-radio-button') || [])].find((b) => (b.innerText || '').includes('按步骤顺序')); return !!btn && btn.classList.contains('is-active') })()`)
  check(orderedActive, '编辑回填：编排模式仍为按步骤顺序')
  const loopBack = await evaluate(`(() => { const d = ${dlgByTitle(EDIT)}; return !!d?.querySelector('.orchestration-bar .el-checkbox input')?.checked })()`)
  check(loopBack, '编辑回填：循环勾选保持')
  const whenBack = await evaluate(`(() => { const d = ${dlgByTitle(EDIT)}; const r = d?.querySelector('.when-row'); if (!r) return ''; return [r.querySelector('.when-var .el-input__inner')?.value, r.querySelector('.when-value .el-input__inner')?.value].join('|') })()`)
  check(whenBack === 'tier|vip', '编辑回填：条件变量与比较值保持', whenBack)
  const stepBack = await evaluate(`(() => { const d = ${dlgByTitle(EDIT)}; const r = d?.querySelector('.step-row'); return r ? r.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(stepBack.includes('/api/sc'), '编辑回填：步骤顺序保持 /api/sc 第 1 步', stepBack)

  check(await evaluate(clickInDlg(EDIT, '添加变量')) === 'clicked', '点击「添加变量」')
  await new Promise((r) => setTimeout(r, 250))
  check(await evaluate(setInputValue(`(${dlgByTitle(EDIT)})?.querySelector('.var-row .el-input__inner')`, 'tier')) === 'set', '变量名填 tier')
  check(await evaluate(setInputValue(`(${dlgByTitle(EDIT)})?.querySelectorAll('.var-row .el-input__inner')[1]`, 'vip')) === 'set', '变量值填 vip')
  await shot('03-flow-edit-backfill')
  await evaluate(clickInDlg(EDIT, '保存修改'))
  await waitFor(`!${dlgByTitle(EDIT)}`, 12000, 'edit dialog close')

  // 编辑保存重置游标；条件 tier=vip 满足 → 第 1 步注入 fast，第 2 步注入 quick，循环回第 1 步
  const hitSc2 = await mockHit('/api/sc')
  check(hitSc2.text.includes('"fast"'), '条件满足：第 1 步注入 fast', hitSc2.text.slice(0, 60))
  check(hitSc2.step === '1/2:injected', '第 1 步回显 1/2:injected', hitSc2.step)
  check(hitSc2.mockCase === 'fast', '第 1 步注入 X-Mock-Case: fast', hitSc2.mockCase)
  const hitPay2 = await mockHit('/api/pay')
  check(hitPay2.text.includes('"quick"'), '第 2 步注入 quick', hitPay2.text.slice(0, 60))
  check(hitPay2.step === '2/2:injected', '第 2 步回显 2/2:injected', hitPay2.step)
  const hitSc3 = await mockHit('/api/sc')
  check(hitSc3.text.includes('"fast"') && hitSc3.step === '1/2:injected', '循环：回到第 1 步再次注入 fast', hitSc3.step)
  await shot('04-flow-active-injected')
} catch (error) {
  bad('CDP 流程异常', String(error?.message || error).slice(0, 200))
} finally {
  try { ws.close() } catch { /* ignore */ }
}

console.log(`\nRESULT: PASS=${pass} FAIL=${fail}`)
process.exit(fail ? 1 : 0)
