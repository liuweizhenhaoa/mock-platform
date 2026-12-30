// 场景切换页的常备 CDP 门禁（配套 ui_frontend_scenarios_smoke.sh，backlog #2 / R21+R22+R23）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目由本脚本经 API 种入「兜底 + 两个接口各一个可切换 Case」，
// 全程只走浏览器完成：新建场景（接口勾选 + 每接口一个 Case + 场景变量 + R23 响应字段抽取）、
// 必填校验、启用后横幅与成员芯片、无头请求真实按场景应答且变量/抽取值渲染进 Body 并带回显头
// （经 UI_BASE 复核）、显式头优先、停用回落、编辑回填（成员/变量/抽取行）、删除清空引用，
// 以及生产环境「启用」按钮禁用。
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

// ---- API 种子（与被测 UI 同一隔离后端） ----
const code = `SCU${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'scenarios ui gate', description: 'throwaway' })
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
const fallbackRule = await mkRule('ui-fallback', '/api/sc', null, 0, '{"tier":"base"}')
// R23：/api/sc 是「来源步」（响应里带可抽取字段），/api/pay 是「消费步」（渲染抽取变量）
const fastRule = await mkRule('ui-fast', '/api/sc', 'fast', 10,
  '{"tier":"fast","oid":"{{var.orderId}}","data":{"orderNo":"EX-9527"}}')
const quickRule = await mkRule('ui-quick', '/api/pay', 'quick', 10, '{"pay":"quick","from":"{{var.orderNo}}"}')
if (!fallbackRule?.id || !fastRule?.id || !quickRule?.id) throw new Error('rule seeding failed')

const mockHit = async (hitEnv, path, caseHeader) => {
  const headers = { 'X-Mock-Env': hitEnv }
  if (caseHeader) headers['X-Mock-Case'] = caseHeader
  const res = await fetch(`${base}/mock/${code}${path}`, { headers })
  return { status: res.status, text: await res.text() }
}
const baseline = await mockHit(envCode, '/api/sc')
if (!baseline.text.includes('"base"')) throw new Error(`runtime seeding mismatch: ${baseline.text.slice(0, 120)}`)
ok('端点基线：无头请求命中兜底 base', `rule=${fastRule.id}/${quickRule.id}`)
console.log(`seeded project=${projectId} env=${envCode} fast=${fastRule.id} quick=${quickRule.id}`)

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

// 弹窗按标题定位且必须已绘制；页面上的普通按钮/文案定位统一走可见性过滤。
const dlgByTitle = (title) => `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(title)}))()`
const pageText = `(() => document.querySelector('.page')?.innerText.replace(/\\s+/g, ' ') || '')()`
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
  const input = node.matches('.el-checkbox,.el-radio') ? node.querySelector('input') : node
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

  // 1) 左导航出现「场景切换」，scoped 直达路由可进
  const menuHas = await evaluate(`(() => [...document.querySelectorAll('aside, .el-menu, nav, .menu')]
    .map((n) => n.innerText || '').join(' ').includes('场景切换'))()`)
  check(menuHas, '左导航出现「场景切换」入口')
  await goto(`/p/${code}/e/${envCode}/scenarios`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('场景切换')`,
    15000, 'scenarios page title')
  const scopedPath = await evaluate('location.pathname')
  check(scopedPath === `/p/${code}/e/${envCode}/scenarios`, 'scoped URL 与项目环境一致', scopedPath)
  await shot('01-scenarios-empty')

  // 2) 空态与提示语义
  const emptyShown = await evaluate(`(() => {
    const e = [...document.querySelectorAll('.pt-empty-title')].find((n) => n.getClientRects().length > 0)
    return e ? e.textContent.trim() : ''
  })()`)
  check(emptyShown.includes('当前环境还没有场景'), '无场景时展示空态引导', emptyShown)
  const tipText = await evaluate(pageText)
  check(tipText.includes('没带') && tipText.includes('X-Mock-Case'), '页内说明讲清「显式头优先」口径')

  // 3) 新建场景：接口勾选 + 每接口一个 Case
  check(await evaluate(clickInDlg('', 'x')) === 'missing-dialog', '初始无遗留弹窗')
  check(await evaluate(clickWhere('button', '新建场景')) === 'clicked', '点击「新建场景」')
  await waitFor(`!!${dlgByTitle('新建场景')}`, 10000, 'create dialog open')
  const CREATE = '新建场景'
  const dlgText0 = await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(dlgText0.includes('/api/sc') && dlgText0.includes('/api/pay'), '编辑器列出两个有 Case 的接口')
  check(!dlgText0.includes('ui-fallback'), '纯兜底接口不进入场景候选', dlgText0.slice(0, 160))

  // 空名先拦一次，验证必填
  await evaluate(clickInDlg(CREATE, '创建场景'))
  await new Promise((r) => setTimeout(r, 400))
  const nameError = await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; return d ? d.innerText : '' })()`)
  check(nameError.includes('请填写场景名称'), '空名提交被前端拦截')

  await evaluate(setInputValue(`(${dlgByTitle(CREATE)})?.querySelector('input.el__inner, .el-input__inner')`, '登录成功→下单→支付失败'))
  await evaluate(clickInDlg(CREATE, '/api/sc'))
  await new Promise((r) => setTimeout(r, 300))
  await evaluate(clickInDlg(CREATE, '/api/pay'))
  await new Promise((r) => setTimeout(r, 300))
  const dlgAfterPick = await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(dlgAfterPick.includes('已选 2 个接口'), '勾选两个接口后计数正确', dlgAfterPick.slice(0, 120))
  check(dlgAfterPick.includes('fast') && dlgAfterPick.includes('quick'), '默认选中各接口首个可切换 Case', dlgAfterPick.slice(0, 160))

  // 变量区（R22）：编辑器有「变量」区与占位符提示，能添加一行 orderId=O-777
  check(dlgAfterPick.includes('变量') && dlgAfterPick.includes('{{var.'), '编辑器含变量区与占位符提示', dlgAfterPick.slice(0, 200))
  check(await evaluate(clickInDlg(CREATE, '添加变量')) === 'clicked', '点击「添加变量」')
  await new Promise((r) => setTimeout(r, 300))
  check(await evaluate(setInputValue(`(${dlgByTitle(CREATE)})?.querySelector('.var-row .el-input__inner')`, 'orderId')) === 'set',
    '填写变量名 orderId')
  check(await evaluate(setInputValue(`(${dlgByTitle(CREATE)})?.querySelectorAll('.var-row .el-input__inner')[1]`, 'O-777')) === 'set',
    '填写变量值 O-777')

  // 抽取区（R23）：给「来源步」/api/sc（fastRule）配一条 orderNo ← data.orderNo。
  // 勾选行的 DOM 顺序是分组排序（/api/pay 在前），不能靠「第一个按钮」定位，改按 ruleId 找行。
  const dlgHas = await evaluate(`(() => { const d = ${dlgByTitle(CREATE)}; return d ? d.innerText : '' })()`)
  check(dlgHas.includes('响应字段抽取'), '勾选的成员出现「响应字段抽取」入口')
  const addOnSc = `(() => {
    const d = ${dlgByTitle(CREATE)}; if (!d) return 'missing-dialog'
    const row = [...d.querySelectorAll('.pick-row')].find((r) => r.innerText.includes('/api/sc'))
    const btn = row && [...row.querySelectorAll('button')].find((b) => (b.innerText || '').includes('响应字段抽取'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`
  check(await evaluate(addOnSc) === 'clicked', '在 /api/sc 成员上点「响应字段抽取」加行')
  await new Promise((r) => setTimeout(r, 300))
  const scExtractInput = (idx) => `(() => {
    const d = ${dlgByTitle(CREATE)}; if (!d) return null
    const row = [...d.querySelectorAll('.pick-row')].find((r) => r.innerText.includes('/api/sc'))
    return row ? row.querySelectorAll('.extract-row .el-input__inner')[${idx}] : null
  })()`
  check(await evaluate(setInputValue(scExtractInput(0), 'orderNo')) === 'set', '填写抽取目标变量 orderNo')
  check(await evaluate(setInputValue(scExtractInput(1), 'data.orderNo')) === 'set', '填写抽取路径 data.orderNo')
  await shot('02-scenarios-editor')

  await evaluate(clickInDlg(CREATE, '创建场景'))
  await waitFor(`!${dlgByTitle(CREATE)}`, 12000, 'create dialog close')
  const listText = await evaluate(pageText)
  check(listText.includes('登录成功→下单→支付失败'), '场景卡片出现在列表')
  check(!listText.includes('生效中'), '新建场景默认未生效')
  check(listText.includes('变量 1 个'), '卡片标注变量数', listText.slice(0, 200))
  check(listText.includes('抽取 1 个字段'), '卡片标注抽取字段数（R23）', listText.slice(0, 240))

  // 4) 启用 → 横幅 + 芯片 + 真实按场景应答
  check(await evaluate(clickWhere('.scenario-card button', '启用')) === 'clicked', '点击「启用」')
  try {
    await waitFor(`!!document.querySelector('.active-banner')`, 12000, 'active banner')
  } catch (error) {
    const toasts = await evaluate(`[...document.querySelectorAll('.el-message')].map((n) => n.innerText).join(' | ')`)
    bad('启用后出现生效横幅', `toasts: ${toasts || '(none)'}; ${String(error.message).slice(0, 80)}`)
    throw error
  }
  const bannerText = await evaluate(`(() => { const b = document.querySelector('.active-banner'); return b ? b.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(bannerText.includes('当前生效') && bannerText.includes('登录成功→下单→支付失败'), '横幅标注当前生效场景')
  check(bannerText.includes('/api/sc') && bannerText.includes('fast'), '横幅芯片展示接口→Case')
  check(bannerText.includes('变量 1 个'), '横幅标注变量数', bannerText.slice(0, 200))
  check(bannerText.includes('抽取 1 个字段'), '横幅标注抽取字段数（R23）', bannerText.slice(0, 240))
  const hitActive = await mockHit(envCode, '/api/sc')
  check(hitActive.text.includes('"fast"'), '无头请求真实按场景 Case 应答（API 复核）', hitActive.text.slice(0, 60))
  check(hitActive.text.includes('"oid":"O-777"'), '场景变量渲染进命中响应 Body（UI 创建的场景）', hitActive.text.slice(0, 80))
  const echoRes = await fetch(`${base}/mock/${code}/api/sc`, { headers: { 'X-Mock-Env': envCode } })
  const echoVars = echoRes.headers.get('X-Mock-Scenario-Vars') || ''
  const echoActive = echoRes.headers.get('X-Mock-Scenario-Active') || ''
  const echoExtract = echoRes.headers.get('X-Mock-Scenario-Extract') || ''
  await echoRes.text().catch(() => {})
  check(/^\d+$/.test(echoActive), '命中回显 X-Mock-Scenario-Active 为场景 id', echoActive)
  check(echoVars === 'orderId,orderNo', '命中回显并入抽取变量名（R23）', echoVars)
  check(echoExtract === 'orderNo=ok', '来源步回显 X-Mock-Scenario-Extract（R23）', echoExtract)
  const hitPay = await mockHit(envCode, '/api/pay')
  check(hitPay.text.includes('"from":"EX-9527"'), '后续步渲染前一步的抽取值（R23 主路径）', hitPay.text.slice(0, 90))
  const hitExplicit = await mockHit(envCode, '/api/sc', 'not-a-scenario-case')
  check(hitExplicit.text.includes('"base"'), '显式未知 Case 头照旧回落（未被场景劫持）')
  await shot('03-scenarios-active')

  // 5) 编辑回填（成员仍在）+ 保存
  check(await evaluate(clickWhere('.scenario-card button', '编辑')) === 'clicked', '点击「编辑」')
  await waitFor(`!!${dlgByTitle('编辑场景')}`, 10000, 'edit dialog')
  const editText = await evaluate(`(() => { const d = ${dlgByTitle('编辑场景')}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(editText.includes('已选 2 个接口') && !editText.includes('已失效'), '编辑回填仍有效的成员且不报失效')
  const varNameBackfill = await evaluate(`(() => { const d = ${dlgByTitle('编辑场景')}; const el = d?.querySelector('.var-row .el-input__inner'); return el ? el.value : '' })()`)
  check(varNameBackfill === 'orderId', '编辑回填带回变量行（名称可见可改）', varNameBackfill)
  const extractBackfill = await evaluate(`(() => { const d = ${dlgByTitle('编辑场景')}; const els = [...(d?.querySelectorAll('.extract-row .el-input__inner') || [])]; return els.map((e) => e.value).join('|') })()`)
  check(extractBackfill === 'orderNo|data.orderNo', '编辑回填带回抽取行（R23）', extractBackfill)
  await evaluate(clickInDlg('编辑场景', '保存修改'))
  await waitFor(`!${dlgByTitle('编辑场景')}`, 12000, 'edit dialog close')
  ok('编辑保存成功（未激活态也能改）')

  // 6) 停用 → 回落兜底
  check(await evaluate(clickWhere('.active-banner button', '停用场景')) === 'clicked', '点击「停用场景」')
  await waitFor(`!document.querySelector('.active-banner')`, 12000, 'banner gone')
  const hitStopped = await mockHit(envCode, '/api/sc')
  check(hitStopped.text.includes('"base"'), '停用后无头请求回到兜底')

  // 7) 成员规则被停用 → 卡片/横幅给出失效标记（列表 enabled=false 的芯片措辞）
  const off = await jget(`/api/http-rules/${fastRule.id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      name: 'ui-fast', path: '/api/sc', method: 'GET', statusCode: 200, contentType: 'application/json',
      responseBody: '{"tier":"fast"}', matchHeaders: { 'X-Mock-Case': 'fast' },
      priority: 10, enabled: false, environmentId: env.id, permanent: true
    })
  })
  check(off.status === 200, 'API 停用成员规则', String(off.status))
  await evaluate(clickWhere('.scenario-card button', '启用'))
  await waitFor(`!!document.querySelector('.active-banner')`, 12000, 're-activate banner')
  const warnText = await evaluate(`(() => { const b = document.querySelector('.active-banner'); return b ? b.innerText.replace(/\\s+/g, ' ') : '' })()`)
  check(warnText.includes('已停用'), '成员失效在横幅上可见（注入自然跳过）')
  const hitFallbackWhileMemberOff = await mockHit(envCode, '/api/sc')
  check(hitFallbackWhileMemberOff.text.includes('"base"'), '成员停用期间命中兜底而非 404')

  // 8) 删除场景（含生效中引用的清理）
  await evaluate(clickWhere('.scenario-card button', '删除'))
  await waitFor(`(() => { const m = [...document.querySelectorAll('.el-message-box')].find((n) => n.getClientRects().length > 0); return !!m })()`,
    10000, 'confirm box')
  await evaluate(`(() => {
    const m = [...document.querySelectorAll('.el-message-box')].find((n) => n.getClientRects().length > 0)
    if (!m) return 'missing'
    const btn = [...m.querySelectorAll('button')].find((b) => (b.innerText || '').includes('删除'))
    if (!btn) return 'missing-btn'
    btn.click(); return 'clicked'
  })()`)
  await waitFor(`!document.querySelector('.active-banner')`, 12000, 'banner cleared after delete')
  const afterDelete = await evaluate(pageText)
  check(afterDelete.includes('当前环境还没有场景'), '删除后回到空态且生效引用被清理')
  const hitAfterDelete = await mockHit(envCode, '/api/sc')
  check(hitAfterDelete.text.includes('"base"'), '删除场景后运行时不受损')
  await shot('04-scenarios-after-delete')

  // 9) 生产环境：启用按钮禁用
  const prodEnv = await jget(`/api/projects/${projectId}/environments`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code: 'prod', name: 'prod env', production: true })
  })
  if (prodEnv.status === 200 || prodEnv.status === 201) {
    await goto(`/p/${code}/e/prod/scenarios`)
    await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('场景切换')`,
      15000, 'prod scenarios page')
    const prodText = await evaluate(pageText)
    check(prodText.includes('生产环境不允许启用场景'), '生产页给出禁用说明')
  } else {
    bad('生产页给出禁用说明', `prod env create HTTP ${prodEnv.status}`)
  }
} catch (error) {
  bad(`CDP 流程异常`, String(error?.message || error).slice(0, 240))
  try { await shot('99-crash') } catch { /* 截图失败不掩盖首因 */ }
} finally {
  // 收尾删除临时项目（连带场景与环境）
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  console.log(`\n[ui-scenarios] PASS=${pass} FAIL=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
function check(cond, label, detail = '') {
  if (cond) ok(label, detail); else bad(label, detail)
}
