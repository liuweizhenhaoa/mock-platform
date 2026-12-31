// 规则责任人 + 过期提醒（R31）的常备 CDP 门禁（配套 ui_frontend_expiry_reminder_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目与 5 条规则（已过期 / 3 小时后 / 5 天后 / 20 天后 / 永久）
// 由本脚本经 API 创建，前两条分别设置责任人 alice / bob；随后全程走浏览器：
// 规则页「规则分析」→「到期提醒」→ 默认 7 天列表（已过期 + 即将到期、责任人回退与分组）→
// 切 1 天 / 30 天 → 「打开规则」带责任人进编辑器 → 改责任人并保存 → 重新打开提醒看到新责任人。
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

const code = `EXPUI${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'expiry reminder ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code
const envOwner = env.owner || 'local'

const isoIn = (hours) => new Date(Date.now() + hours * 3600 * 1000).toISOString()
const createRule = async (payload) => {
  const res = await jget(`/api/projects/${projectId}/http-rules`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      environmentId: env.id, statusCode: 200, contentType: 'application/json',
      responseBody: '{"ok":true}', priority: 0, enabled: true, ...payload
    })
  })
  if (res.status !== 200 && res.status !== 201) throw new Error(`rule seed HTTP ${res.status}`)
  return res.body
}
const setOwner = async (ruleId, owner) => {
  const res = await jget(`/api/http-rules/${ruleId}/owner`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ owner })
  })
  if (res.status !== 200) throw new Error(`set owner HTTP ${res.status}`)
  return res.body
}

const expiredRule = await createRule({
  name: '已过期规则', path: '/expired', method: 'GET', expiresAt: isoIn(-2), permanent: false
})
const soonRule = await createRule({
  name: '三小时后过期', path: '/soon', method: 'GET', expiresAt: isoIn(3), permanent: false
})
const midRule = await createRule({
  name: '五天后过期', path: '/mid', method: 'GET', expiresAt: isoIn(120), permanent: false
})
const farRule = await createRule({
  name: '二十天后过期', path: '/far', method: 'GET', expiresAt: isoIn(480), permanent: false
})
const permanentRule = await createRule({
  name: '永久规则', path: '/permanent', method: 'GET', permanent: true
})
await setOwner(soonRule.id, 'alice')
await setOwner(farRule.id, 'bob')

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

const DIALOG = '到期提醒'
const dlgByTitle = `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(DIALOG)}))()`
const dlgExists = `Boolean(${dlgByTitle})`
const testText = (id) => `(() => { const el = (${dlgByTitle})?.querySelector('[data-testid="${id}"]'); return el ? el.innerText.replace(/\\s+/g, ' ').trim() : '' })()`
const testCount = (id) => `(() => { const d = ${dlgByTitle}; return d ? d.querySelectorAll('[data-testid="${id}"]').length : 0 })()`
const itemTexts = `(() => { const d = ${dlgByTitle}; if (!d) return []
  return [...d.querySelectorAll('[data-testid="expiry-item"]')].map((n) => n.innerText.replace(/\\s+/g, ' ').trim()) })()`
const groupTexts = `(() => { const d = ${dlgByTitle}; if (!d) return []
  return [...d.querySelectorAll('[data-testid="expiry-owner-group"]')].map((n) => n.innerText.replace(/\\s+/g, ' ').trim()) })()`
const closeDlg = `(() => {
  const d = ${dlgByTitle}; if (!d) return 'missing'
  const btn = [...d.querySelectorAll('.el-dialog__footer button')]
    .find((b) => (b.innerText || '').trim() === '关闭')
  if (!btn) return 'no-button'
  btn.click(); return 'clicked'
})()`

const openExpiryFromAnalyze = async () => {
  // 「规则分析」是 el-dropdown 默认 hover 触发：程序化 click 不会打开，必须派发指针进入事件
  await evaluate(`(() => {
    const b = [...document.querySelectorAll('button')]
      .find((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '规则分析')
    if (!b) return 'missing'
    b.dispatchEvent(new PointerEvent('pointerover', { bubbles: true }))
    b.dispatchEvent(new MouseEvent('mouseenter', { bubbles: true }))
    b.focus()
    return 'hovered'
  })()`)
  await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')].some((n) =>
    n.getClientRects().length > 0 && (n.innerText || '').includes('到期提醒'))`, 10000, 'analyze dropdown shows 到期提醒')
  const clicked = await evaluate(`(() => {
    const item = [...document.querySelectorAll('.el-dropdown-menu__item')]
      .filter((n) => n.getClientRects().length > 0)
      .find((n) => (n.innerText || '').includes('到期提醒'))
    if (!item) return 'missing'
    item.click(); return 'clicked'
  })()`)
  if (clicked !== 'clicked') throw new Error(`click 到期提醒: ${clicked}`)
}
const switchWindow = async (windowDays, label) => {
  const clicked = await evaluate(`(() => {
    const d = ${dlgByTitle}; if (!d) return 'missing'
    const btn = [...d.querySelectorAll('.expiry-toolbar .el-radio-button')]
      .find((b) => (b.innerText || '').includes(${JSON.stringify(label)}))
    if (!btn) return 'no-button'
    btn.click(); return 'clicked'
  })()`)
  if (clicked !== 'clicked') throw new Error(`switch window ${windowDays}: ${clicked}`)
  await waitFor(`(${testText('expiry-summary')}).includes('窗口 ${windowDays} 天')`, 10000, `window ${windowDays} loaded`)
}

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/http-rules`)
  await waitFor(`[...document.querySelectorAll('button')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '规则分析')`,
  25000, 'rules page header rendered')

  // 1) 打开到期提醒：默认 7 天 → 已过期 + 3 小时 + 5 天，按到期时间升序
  await openExpiryFromAnalyze()
  await waitFor(`${dlgExists} && (${testText('expiry-summary')}).includes('窗口 7 天')`, 15000, 'expiry dialog loaded')
  await waitFor(`${testCount('expiry-item')} === 3`, 15000, '7-day window has 3 items')
  const summary = await evaluate(testText('expiry-summary'))
  check(summary.includes(`环境 ${envCode}`), '汇总显示当前环境', summary)
  check(summary.includes('共 3 条') && summary.includes('已过期 1') && summary.includes('即将到期 2'),
    '汇总显示共 3 条（已过期 1 · 即将到期 2）', summary)
  check(!summary.includes('未指定责任人'), '没有未指定责任人时汇总不出现该提示', summary)
  let items = await evaluate(itemTexts)
  check(items.length === 3, '待处理规则列表 3 条')
  check(items[0].includes(`#${expiredRule.id}`) && items[0].includes('已过期规则') && items[0].includes('已过期'),
    '第一条为已过期规则并标注「已过期」', items[0])
  check(/已过期 (\d+ 分钟|\d+ 小时|\d+ 天(.+)?)/.test(items[0]), '已过期规则显示已过期时长', items[0])
  check(items[0].includes(`${envOwner}（环境责任人）`), '未填责任人回退到环境责任人', items[0])
  check(items[1].includes(`#${soonRule.id}`) && items[1].includes('三小时后过期') && items[1].includes('即将到期'),
    '第二条为 3 小时后过期并标注「即将到期」', items[1])
  check(/剩 (\d+ 分钟|\d+ 小时|\d+ 天)/.test(items[1]), '即将到期规则显示剩余时间', items[1])
  check(items[1].includes('alice（规则责任人）'), '规则责任人 alice 优先展示', items[1])
  check(items[2].includes(`#${midRule.id}`) && items[2].includes('五天后过期') && items[2].includes('环境责任人'),
    '第三条 5 天后过期且回退环境责任人', items[2])
  check(items.every((text) => !text.includes('二十天后过期') && !text.includes('永久规则') && !text.includes('bob')),
    '7 天窗口不包含 20 天后与永久规则')
  const groups = await evaluate(groupTexts)
  check(groups.length === 2, '按责任人分组 2 组')
  check(groups[0].includes(envOwner) && groups[0].includes('环境责任人') && groups[0].includes('2 条'),
    '环境责任人组 2 条排前', groups[0])
  check(groups[1].includes('alice') && groups[1].includes('规则责任人') && groups[1].includes('1 条'),
    '规则责任人 alice 组 1 条', groups[1])
  await shot('01-expiry-7d')

  // 2) 窗口切到 1 天：只剩已过期 + 3 小时
  await switchWindow(1, '1 天内')
  await waitFor(`${testCount('expiry-item')} === 2`, 10000, '1-day window has 2 items')
  items = await evaluate(itemTexts)
  check(items.length === 2 && items[0].includes('已过期规则') && items[1].includes('三小时后过期'),
    '1 天窗口只剩已过期与 3 小时后规则')
  check((await evaluate(testText('expiry-summary'))).includes('共 2 条'), '1 天窗口汇总共 2 条')
  await shot('02-expiry-1d')

  // 3) 窗口切到 30 天：纳入 20 天后规则与 bob 分组
  await switchWindow(30, '30 天内')
  await waitFor(`${testCount('expiry-item')} === 4`, 10000, '30-day window has 4 items')
  items = await evaluate(itemTexts)
  const last = items[items.length - 1]
  check(last.includes('二十天后过期') && last.includes('bob（规则责任人）'),
    '30 天窗口纳入 20 天后规则与 bob', last)
  check(!items.some((text) => text.includes('永久规则')), '永久规则始终不提醒')
  const groups30 = await evaluate(groupTexts)
  check(groups30.length === 3, '30 天窗口按责任人分 3 组', groups30.join(' | '))
  await shot('03-expiry-30d')

  // 4) 点「打开规则」：弹窗关闭，编辑器打开并带出责任人 alice
  const opened = await evaluate(`(() => {
    const d = ${dlgByTitle}; if (!d) return 'missing'
    const row = [...d.querySelectorAll('[data-testid="expiry-item"]')]
      .find((n) => (n.innerText || '').includes('三小时后过期'))
    if (!row) return 'no-row'
    const btn = row.querySelector('[data-testid="expiry-open-rule"]')
    if (!btn) return 'no-button'
    btn.click(); return 'clicked'
  })()`)
  check(opened === 'clicked', '点击到期规则的「打开规则」')
  await waitFor(`!(${dlgExists})`, 10000, 'expiry dialog closed after open-rule')
  await waitFor(`(() => { const el = document.querySelector('[data-testid="rule-owner-input"]');
    return Boolean(el) && el.getClientRects().length > 0 })()`, 15000, 'editor owner input rendered')
  check(await evaluate(`document.querySelector('[data-testid="rule-owner-input"]').value`) === 'alice',
    '编辑器责任人输入框带出 alice')
  check((await evaluate(`document.body.innerText.includes('三小时后过期')`)), '编辑器打开的是所点规则')
  await shot('04-editor-owner')

  // 5) 改责任人为 carol 并保存：规则保存后责任人同步写入
  await evaluate(`(() => {
    const el = document.querySelector('[data-testid="rule-owner-input"]')
    const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype
    Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, 'carol')
    el.dispatchEvent(new Event('input', { bubbles: true }))
    return 'set'
  })()`)
  await waitFor(`document.querySelector('[data-testid="save-and-run"]') &&
    !document.querySelector('[data-testid="save-and-run"]').disabled`, 8000, 'save button enabled')
  check(await evaluate(`(() => { const b = document.querySelector('[data-testid="save-and-run"]')
    if (!b) return 'missing'; b.click(); return 'clicked' })()`) === 'clicked', '点击保存并试跑')
  let ownerSaved = false
  const deadline = Date.now() + 20000
  while (Date.now() < deadline) {
    const list = await jget(`/api/projects/${projectId}/http-rules?environment=${encodeURIComponent(envCode)}`)
    const rule = (list.body || []).find((item) => item.id === soonRule.id)
    if (rule && rule.owner === 'carol') { ownerSaved = true; break }
    await new Promise((r) => setTimeout(r, 300))
  }
  check(ownerSaved, '保存后接口里规则责任人已改为 carol')
  await shot('05-editor-owner-saved')

  // 6) 重新打开到期提醒：分组与条目显示新责任人 carol
  await openExpiryFromAnalyze()
  await waitFor(`${dlgExists} && ${testCount('expiry-item')} === 3`, 15000, 'expiry dialog reopened')
  items = await evaluate(itemTexts)
  check(items[1].includes('carol（规则责任人）'), '重新打开后 3 小时后过期规则显示 carol', items[1])
  check(!(await evaluate(itemTexts))[1].includes('alice'), '旧责任人 alice 不再出现')
  const groupsAfter = await evaluate(groupTexts)
  check(groupsAfter.some((text) => text.includes('carol') && text.includes('规则责任人')),
    '分组里出现 carol 规则责任人组', groupsAfter.join(' | '))
  await shot('06-expiry-owner-updated')
  check(await evaluate(closeDlg) === 'clicked', '关闭到期提醒弹窗')
  await waitFor(`!(${dlgExists})`, 8000, 'expiry dialog closed')
} catch (error) {
  bad('CDP 流程异常', String(error?.message || error).slice(0, 260))
  try { await shot('99-crash') } catch { /* 截图失败不掩盖首因 */ }
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  console.log(`\n[ui-expiry] PASS=${pass} FAIL=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
