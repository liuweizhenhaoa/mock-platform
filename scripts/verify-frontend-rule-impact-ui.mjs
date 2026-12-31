// 规则影响范围（R30）的常备 CDP 门禁（配套 ui_frontend_rule_impact_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目与 5 条 /pay 规则（Case / 兜底 / 低优先级 / 停用高优先级 / 独立接口）
// 由本脚本经 API 创建，并造出一个引用 Case 规则的生效场景与真实命中；随后全程走浏览器：
// 行菜单「影响范围」→ 高影响规则（场景引用 + 命中 + 接管规则）→ 切换统计窗口 → 低优先级规则（无接管）→
// 停用规则（无流量影响）→ 独立接口（无同接口规则）→ 编辑器「更多」入口。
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

const code = `IMPUI${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'rule impact ui gate', description: 'throwaway' })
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
const json = { statusCode: 200, contentType: 'application/json' }

const caseRule = await createRule({
  ...json, name: '支付失败 Case', path: '/pay', method: 'GET',
  matchHeaders: { 'X-Mock-Case': 'declined' }, responseBody: '{"ok":false,"from":"case"}', priority: 10
})
const fallback = await createRule({
  ...json, name: '支付兜底', path: '/pay', method: 'GET',
  responseBody: '{"ok":true,"from":"fallback"}', priority: 5
})
const lowRule = await createRule({
  ...json, name: '低优先级兜底', path: '/pay', method: 'GET',
  responseBody: '{"ok":true,"from":"low"}', priority: 1
})
const disabledHigh = await createRule({
  ...json, name: '停用的高优先级', path: '/pay', method: 'GET',
  responseBody: '{"ok":true,"from":"disabled"}', priority: 20, enabled: false
})
const otherRule = await createRule({
  ...json, name: '别的接口', path: '/other', method: 'GET',
  responseBody: '{"ok":true}', priority: 5
})

// 场景未激活前先命中一次兜底，再建场景引用 Case 规则并激活、命中两次。
const hitOnce = async (expectRuleId) => {
  const res = await fetch(`${base}/mock/${code}/pay`, { headers: { 'X-Mock-Env': envCode } })
  const ruleId = res.headers.get('X-Mock-Rule-Id')
  if (String(ruleId) !== String(expectRuleId)) {
    throw new Error(`mock hit routed to rule ${ruleId}, expected ${expectRuleId} (HTTP ${res.status})`)
  }
}
await hitOnce(fallback.id)
const scenarioRes = await jget(`/api/projects/${projectId}/scenarios`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    environmentId: env.id, name: '支付失败', description: 'UI 影响范围门禁用',
    items: [{ ruleId: caseRule.id }]
  })
})
if (scenarioRes.status !== 200 && scenarioRes.status !== 201) {
  throw new Error(`scenario seed HTTP ${scenarioRes.status}`)
}
const activateRes = await jget(`/api/projects/${projectId}/scenarios/active?environment=${encodeURIComponent(envCode)}`, {
  method: 'PUT', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ scenarioId: scenarioRes.body.id })
})
if (activateRes.status !== 200) throw new Error(`scenario activate HTTP ${activateRes.status}`)
await hitOnce(caseRule.id)
await hitOnce(caseRule.id)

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

const DIALOG = '影响范围'
const dlgByTitle = `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(DIALOG)}))()`
const dlgExists = `Boolean(${dlgByTitle})`
const dlgText = `(() => { const d = ${dlgByTitle}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
const testText = (id) => `(() => { const el = (${dlgByTitle})?.querySelector('[data-testid="${id}"]'); return el ? el.innerText.replace(/\\s+/g, ' ').trim() : '' })()`
const testCount = (id) => `(() => { const d = ${dlgByTitle}; return d ? d.querySelectorAll('[data-testid="${id}"]').length : 0 })()`
const clickExprRefresh = `(() => {
  const d = ${dlgByTitle}; if (!d) return 'missing'
  const btn = d.querySelector('[data-testid="impact-refresh"]')
  if (!btn) return 'no-button'
  btn.click(); return 'clicked'
})()`
const closeDlg = `(() => {
  const d = ${dlgByTitle}; if (!d) return 'missing'
  const btn = [...d.querySelectorAll('.el-dialog__footer button')]
    .find((b) => (b.innerText || '').trim() === '关闭')
  if (!btn) return 'no-button'
  btn.click(); return 'clicked'
})()`

const waitResult = `Boolean((${dlgByTitle})?.querySelector('[data-testid="impact-result"]'))`
const openRowMenu = (ruleName) => `(() => {
  const row = [...document.querySelectorAll('.rule-item')]
    .find((n) => (n.innerText || '').includes(${JSON.stringify(ruleName)}))
  if (!row) return 'no-row'
  const btn = row.querySelector('.row-more-btn')
  if (!btn) return 'no-button'
  btn.click(); return 'clicked'
})()`
const clickMenuImpact = `(() => {
  const item = [...document.querySelectorAll('.el-dropdown-menu__item')]
    .filter((n) => n.getClientRects().length > 0)
    .find((n) => (n.innerText || '').includes('影响范围'))
  if (!item) return 'missing'
  item.click(); return 'clicked'
})()`

const openImpactFor = async (ruleName) => {
  const opened = await evaluate(openRowMenu(ruleName))
  if (opened !== 'clicked') throw new Error(`open row menu (${ruleName}): ${opened}`)
  await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')].some((n) =>
    n.getClientRects().length > 0 && (n.innerText || '').includes('影响范围'))`, 8000, 'row menu impact item')
  const clicked = await evaluate(clickMenuImpact)
  if (clicked !== 'clicked') throw new Error(`click impact item: ${clicked}`)
  await waitFor(`${dlgExists} && ${waitResult}`, 15000, 'impact dialog result')
}
const closeImpact = async () => {
  const closed = await evaluate(closeDlg)
  if (closed !== 'clicked') throw new Error(`close impact dialog: ${closed}`)
  await waitFor(`!(${dlgExists})`, 8000, 'impact dialog closed')
}

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/http-rules`)

  // 0) 默认「按接口」视图：点开 /pay 接口 → Case 行「影响范围」入口直达同一弹窗
  await waitFor(`[...document.querySelectorAll('[data-testid="ecw-card"]')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').includes('/pay'))`,
  25000, 'endpoint cards rendered')
  const pickedPay = await evaluate(`(() => {
    const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
      .find((n) => (n.innerText || '').includes('/pay'))
    if (!card) return 'missing'
    card.click(); return 'clicked'
  })()`)
  check(pickedPay === 'clicked', '按接口视图点击 /pay 接口卡片')
  await waitFor(`[...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').includes('#${caseRule.id} ·'))`,
  15000, 'pay case rows rendered')
  const caseImpactBtn = await evaluate(`(() => {
    const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
      .find((n) => (n.innerText || '').includes('#${caseRule.id} ·'))
    if (!row) return 'no-row'
    const btn = row.querySelector('[data-testid="ecw-case-impact"]')
    if (!btn) return 'no-button'
    btn.click(); return 'clicked'
  })()`)
  check(caseImpactBtn === 'clicked', 'Case 行「影响范围」按钮存在且可点击')
  await waitFor(`${dlgExists} && ${waitResult}`, 15000, 'impact dialog from workbench case row')
  check((await evaluate(testText('impact-risk'))) === '影响较高', '按接口工作台入口打开同一影响范围结果',
    await evaluate(testText('impact-summary')).then((t) => t.slice(0, 80)))
  await shot('00-impact-from-workbench')
  await closeImpact()

  // 切到「按规则」视图做后续入口与口径校验
  const switchedView = await evaluate(`(() => {
    const btn = [...document.querySelectorAll('[data-testid="rules-view-switch"] .el-radio-button')]
      .find((n) => (n.innerText || '').includes('按规则'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`)
  check(switchedView === 'clicked', '切换到「按规则」视图')
  await waitFor(`[...document.querySelectorAll('.rule-item')].some((n) => (n.innerText || '').includes('支付失败 Case'))`,
    25000, 'rules rendered')

  // 1) 行菜单入口：当前生效场景引用的 Case 规则 → 影响较高
  const menuHasImpact = await evaluate(`(() => {
    const row = [...document.querySelectorAll('.rule-item')]
      .find((n) => (n.innerText || '').includes('支付失败 Case'))
    const btn = row?.querySelector('.row-more-btn'); if (!btn) return false
    btn.click()
    return new Promise((resolve) => setTimeout(() => {
      const found = [...document.querySelectorAll('.el-dropdown-menu__item')]
        .some((n) => n.getClientRects().length > 0 && (n.innerText || '').includes('谁在依赖这条规则'))
      resolve(found)
    }, 300))
  })()`)
  check(menuHasImpact === true, '行菜单「影响范围」带副标题「谁在依赖这条规则、停用后谁接管」')
  const clicked = await evaluate(clickMenuImpact)
  check(clicked === 'clicked', '点击行菜单「影响范围」')
  await waitFor(`${dlgExists} && ${waitResult}`, 15000, 'impact dialog HIGH')
  check((await evaluate(testText('impact-risk'))) === '影响较高', '生效且被场景引用 + 有命中 → 风险徽标「影响较高」',
    await evaluate(testText('impact-risk')))
  check((await evaluate(testText('impact-state'))) === '当前生效', '规则状态显示「当前生效」')
  check((await evaluate(testText('impact-rule'))).includes(`#${caseRule.id} GET /pay`), '标题回显规则 ID 与方法/路径',
    await evaluate(testText('impact-rule')))
  const highSummary = await evaluate(testText('impact-summary'))
  check(highSummary.includes('当前生效场景「支付失败」正在引用') && highSummary.includes('近 24 小时命中 2 次'),
    '结论说明场景引用与 24h 命中次数', highSummary.slice(0, 120))
  check(highSummary.includes(`#${fallback.id}「支付兜底」`) && highSummary.includes('接管'),
    '结论点明停用后的接管规则', highSummary.slice(-80))
  const hits = await evaluate(testText('impact-hits'))
  check(hits.includes('近 24 小时命中 2 次') && hits.includes('最近命中'), '流量区显示命中次数与最近命中时间', hits)
  const nextText = await evaluate(testText('impact-next-active'))
  check(nextText.includes(`#${fallback.id}「支付兜底」接管`), '接管说明点名兜底规则', nextText)
  const warnText = await evaluate(testText('impact-warnings'))
  check(warnText.includes('需要留意') && warnText.includes('后续规则接管'), '提示区含规则接管说明', warnText.slice(0, 100))
  check(warnText.includes('当前生效场景「支付失败」引用了这条规则') && warnText.includes('回落到兜底 Case'),
    '提示区说明生效场景依赖与停用后果', warnText.slice(60, 200))
  check((await evaluate(testCount('impact-scenario-item'))) === 1, '场景引用列出 1 个场景')
  check((await evaluate(testText('impact-scenarios'))).includes('当前生效'), '场景引用标注「当前生效」')
  check((await evaluate(testCount('impact-competitor-item'))) === 3, '同接口其他规则列出 3 条')
  const compText = await evaluate(testText('impact-competitors'))
  check(compText.includes('已停用') && compText.includes('停用后接管') && compText.includes('排在后面'),
    '竞争规则标注「已停用 / 停用后接管 / 排在后面」', compText.slice(0, 140))
  check(compText.includes(`#${fallback.id}`) && compText.includes(`#${lowRule.id}`) && compText.includes(`#${disabledHigh.id}`),
    '竞争规则按匹配次序列出全部同接口规则', compText.slice(0, 180))
  check((await evaluate(testCount('impact-recent-item'))) === 2, '最近命中列出来 2 条 trace 证据')
  const recentText = await evaluate(testText('impact-recent'))
  check(recentText.includes('GET /pay'), '命中证据显示请求行', recentText.slice(0, 80))
  check((await evaluate(dlgText)).includes('只读汇总'), '弹窗含只读口径说明')
  await shot('01-impact-high')

  // 2) 切换统计窗口：近 1 小时仍能查到刚才的命中
  const switched = await evaluate(`(() => {
    const d = ${dlgByTitle}
    const btn = [...d.querySelectorAll('.impact-window .el-radio-button')]
      .find((b) => (b.innerText || '').includes('近 1 小时'))
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`)
  check(switched === 'clicked', '点击窗口「近 1 小时」')
  await waitFor(`(${testText('impact-hits')}).includes('近 1 小时命中 2 次')`, 10000, 'window switched to 1h')
  check((await evaluate(testText('impact-hits'))).includes('近 1 小时命中 2 次'), '切换窗口后按 1 小时重算命中')
  check((await evaluate(clickExprRefresh)) === 'clicked', '点击「刷新」')
  await waitFor(`(${testText('impact-hits')}).includes('近 1 小时命中 2 次')`, 10000, 'refresh keeps result')
  check((await evaluate(dlgText)).includes('近 1 小时'), '刷新后保持窗口与结论')
  await shot('02-impact-window-1h')
  await closeImpact()

  // 3) 低优先级规则：无命中无场景，但同接口有竞争规则 → 有一定影响，无后续规则接管
  await openImpactFor('低优先级兜底')
  check((await evaluate(testText('impact-risk'))) === '有一定影响', '生效但仅存在同接口竞争 → 风险徽标「有一定影响」',
    await evaluate(testText('impact-risk')))
  check((await evaluate(testText('impact-hits'))).includes('近 24 小时命中 0 次'), '低优先级规则 24h 命中 0 次',
    await evaluate(testText('impact-hits')))
  const lowSummary = await evaluate(testText('impact-summary'))
  check(lowSummary.includes('近 24 小时没有命中，也没有场景引用'), '结论说明无命中无引用', lowSummary.slice(0, 80))
  check(lowSummary.includes('同接口没有后续生效规则可接管'), '结论说明没有后续规则可接管', lowSummary.slice(-60))
  check((await evaluate(testText('impact-next-active'))).includes('回落真实服务'), '接管区说明回落真实服务')
  check((await evaluate(testText('impact-warnings'))).includes('2 条更高优先级生效规则先于它匹配'),
    '提示区说明有几条更高优先级规则先于它匹配')
  check((await evaluate(testText('impact-scenarios-empty'))).includes('没有场景引用'), '场景引用为空时给出明确说明')
  check((await evaluate(testCount('impact-competitor-item'))) === 3, '低优先级规则同样列出 3 条同接口规则')
  await shot('03-impact-low')
  await closeImpact()

  // 4) 停用的高优先级规则：未生效 → 无流量影响
  await openImpactFor('停用的高优先级')
  check((await evaluate(testText('impact-risk'))) === '无流量影响', '停用规则风险徽标「无流量影响」',
    await evaluate(testText('impact-risk')))
  check((await evaluate(testText('impact-state'))) === '已停用', '停用规则状态显示「已停用」')
  check((await evaluate(testText('impact-summary'))).includes('当前未生效'), '停用规则结论说明不影响线上命中',
    await evaluate(testText('impact-summary')))
  check((await evaluate(testText('impact-warnings'))).includes('规则已停用'), '提示区首条说明规则已停用',
    (await evaluate(testText('impact-warnings'))).slice(0, 40))
  check((await evaluate(testText('impact-next-active'))).includes(`#${caseRule.id}「支付失败 Case」`),
    '停用规则也列出停用后的接管规则')
  await shot('04-impact-disabled')
  await closeImpact()

  // 5) 独立接口：无同接口规则、无场景 → 影响较低
  await openImpactFor('别的接口')
  check((await evaluate(testText('impact-risk'))) === '影响较低', '独立接口无任何依赖 → 风险徽标「影响较低」',
    await evaluate(testText('impact-risk')))
  check((await evaluate(testText('impact-competitors-empty'))).includes('同环境没有其他同 method/path/targetHost 的规则'),
    '无同接口规则时给出明确说明')
  check((await evaluate(testText('impact-warnings'))).includes('同环境没有其他同 method/path/targetHost 的规则'),
    '提示区回显同环境无同接口规则')
  check((await evaluate(testText('impact-recent-empty'))).includes('没有命中记录'), '无命中时最近命中区给出说明')
  await shot('05-impact-low-risk')
  await closeImpact()

  // 6) 编辑器「更多」入口：选中规则后从编辑区打开同一弹窗
  const selected = await evaluate(`(() => {
    const row = [...document.querySelectorAll('.rule-item')]
      .find((n) => (n.innerText || '').includes('别的接口'))
    if (!row) return 'missing'
    row.click(); return 'clicked'
  })()`)
  check(selected === 'clicked', '点击规则行进入编辑区')
  await waitFor(`[...document.querySelectorAll('button')].some((b) =>
    b.getClientRects().length > 0 && (b.innerText || '').trim() === '更多')`, 10000, 'editor more button')
  const editorOpened = await evaluate(`(() => {
    const btn = [...document.querySelectorAll('button')]
      .find((b) => b.getClientRects().length > 0 && (b.innerText || '').trim() === '更多')
    if (!btn) return 'missing'
    btn.click()
    return new Promise((resolve) => setTimeout(() => {
      const item = [...document.querySelectorAll('.el-dropdown-menu__item')]
        .filter((n) => n.getClientRects().length > 0)
        .find((n) => (n.innerText || '').includes('影响范围'))
      if (!item) { resolve('no-item'); return }
      item.click(); resolve('clicked')
    }, 400))
  })()`)
  check(editorOpened === 'clicked', '编辑器「更多」菜单点击「影响范围」')
  await waitFor(`${dlgExists} && ${waitResult}`, 15000, 'impact dialog from editor')
  check((await evaluate(testText('impact-rule'))).includes(`#${otherRule.id} GET /other`),
    '编辑器入口打开的是当前编辑规则的影响范围', await evaluate(testText('impact-rule')))
  await shot('06-impact-from-editor')
  await closeImpact()
} catch (error) {
  bad('CDP 流程异常', String(error?.message || error).slice(0, 260))
  try { await shot('99-crash') } catch { /* 截图失败不掩盖首因 */ }
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  console.log(`\n[ui-impact] PASS=${pass} FAIL=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
