// 录制批量转规则的常备 CDP 门禁（配套 ui_frontend_recordings_to_rules_smoke.sh，backlog #1 / R24）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目由本脚本经 API 种入 5 条录制（含手机号路径、批内重复、
// 二进制、text/plain 敏感体，以及一条与手工规则同 method+path 冲突的 /pay/query），随后全程走
// 浏览器完成：批量模式勾选 → 转换向导（范围/策略/脱敏说明）→ 预检零写入 → 确认生成停用草稿 →
// API 复核落库脱敏 → 重跑 skip 拒绝写入 → 覆盖响应（合并）只并响应 → 按条件批量选（selector）→
// 启用后真实 /mock 命中返回占位符 → 生产环境入口禁用。常驻 8081/5173 全程不参与。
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

// ---- API 种子（与被测 UI 同一隔离后端） ----
const code = `RTU${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'recordings-to-rules ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code

const now = new Date().toISOString()
const upload = await jget('/api/agent/recordings', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    projectCode: code, environment: envCode, agentId: 'r2r-ui-agent',
    records: [
      {
        method: 'GET', path: '/users/13800138000/orders', status: 200, contentType: 'application/json',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: JSON.stringify({
          mobile: '13800138000', contact: 'a.b@example.com',
          pan: '4111111111111111', idcard: '110101199003072316', total: 2
        }),
        responseHeaders: { 'X-Trace': ['ref 13800138000'], 'X-Page': ['2'] }, recordedAt: now
      },
      {
        method: 'GET', path: '/users/13800138000/orders', status: 200, contentType: 'application/json',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: '{"total":1}', recordedAt: new Date(Date.now() - 2 * 3600 * 1000).toISOString()
      },
      {
        method: 'GET', path: '/pay/query', status: 200, contentType: 'application/json',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: JSON.stringify({ no: 'A9', pan: '4111111111111111', mobile: '13800138000' }),
        recordedAt: now
      },
      {
        method: 'GET', path: '/files/img', status: 200, contentType: 'image/png',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: 'PNGPNG', recordedAt: now
      },
      {
        method: 'GET', path: '/report', status: 200, contentType: 'text/plain',
        requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
        responseBody: 'call 13800138000 or mail boss@corp.cn done', recordedAt: now
      }
    ]
  })
})
check(upload.status === 202 && upload.body.stored === 5, 'API 种入 5 条录制', `status=${upload.status} stored=${upload.body.stored}`)
if (upload.status !== 202) throw new Error('recording seeding failed')

const hand = await jget(`/api/projects/${projectId}/http-rules`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({
    name: 'ui-keep-name', path: '/pay/query', method: 'GET', statusCode: 202, contentType: 'application/json',
    responseBody: '{"v":"first"}', responseHeaders: { 'X-Keep': ['1'] },
    matchQuery: { lane: 'a' }, priority: 7, enabled: true, environmentId: env.id, permanent: true
  })
})
check(Boolean(hand.body?.id), 'API 种入冲突手工规则 /pay/query', String(hand.status))
if (!hand.body?.id) throw new Error('rule seeding failed')

const listRules = async () => (await jget(`/api/projects/${projectId}/http-rules`)).body
const ruleByPath = (list, path, method) =>
  list.find((r) => r.path === path && String(r.method).toUpperCase() === method)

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
    try { if (await evaluate(expression)) return } catch { /* 页面渲染中 */ }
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

const DIALOG = '录制批量转规则'
const dlgByTitle = (title) => `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(title)}))()`
const dlgExists = `!!${dlgByTitle(DIALOG)}`
const dlgText = `(() => { const d = ${dlgByTitle(DIALOG)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
const pageText = `(() => document.querySelector('.page')?.innerText.replace(/\\s+/g, ' ') || '')()`
const clickWhere = (selector, fragment) => `(() => {
  const node = [...document.querySelectorAll(${JSON.stringify(selector)})]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`
const clickInDlg = (fragment) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const node = [...d.querySelectorAll('button, .el-checkbox, .el-radio, [role="button"]')]
    .find((n) => n.getClientRects().length > 0 && (n.innerText || '').includes(${JSON.stringify(fragment)}))
  if (!node) return 'missing'
  const input = node.matches('.el-checkbox,.el-radio') ? node.querySelector('input') : node
  ;(input || node).click()
  return 'clicked'
})()`
// 策略区与候选行都含「覆盖响应」字样，radio 必须按 .el-radio 精确定位
const clickStrategyRadio = (value) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const radio = [...d.querySelectorAll('.r2r-strategy .el-radio')]
    .find((n) => (n.innerText || '').includes(${JSON.stringify(value)}))
  if (!radio) return 'missing'
  ;(radio.querySelector('input') || radio).click()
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
const checkRowByPath = (path) => `(() => {
  const row = [...document.querySelectorAll('.recording-item')]
    .find((n) => (n.querySelector('.recording-path')?.textContent || '').trim() === ${JSON.stringify(path)})
  if (!row) return 'missing'
  row.click()
  return 'clicked'
})()`
const checkedCount = `(() => {
  const n = document.querySelector('.recording-batch-count')?.innerText || ''
  const m = n.match(/(\\d+)\\s*\\//)
  return m ? Number(m[1]) : -1
})()`
const dlgState = (expr) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const el = ${expr}
  if (!el) return 'missing-el'
  return el.disabled ? 'disabled' : 'enabled'
})()`
// 弹窗外（页面按钮）的可用性判断不依赖向导是否打开
const elState = (expr) => `(() => {
  const el = ${expr}
  if (!el) return 'missing-el'
  return el.disabled ? 'disabled' : 'enabled'
})()`

try {
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/recordings`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('流量录制')`,
    15000, 'recordings page title')
  await waitFor(`document.querySelectorAll('.recording-item').length >= 5`, 15000, 'recording rows')

  // 1) 批量入口
  check(await evaluate(elState(`document.querySelector('.batch-rules-btn')`)) === 'enabled', '「批量转规则」按钮可用')
  check(await evaluate(clickWhere('button.batch-rules-btn', '批量转规则')) === 'clicked', '点击「批量转规则」进入批量模式')
  await waitFor(`!!document.querySelector('.recording-batch-bar')`, 10000, 'batch bar')
  const barText = await evaluate(`document.querySelector('.recording-batch-bar')?.innerText.replace(/\\s+/g, ' ') || ''`)
  check(barText.includes('已勾选 0 / 200'), '批量栏显示已勾选 0 / 200', barText.slice(0, 120))
  await shot('01-batch-mode')

  // 2) 勾选三条：冲突的 /pay/query、敏感的 /users/…、二进制 /files/img
  check(await evaluate(checkRowByPath('/pay/query')) === 'clicked', '勾选 /pay/query 录制')
  check(await evaluate(checkRowByPath('/users/13800138000/orders')) === 'clicked', '勾选手机号路径录制')
  check(await evaluate(checkRowByPath('/files/img')) === 'clicked', '勾选二进制录制')
  check(await evaluate(checkedCount) === 3, '已勾选计数为 3', String(await evaluate(checkedCount)))

  // 3) 打开向导：范围 + 策略 + 脱敏说明
  check(await evaluate(clickWhere('.recording-batch-bar button', '转换选中 3 条')) === 'clicked', '点击「转换选中 3 条…」')
  await waitFor(dlgExists, 10000, 'conversion dialog open')
  let text = await evaluate(dlgText)
  check(text.includes('已勾选的 3 条'), '向导默认使用已勾选范围', text.slice(0, 160))
  check(text.includes('跳过已有规则（默认）') && text.includes('仍然新建副本'), '三种冲突策略可选', text.slice(0, 200))
  check(text.includes('按值模式自动脱敏') && text.includes('默认停用'), '脱敏与默认停用说明在页内', text.slice(0, 240))
  await shot('02-wizard-scope')

  // 4) 预检（不落库）
  const countBefore = (await listRules()).length
  check(await evaluate(clickInDlg('生成预检')) === 'clicked', '点击「生成预检」')
  await waitFor(`(${dlgText}).includes('扫描')`, 15000, 'preview stats')
  text = await evaluate(dlgText)
  check(text.includes('扫描 3'), '预检扫描 3 条', text.slice(0, 200))
  check(text.includes('将新建 1'), '冲突后仅 1 条将新建', text.slice(0, 200))
  check(text.includes('跳过 2'), '冲突与二进制各计 1 条跳过', text.slice(0, 200))
  check(text.includes('/users/*/orders'), '敏感路径段泛化为通配', text.slice(0, 260))
  check(text.includes('手机号'), '脱敏汇总出现「手机号」', text.slice(0, 260))
  check(text.includes('已存在同 method+path+目标服务的规则'), '冲突录制标注已有规则', text.slice(0, 300))
  check(text.includes('响应是二进制类型'), '跳过原因用人话说明二进制', text.slice(0, 300))
  check(!text.includes('13800138000') && !text.includes('4111111111111111'), '预检弹窗内无敏感明文')
  check((await listRules()).length === countBefore, '预检零写入（API 复核）')
  await shot('03-wizard-preview')

  // 5) 确认生成 → 结果页 → API 复核落库
  check(await evaluate(dlgState(`(${dlgByTitle(DIALOG)})?.querySelector('.r2r-commit-btn')`)) === 'enabled', '「确认生成 1 条」可点')
  check(await evaluate(clickInDlg('确认生成')) === 'clicked', '点击「确认生成」')
  await waitFor(`(${dlgText}).includes('已新建')`, 15000, 'result step')
  text = await evaluate(dlgText)
  check(text.includes('已生成') || text.includes('已新建'), '结果页回显生成明细', text.slice(0, 200))
  check(await evaluate(clickInDlg('留在本页')) === 'clicked', '点击「留在本页」')
  await waitFor(`!(${dlgExists})`, 10000, 'dialog closed')
  let rules = await listRules()
  check(rules.length === countBefore + 1, '规则库仅新增 1 条（API 复核）', `+${rules.length - countBefore}`)
  const rUsers = ruleByPath(rules, '/users/*/orders', 'GET')
  check(Boolean(rUsers), '生成规则名为 录制 GET /users/*/orders')
  check(rUsers && rUsers.enabled === false, '新规则默认停用')
  check(rUsers && rUsers.responseBody.includes('<REDACTED:phone>') && !rUsers.responseBody.includes('13800138000'),
    '落库响应体是脱敏模板', (rUsers?.responseBody || '').slice(0, 90))
  const headersUsers = rUsers ? JSON.stringify(rUsers.responseHeaders || {}) : ''
  check(!headersUsers.includes('X-Trace') && headersUsers.includes('X-Page'), '敏感响应头丢弃、无害头保留', headersUsers.slice(0, 90))

  // 6) 重跑同一条冲突录制：默认 skip 不写入，按钮禁用（/pay/query 保持勾选，只取消另两条）
  await evaluate(checkRowByPath('/users/13800138000/orders')) // 取消勾选
  await evaluate(checkRowByPath('/files/img')) // 取消勾选
  check(await evaluate(checkedCount) === 1, '仅剩 /pay/query 勾选（计数 1）', String(await evaluate(checkedCount)))
  check(await evaluate(clickWhere('.recording-batch-bar button', '转换选中 1 条')) === 'clicked', '再次打开向导')
  await waitFor(dlgExists, 10000, 'dialog reopen')
  check(await evaluate(clickInDlg('生成预检')) === 'clicked', '重开后生成预检')
  await waitFor(`(${dlgText}).includes('已存在同 method+path+目标服务的规则')`, 15000, 'existing-rule skip row')
  text = await evaluate(dlgText)
  check(!text.includes('将新建 1'), '重跑默认策略不再新建', text.slice(0, 220))
  check(await evaluate(dlgState(`(${dlgByTitle(DIALOG)})?.querySelector('.r2r-commit-btn')`)) === 'disabled',
    '无可写入项时「确认生成」禁用')

  // 7) 返回调整 → 覆盖响应（合并）
  check(await evaluate(clickInDlg('返回调整')) === 'clicked', '点击「返回调整」')
  await waitFor(`(${dlgText}).includes('跳过已有规则')`, 10000, 'back to scope step')
  check(await evaluate(clickStrategyRadio('覆盖响应（合并）')) === 'clicked', '选择「覆盖响应（合并）」')
  await waitFor(`(() => {
    const d = ${dlgByTitle(DIALOG)}
    const checked = d?.querySelector('.r2r-strategy .el-radio.is-checked')
    return Boolean(checked && (checked.innerText || '').includes('覆盖响应'))
  })()`, 5000, 'strategy radio state switched')
  check(await evaluate(clickInDlg('生成预检')) === 'clicked', '重新生成预检')
  // 「覆盖响应」四字在 step0 的策略 radio 里也有，等待必须用只属于预检页的「将覆盖响应 1」
  await waitFor(`(${dlgText}).includes('将覆盖响应 1')`, 15000, 'update candidate shown')
  text = await evaluate(dlgText)
  check(text.includes('将覆盖响应 1'), '预检标注将覆盖响应 1 条', text.slice(0, 220))
  check(text.includes('ui-keep-name'), '候选指向已有规则名', text.slice(0, 260))
  await shot('04-wizard-overwrite')
  check(await evaluate(clickInDlg('确认生成')) === 'clicked', '确认覆盖生成')
  await waitFor(`(${dlgText}).includes('已覆盖')`, 15000, 'overwrite result')
  check(await evaluate(clickInDlg('留在本页')) === 'clicked', '关闭向导')
  await waitFor(`!(${dlgExists})`, 10000, 'dialog closed after overwrite')
  rules = await listRules()
  const rPay = ruleByPath(rules, '/pay/query', 'GET')
  check(rules.length === countBefore + 1, '覆盖策略不新增规则', String(rules.length))
  check(rPay?.name === 'ui-keep-name' && rPay?.priority === 7, '覆盖保留名称/优先级等匹配配置')
  check(rPay?.responseBody.includes('<REDACTED:card>') && rPay?.responseBody.includes('"no":"A9"'),
    '覆盖只并响应体且仍脱敏', (rPay?.responseBody || '').slice(0, 110))
  check(await evaluate(`(${checkRowByPath('/pay/query')})`) === 'clicked', '取消 /pay/query 勾选')

  // 8) 按条件批量选（selector）
  check(await evaluate(clickWhere('.recording-batch-bar button', '按条件批量选')) === 'clicked', '点击「按条件批量选…」')
  await waitFor(dlgExists, 10000, 'selector dialog open')
  check(await evaluate(`(${dlgText}).includes('按条件批量选')`), '向导切到 selector 范围', (await evaluate(dlgText)).slice(0, 160))
  check(await evaluate(setInputValue(`(${dlgByTitle(DIALOG)})?.querySelector('.r2r-path .el-input__inner')`, '/report')) === 'set',
    '填写路径包含 /report')
  check(await evaluate(clickInDlg('生成预检')) === 'clicked', 'selector 模式生成预检')
  await waitFor(`(${dlgText}).includes('扫描 1')`, 15000, 'selector preview')
  text = await evaluate(dlgText)
  check(text.includes('将新建 1'), 'selector 命中 1 条待新建', text.slice(0, 220))
  check(!text.includes('boss@corp.cn'), 'selector 预检不含邮箱明文')
  await evaluate(clickInDlg('确认生成'))
  await waitFor(`(${dlgText}).includes('已新建')`, 15000, 'selector commit result')
  await evaluate(clickInDlg('留在本页'))
  await waitFor(`!(${dlgExists})`, 10000, 'selector dialog closed')
  rules = await listRules()
  const rReport = ruleByPath(rules, '/report', 'GET')
  check(Boolean(rReport) && rReport.responseBody === 'call <REDACTED:phone> or mail <REDACTED:email> done',
    '非 JSON 体按值模式脱敏落库', (rReport?.responseBody || '').slice(0, 90))
  await shot('05-after-selector')

  // 9) 启用后真实命中：mock 返回占位符（UI 生成的规则）
  const enableBody = {
    name: rUsers.name, path: rUsers.path, method: rUsers.method,
    matchHeaders: rUsers.matchHeaders || null, matchQuery: rUsers.matchQuery || null,
    bodyMatchType: rUsers.bodyMatchType || null, bodyMatchValue: rUsers.bodyMatchValue || null,
    statusCode: rUsers.statusCode, contentType: rUsers.contentType, responseBody: rUsers.responseBody,
    responseHeaders: rUsers.responseHeaders || null, delayMs: rUsers.delayMs ?? 0,
    priority: rUsers.priority ?? 0, enabled: true, environmentId: env.id,
    expiresAt: rUsers.expiresAt || null, permanent: true, sourceIps: rUsers.sourceIps || null,
    targetHost: rUsers.targetHost || null, matchBody: rUsers.matchBody || null,
    responseSequence: rUsers.responseSequence || null, matchConditions: rUsers.matchConditions || null,
    faultInjection: rUsers.faultInjection || null
  }
  const enableRes = await jget(`/api/http-rules/${rUsers.id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(enableBody)
  })
  check(enableRes.status === 200, 'API 启用生成的草稿', String(enableRes.status))
  const hit = await fetch(`${base}/mock/${code}/users/13800138000/orders`, { headers: { 'X-Mock-Env': envCode } })
  const hitText = await hit.text()
  check(hit.status === 200, '原敏感路径请求命中通配规则', String(hit.status))
  check(hitText.includes('<REDACTED:phone>') && !hitText.includes('13800138000'), '命中响应不含明文手机号', hitText.slice(0, 90))
  check(hit.headers.get('x-mock-rule-id') === String(rUsers.id), '命中回显规则 id', hit.headers.get('x-mock-rule-id') || '')

  // 10) 生产环境：入口禁用
  const prodEnv = await jget(`/api/projects/${projectId}/environments`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code: 'prod', name: 'prod env', production: true })
  })
  if (prodEnv.status === 200 || prodEnv.status === 201) {
    // 给生产环境也种一条录制：列表非空时按钮仍应因 isProduction 禁用（排除「无数据禁用」混淆）
    await jget('/api/agent/recordings', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        projectCode: code, environment: 'prod', agentId: 'r2r-ui-agent',
        records: [{
          method: 'GET', path: '/pay/prod', status: 200, contentType: 'application/json',
          requestTruncated: false, requestSkipped: false, responseTruncated: false, responseSkipped: false,
          responseBody: '{"ok":1}', recordedAt: now
        }]
      })
    })
    await goto(`/p/${code}/e/prod/recordings`)
    await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('流量录制')`,
      15000, 'prod recordings page')
    await waitFor(`document.querySelectorAll('.recording-item').length >= 1`, 15000, 'prod recording rows')
    const state = await evaluate(elState(`document.querySelector('.batch-rules-btn')`))
    check(state === 'disabled', '生产环境「批量转规则」禁用（列表非空仍禁用）', state)
    const tip = await evaluate(pageText)
    check(tip.includes('生产环境不允许'), '生产页有禁用口径说明', tip.slice(0, 160))
  } else {
    bad('生产环境「批量转规则」禁用', `prod env create HTTP ${prodEnv.status}`)
  }
} catch (error) {
  bad('CDP 流程异常', String(error?.message || error).slice(0, 240))
  try { await shot('99-crash') } catch { /* 截图失败不掩盖首因 */ }
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  console.log(`\n[ui-rec2rules] PASS=${pass} FAIL=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
