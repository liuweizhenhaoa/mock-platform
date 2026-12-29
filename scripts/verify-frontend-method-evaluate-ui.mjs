// 方法规则「试推演」入口的常备 CDP 门禁（verify-all 调用，配套 ui_frontend_method_evaluate_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。脚本经隔离 API 建一次性项目 + 两条方法规则（CONTAINS 启用 / EQUALS 停用），
// 验证「从规则页就能问：现在调用会命中吗」——入口在编辑器「更多」菜单、弹窗按规则预填参数与环境、
// 命中/不命中结果走与日志页同一套行渲染、改参数即时再推演，并且全程不产生任何调用日志。结束删除临时项目。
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

// ---- API 种子：临时项目 + 1 条启用 CONTAINS + 1 条停用 EQUALS（高优先级）----
const code = `ME${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'evaluate gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const envId = (envs.body.find((e) => e.code === 'default') || envs.body[0]).id
const mkRule = async (argMatchType, argMatchValue, priority, enabled) => (await jget(
  `/api/projects/${projectId}/method-rules`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      className: 'com.gate.UserService', methodName: 'balance', argMatchType, argMatchValue,
      returnJson: `{"level":"${argMatchValue}"}`, priority, enabled, environmentId: envId, permanent: true
    })
  })).body
const ruleVip = await mkRule('CONTAINS', 'vip', 1, true)
const ruleFrozen = await mkRule('EQUALS', 'frozen', 5, false)
if (!ruleVip?.id || !ruleFrozen?.id) throw new Error('rule seeding failed')
console.log(`seeded project=${projectId} vip=${ruleVip.id} frozen=${ruleFrozen.id}`)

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
// 通过原生 setter 改 v-model 绑定的输入框并触发 input 事件（Vue 只认这条路径）。
const setInput = (selector, value, tag = 'input') => evaluate(`(() => {
  const el = document.querySelector(${JSON.stringify(selector)})
  if (!el) return 'missing'
  const proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype
  Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, ${JSON.stringify(value)})
  el.dispatchEvent(new Event('input', { bubbles: true }))
  return 'set'
})()`)
const clickByText = (selector, text) => evaluate(`(() => {
  const el = [...document.querySelectorAll(${JSON.stringify(selector)})].find((n) => n.textContent.trim().includes(${JSON.stringify(text)}))
  if (!el) return 'missing'
  el.click()
  return 'clicked'
})()`)

try {
  await send('Page.enable')
  await goto('/projects')
  await evaluate(`localStorage.setItem('mock.projectId', ${JSON.stringify(String(projectId))})`)
  await goto('/method-rules')
  await waitFor(`document.querySelectorAll('.md-item.method-item').length === 2`, 25000, 'two seeded rules render')
  ok('方法规则列表渲染出两条种子规则')

  // 两行同签名，靠「停用」徽标区分：点没有停用标记的那行（启用的 CONTAINS 规则）。
  const openVip = await evaluate(`(() => {
    const rows = [...document.querySelectorAll('.md-item.method-item')]
    const idx = rows.findIndex((r) => !r.textContent.includes('停用'))
    if (idx < 0) return 'missing'
    rows[idx].click()
    return 'clicked'
  })()`)
  if (openVip !== 'clicked') throw new Error('enabled rule row not found')
  await waitFor(`Boolean([...document.querySelectorAll('.method-status-actions button')].some((b) => b.textContent.includes('更多')))`,
    15000, 'editor more-menu opens')
  ok('点开启用规则进入编辑器，「更多」菜单可用')

  const openEntry = await clickByText('.method-status-actions button', '更多')
  if (openEntry !== 'clicked') throw new Error('more button not clickable')
  await waitFor(`Boolean([...document.querySelectorAll('.el-dropdown-menu__item')].some((i) => i.textContent.includes('试推演')))`,
    10000, '试推演 item visible')
  ok('「更多」菜单出现「试推演」入口')
  await clickByText('.el-dropdown-menu__item', '试推演')
  await waitFor(`Boolean(document.querySelector('[data-testid="me-dialog"] .evaluate-form textarea'))`, 10000, 'dialog with prefill')
  ok('试推演弹窗打开，带参数输入区')

  const className = await evaluate(`document.querySelector('[data-testid="me-dialog"] .evaluate-form input').value`)
  className === 'com.gate.UserService' ? ok('类名按规则预填', className) : bad('类名预填', className)
  const args = await evaluate(`document.querySelector('[data-testid="me-dialog"] .evaluate-form textarea').value`)
  args === '["vip"]' ? ok('CONTAINS 规则预填包含期望值的示例参数', args) : bad('参数预填', args)
  const envText = await evaluate(`(() => {
    const f = [...document.querySelectorAll('[data-testid="me-dialog"] .evaluate-field')].find((n) => n.textContent.includes('环境'))
    return f ? f.textContent : ''
  })()`)
  envText.includes('default') ? ok('环境默认落在规则所属环境', envText.trim()) : bad('环境预填', envText)
  const note = await evaluate(`document.querySelector('[data-testid="me-dialog"] .evaluate-note')?.textContent || ''`)
  note.includes('不产生调用日志') ? ok('弹窗说明写清只推演、不落日志') : bad('弹窗说明缺失', note.trim())
  await shot('method-evaluate-prefill')

  const run = await clickByText('.el-dialog__footer button', '推演')
  if (run !== 'clicked') throw new Error('run button not found')
  await waitFor(`Boolean(document.querySelector('[data-testid="me-dialog"] .evaluate-row'))`, 15000, 'result row renders')
  const hitTitle = await evaluate(`document.querySelector('[data-testid="me-dialog"] .evaluate-row-title')?.textContent || ''`)
  hitTitle.includes('会命中') ? ok('命中答案标题说人话', hitTitle.trim()) : bad('命中标题', hitTitle.trim())
  const lines = await evaluate(`[...document.querySelectorAll('[data-testid="me-dialog"] .evaluate-line')].map((n) => n.textContent).join(' | ')`)
  lines.includes(`#${ruleVip.id}`) && lines.includes('vip') ? ok('答案行带命中规则 ID 与返回预览', lines.slice(0, 80)) : bad('答案行', lines.slice(0, 120))
  const matchedBadge = await evaluate(`document.querySelectorAll('[data-testid="me-dialog"] .evaluate-candidate.is-matched').length`)
  matchedBadge === 1 ? ok('候选里仅命中规则带「将命中」徽标', String(matchedBadge)) : bad('命中徽标数', String(matchedBadge))
  await shot('method-evaluate-hit')

  const setEmpty = await setInput('[data-testid="me-dialog"] .evaluate-form textarea', '[]', 'textarea')
  if (setEmpty !== 'set') throw new Error('args textarea not found')
  const rerun = await clickByText('.el-dialog__footer button', '再推演')
  if (rerun !== 'clicked') throw new Error('rerun button not found')
  await waitFor(`(document.querySelector('[data-testid="me-dialog"] .evaluate-row-title')?.textContent || '').includes('暂不命中')`,
    15000, 'miss answer renders')
  ok('改成空参数再推演，标题切到「暂不命中」')
  const missLines = await evaluate(`[...document.querySelectorAll('[data-testid="me-dialog"] .evaluate-line')].map((n) => n.textContent).join(' | ')`)
  missLines.includes('不会命中（NO_MATCH_NOW）') ? ok('未命中给出机器可查的原因码', missLines.slice(0, 90)) : bad('未命中原因行', missLines.slice(0, 140))
  const reasons = await evaluate(`[...document.querySelectorAll('[data-testid="me-dialog"] .evaluate-candidate-reason')].map((n) => n.textContent).join(' | ')`)
  reasons.includes('规则已停用') && reasons.includes('参数条件未满足') ? ok('两条候选分别说明停用与参数不符', reasons.slice(0, 100))
    : bad('候选原因', reasons.slice(0, 140))
  await shot('method-evaluate-miss')

  const logs = await jget(`/api/projects/${projectId}/logs?type=METHOD&environment=default&page=0&size=10`)
  logs.body.totalElements === 0 ? ok('UI 全链路跑完仍是零调用日志（入口只读）', `total=${logs.body.totalElements}`)
    : bad('推演写了日志', `total=${logs.body.totalElements}`)
} catch (error) {
  bad('异常中断', error.message)
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  ws.close()
  console.log(JSON.stringify({ passed: pass, failures: fail, checks }))
  console.log(`\nMETHOD-EVALUATE-UI RESULT PASS=${pass} FAIL=${fail}`)
}
process.exit(fail === 0 ? 0 : 1)
