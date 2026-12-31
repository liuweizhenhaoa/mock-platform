// 重复规则检测（R33）的常备 CDP 门禁（配套 ui_frontend_duplicate_rules_smoke.sh）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、UI_SHOT_DIR。
// 本脚本经 API 创建临时项目与 /api/dup、/api/shadow、/api/same、/api/clean 四组规则，
// 随后全程走浏览器：规则页「规则分析」→「重复规则检测」→ 汇总与分组 → 三类问题卡片 → 刷新 →
// 「打开规则」直接进编辑器。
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

const code = `DUPUI${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'duplicate rules ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code

const createRule = async (payload) => {
  const res = await jget(`/api/projects/${projectId}/http-rules`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      environmentId: env.id, method: 'GET', statusCode: 200, contentType: 'application/json',
      responseBody: '{"ok":true}', priority: 0, enabled: true, permanent: true, ...payload
    })
  })
  if (res.status !== 200 && res.status !== 201) throw new Error(`rule seed HTTP ${res.status}: ${JSON.stringify(res.body)}`)
  return res.body
}

const dup1 = await createRule({ name: '重复一号', path: '/api/dup', priority: 10, responseBody: '{"v":1}' })
const dup2 = await createRule({ name: '重复二号', path: '/api/dup', priority: 5, responseBody: '{"v":2}' })
await createRule({ name: '停用重复', path: '/api/dup', priority: 1, enabled: false, responseBody: '{"v":3}' })
const shadowWinner = await createRule({ name: '宽规则', path: '/api/shadow', priority: 10, responseBody: '{"shadow":false}' })
const shadowTarget = await createRule({
  name: '窄规则', path: '/api/shadow', priority: 6, responseBody: '{"shadow":true}',
  matchHeaders: { 'x-flag': '1' }
})
const same1 = await createRule({
  name: '同响应一', path: '/api/same', priority: 10, responseBody: '{"same":true}',
  matchHeaders: { 'x-a': '1' }
})
const same2 = await createRule({
  name: '同响应二', path: '/api/same', priority: 5, responseBody: '{"same":true}',
  matchHeaders: { 'x-b': '2' }
})
await createRule({ name: '干净一', path: '/api/clean', priority: 10, responseBody: '{"c":1}', matchHeaders: { 'x-one': '1' } })
await createRule({ name: '干净二', path: '/api/clean', priority: 5, responseBody: '{"c":2}', matchHeaders: { 'x-two': '2' } })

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

const DIALOG = '重复规则检测'
const dlgByTitle = `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(DIALOG)}))()`
const dlgExists = `Boolean(${dlgByTitle})`
const testText = (id) => `(() => { const el = (${dlgByTitle})?.querySelector('[data-testid="${id}"]'); return el ? el.innerText.replace(/\\s+/g, ' ').trim() : '' })()`
const testCount = (id) => `(() => { const d = ${dlgByTitle}; return d ? d.querySelectorAll('[data-testid="${id}"]').length : 0 })()`
const groupByPath = (path) => `(() => {
  const d = ${dlgByTitle}; if (!d) return null
  const group = [...d.querySelectorAll('[data-testid="duplicate-group"]')].find((n) => n.getAttribute('data-path') === ${JSON.stringify(path)})
  if (!group) return null
  return {
    title: group.querySelector('[data-testid="duplicate-group-title"]')?.innerText.trim() || '',
    text: group.innerText.replace(/\\s+/g, ' ').trim(),
    findings: [...group.querySelectorAll('[data-testid="duplicate-finding"]')].map((f) => ({
      type: f.getAttribute('data-type'),
      level: f.getAttribute('data-level'),
      winner: f.querySelector('[data-testid="duplicate-finding-winner"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
      target: f.querySelector('[data-testid="duplicate-finding-target"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
      reason: f.querySelector('[data-testid="duplicate-finding-reason"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
      suggestion: f.querySelector('[data-testid="duplicate-finding-suggestion"]')?.innerText.replace(/\\s+/g, ' ').trim() || ''
    }))
  }
})()`
const closeDlg = `(() => {
  const d = ${dlgByTitle}; if (!d) return 'missing'
  const btn = [...d.querySelectorAll('.el-dialog__footer button')].find((b) => (b.innerText || '').trim() === '关闭')
  if (!btn) return 'no-button'
  btn.click(); return 'clicked'
})()`

const openDuplicatesFromAnalyze = async () => {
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
    n.getClientRects().length > 0 && (n.innerText || '').includes('重复规则检测'))`, 10000, 'analyze dropdown shows 重复规则检测')
  const clicked = await evaluate(`(() => {
    const item = [...document.querySelectorAll('.el-dropdown-menu__item')]
      .filter((n) => n.getClientRects().length > 0)
      .find((n) => (n.innerText || '').includes('重复规则检测'))
    if (!item) return 'missing'
    item.click(); return 'clicked'
  })()`)
  if (clicked !== 'clicked') throw new Error(`click 重复规则检测: ${clicked}`)
}

try {
  await send('Page.enable')
  await send('Runtime.enable')
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/http-rules`)
  await waitFor(`[...document.querySelectorAll('button')]
    .some((n) => n.getClientRects().length > 0 && (n.innerText || '').trim() === '规则分析')`,
  25000, 'rules page header rendered')

  // 1) 打开检测弹窗：3 组问题，停用规则不参与
  await openDuplicatesFromAnalyze()
  await waitFor(`${dlgExists} && (${testText('duplicate-summary')}).length > 0`, 15000, 'duplicate dialog loaded')
  await waitFor(`${testCount('duplicate-group')} === 3`, 15000, 'three duplicate groups')
  const state = await evaluate(testText('duplicate-state'))
  const summary = await evaluate(testText('duplicate-summary'))
  check(state === '发现 3 处可优化', '徽标显示发现 3 处可优化', state)
  check(summary.includes('生效规则 8 条') && summary.includes('3 组同接口规则待确认'),
    '汇总含生效规则数与待确认分组数', summary)
  check(summary.includes('完全重复 1') && summary.includes('被遮蔽 1') && summary.includes('响应相同 1'),
    '汇总分列三类问题计数', summary)
  check(summary.includes('停用 / 过期 1 条未参与'), '停用规则计入未参与数', summary)
  check(await evaluate(`${groupByPath('/api/clean')}`) === null, '无问题的 /api/clean 不进入分组')

  // 2) 完全重复组：先命中者与永不命中者
  const dup = await evaluate(groupByPath('/api/dup'))
  check(dup && dup.title === 'GET /api/dup', '分组标题为 GET /api/dup', dup?.title)
  check(dup?.findings.length === 1 && dup.findings[0].type === 'IDENTICAL', '重复组只报 1 条 IDENTICAL', JSON.stringify(dup?.findings?.map((f) => f.type)))
  check(dup?.findings[0].winner.includes(`#${dup1.id} 重复一号`) && dup.findings[0].winner.includes('优先级 10'),
    '胜出卡片带先命中规则与优先级', dup?.findings[0].winner)
  check(dup?.findings[0].target.includes(`#${dup2.id} 重复二号`) && dup.findings[0].target.includes('优先级 5'),
    '被遮蔽卡片带后一条规则与优先级', dup?.findings[0].target)
  check(dup?.findings[0].winner.includes('无条件（同接口最宽）'), '胜出卡片显示条件摘要', dup?.findings[0].winner)
  check(dup?.findings[0].reason.includes(`#${dup1.id}`) && dup.findings[0].reason.includes('永远不会被选中'),
    '原因说明谁永远不被选中', dup?.findings[0].reason)
  check(dup?.findings[0].suggestion.includes(`#${dup2.id}`), '建议点名应停用或加条件的规则', dup?.findings[0].suggestion)
  check(!dup.text.includes('停用重复'), '停用规则不出现在分组中')

  // 3) 被遮蔽组：更宽且更高优先级
  const shadow = await evaluate(groupByPath('/api/shadow'))
  check(shadow?.findings.length === 1 && shadow.findings[0].type === 'SHADOWED',
    '遮蔽组报 1 条 SHADOWED', JSON.stringify(shadow?.findings?.map((f) => f.type)))
  check(shadow?.findings[0].winner.includes(`#${shadowWinner.id} 宽规则`)
    && shadow.findings[0].winner.includes('无条件（同接口最宽）'), '宽规则条件摘要正确', shadow?.findings[0].winner)
  check(shadow?.findings[0].target.includes(`#${shadowTarget.id} 窄规则`)
    && shadow.findings[0].target.includes('Header') && shadow.findings[0].target.includes('x-flag=1'),
    '窄规则条件摘要含请求头条件', shadow?.findings[0].target)
  check(shadow?.findings[0].target.includes('200 {"shadow":true}'), '窄规则响应摘要正确', shadow?.findings[0].target)
  check(shadow?.findings[0].suggestion.includes('提高') && shadow.findings[0].suggestion.includes('优先级'),
    '遮蔽建议提示提高优先级', shadow?.findings[0].suggestion)

  // 4) 响应相同组：级别更轻（可优化）
  const same = await evaluate(groupByPath('/api/same'))
  check(same?.findings.length === 1 && same.findings[0].type === 'SAME_RESPONSE' && same.findings[0].level === 'info',
    '同响应组报 1 条 info 级 SAME_RESPONSE', JSON.stringify(same?.findings?.map((f) => `${f.type}:${f.level}`)))
  check(same?.findings[0].winner.includes(`#${same1.id} 同响应一`)
    && same.findings[0].target.includes(`#${same2.id} 同响应二`), '同响应组配对正确', same?.findings[0].winner)
  check(same?.findings[0].reason.includes('响应配置完全相同'), '同响应原因说明', same?.findings[0].reason)
  check(same?.text.includes('可优化'), '发现卡片标出可优化级别', same?.text?.slice(0, 60))
  await shot('01-duplicate-dialog')

  // 5) 重新检测保持结果
  await evaluate(`(() => {
    const d = ${dlgByTitle}
    const btn = d?.querySelector('[data-testid="duplicate-refresh"] button, button[data-testid="duplicate-refresh"]')
    if (btn) btn.click()
  })()`)
  await new Promise((r) => setTimeout(r, 600))
  await waitFor(`${testCount('duplicate-group')} === 3 && (${testText('duplicate-state')}) === '发现 3 处可优化'`,
    10000, 'refresh keeps results')
  check(true, '点击重新检测后结果不变')

  // 6) 「打开规则」直接进编辑器并关闭弹窗
  const opened = await evaluate(`(() => {
    const d = ${dlgByTitle}
    const group = [...d.querySelectorAll('[data-testid="duplicate-group"]')].find((n) => n.getAttribute('data-path') === '/api/shadow')
    const host = group?.querySelector('[data-testid="duplicate-open-target"]')
    const btn = host?.matches('button') ? host : host?.querySelector('button')
    if (!btn) return 'missing'
    btn.click(); return 'clicked'
  })()`)
  check(opened === 'clicked', '问题卡片提供打开规则按钮', opened)
  await waitFor(`!(${dlgExists})`, 10000, 'duplicate dialog closed after open-rule')
  await waitFor(`(() => {
    const el = document.querySelector('[data-testid="rule-owner-input"]')
    return Boolean(el) && el.getClientRects().length > 0
  })()`, 15000, 'editor rendered after open-rule')
  const editorName = await evaluate(`(() => {
    const title = document.querySelector('.editor-title input, .editor-title textarea, [data-testid="rule-name-input"]')
    const host = title?.matches('input, textarea') ? title : title?.querySelector('input, textarea')
    return [host ? host.value : '', document.body.innerText.includes('窄规则')]
  })()`)
  check(editorName[1], '点击被遮蔽规则的「打开规则」关闭检测并带出编辑器（窄规则）', JSON.stringify(editorName))
  await shot('02-editor-opened')
  await shot('02-editor-opened')
} catch (error) {
  bad('脚本执行', error.message)
}

console.log(`RESULT: PASS=${pass} FAIL=${fail}`)
try { ws.close() } catch (error) { /* ignore */ }
process.exit(fail > 0 ? 1 : 0)
