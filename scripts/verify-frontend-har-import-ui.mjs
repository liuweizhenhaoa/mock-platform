// HAR 流量文件导入的常备 CDP 门禁（配套 ui_frontend_har_import_smoke.sh，backlog R27）。
// 环境契约：UI_APP（preview 地址）、UI_CDP（Chrome devtools 地址）、UI_BASE（隔离后端）、
// UI_SHOT_DIR（截图目录）。临时项目与 dev/prod 环境由本脚本经 API 创建，随后全程走浏览器完成：
// 打开「导入 HAR」→ 本地 JSON 校验 → 粘贴混合 HAR → 预检零写入（脱敏/跳过原因/批内去重）→
// 确认写入停用草稿 → API 复核落库脱敏 → 重跑默认 skip 拒绝写入 → 覆盖响应（合并）只并响应 →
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
const code = `HUI${Date.now()}`
const jget = async (path, init) => {
  const res = await fetch(`${base}${path}`, init)
  return { status: res.status, body: await res.json().catch(() => ({})) }
}
const created = await jget('/api/projects', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ code, name: 'har import ui gate', description: 'throwaway' })
})
if (created.status !== 200 && created.status !== 201) throw new Error(`project create HTTP ${created.status}`)
const projectId = created.body.id
const envs = await jget(`/api/projects/${projectId}/environments`)
const env = envs.body.find((e) => e.code === 'default') || envs.body[0]
const envCode = env.code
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

const DIALOG = '导入 HAR 生成规则'
const dlgByTitle = (title) => `(() => [...document.querySelectorAll('.el-dialog')].find((d) =>
  d.getClientRects().length > 0
  && (d.querySelector('.el-dialog__title')?.textContent || '').trim() === ${JSON.stringify(title)}))()`
const dlgExists = `!!${dlgByTitle(DIALOG)}`
const dlgText = `(() => { const d = ${dlgByTitle(DIALOG)}; return d ? d.innerText.replace(/\\s+/g, ' ') : '' })()`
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
const clickStrategyRadio = (value) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const radio = [...d.querySelectorAll('.har-strategy .el-radio')]
    .find((n) => (n.innerText || '').includes(${JSON.stringify(value)}))
  if (!radio) return 'missing'
  ;(radio.querySelector('input') || radio).click()
  return 'clicked'
})()`
const setTextarea = (expr, value) => `(() => {
  const el = ${expr}; if (!el) return 'missing'
  const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')?.set
  setter.call(el, ${JSON.stringify(value)})
  el.dispatchEvent(new Event('input', { bubbles: true }))
  return 'set'
})()`
const dlgState = (expr) => `(() => {
  const d = ${dlgByTitle(DIALOG)}; if (!d) return 'missing-dialog'
  const el = ${expr}
  if (!el) return 'missing-el'
  return el.disabled ? 'disabled' : 'enabled'
})()`
const elState = (expr) => `(() => {
  const el = ${expr}
  if (!el) return 'missing-el'
  return el.disabled ? 'disabled' : 'enabled'
})()`
const harTextarea = `(${dlgByTitle(DIALOG)})?.querySelector('.har-text textarea')`

const mixedHar = {
  log: {
    version: '1.2',
    entries: [
      {
        request: { method: 'GET', url: 'https://api.example.com/users/13800138000/orders?page=1' },
        response: {
          status: 200,
          content: { mimeType: 'application/json; charset=utf-8', text: '{"total":1,"mobile":"13800138000"}' },
          headers: [{ name: 'X-Trace', value: 'ref 13800138000' }, { name: 'X-Page', value: '2' }]
        }
      },
      {
        request: { method: 'GET', url: 'https://api.example.com/users/13800138000/orders?page=2' },
        response: {
          status: 200,
          content: { mimeType: 'application/json', text: '{"total":2,"mobile":"13900139000","contact":"a.b@example.com"}' },
          headers: [{ name: 'X-Page', value: '2' }, { name: 'Set-Cookie', value: 'sid=1' }]
        }
      },
      {
        request: { method: 'GET', url: 'wss://api.example.com/socket' },
        response: { status: 101, content: { mimeType: 'application/json', text: '{}' } }
      },
      {
        request: { method: 'GET', url: 'https://api.example.com/img' },
        response: { status: 200, content: { mimeType: 'image/png', text: 'QUJD', encoding: 'base64' } }
      },
      {
        request: { method: 'POST', url: 'https://api.example.com/orders/create' },
        response: { status: 201, content: { mimeType: 'application/json', text: '{"no":"A1","card":"4111111111111111"}' } }
      },
      {
        request: { method: 'GET', url: 'https://api.example.com/' },
        response: { status: 200, content: { mimeType: 'text/html', text: '<html></html>' } }
      },
      {
        request: { method: 'GET', url: 'https://api.example.com/users/13700137000/orders' },
        response: { status: 200, content: { mimeType: 'application/json', text: '{"total":3}' } }
      }
    ]
  }
}
const overwriteHar = {
  log: {
    version: '1.2',
    entries: [
      {
        request: { method: 'POST', url: 'https://api.example.com/orders/create' },
        response: { status: 202, content: { mimeType: 'text/plain', text: 'new body' } }
      }
    ]
  }
}

try {
  await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })
  await goto(`/p/${code}/e/${envCode}/recordings`)
  await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('流量录制')`,
    15000, 'recordings page title')

  // 1) 入口
  check(await evaluate(elState(`document.querySelector('.har-import-btn')`)) === 'enabled',
    '「导入 HAR」按钮可用（无录制也可用）')
  check(await evaluate(clickWhere('button.har-import-btn', '导入 HAR')) === 'clicked', '点击「导入 HAR」打开向导')
  await waitFor(dlgExists, 10000, 'har dialog open')
  let text = await evaluate(dlgText)
  check(text.includes('导入规则说明') && text.includes('默认停用'), '向导含脱敏与默认停用说明', text.slice(0, 200))
  check(text.includes('跳过已有规则（默认）') && text.includes('仍然新建副本'), '三种冲突策略可选', text.slice(0, 220))
  await shot('01-har-scope')

  // 2) 本地 JSON 校验（不发请求即可给出错误）
  check(await evaluate(setTextarea(harTextarea, 'not json')) === 'set', '输入非法 JSON')
  await waitFor(`(${dlgText}).includes('不是合法的 JSON')`, 5000, 'local json error')
  text = await evaluate(dlgText)
  check(text.includes('不是合法的 JSON'), '非法 JSON 在弹窗内即时提示', text.slice(0, 160))

  // 3) 粘贴混合 HAR：识别条数 + 预检
  check(await evaluate(setTextarea(harTextarea, JSON.stringify(mixedHar))) === 'set', '粘贴混合 HAR')
  await waitFor(`(${dlgText}).includes('已识别 7 条记录')`, 5000, 'entry count hint')
  text = await evaluate(dlgText)
  check(text.includes('已识别 7 条记录（上限 200）'), '识别 7 条 HAR 记录', text.slice(0, 200))

  const countBefore = (await listRules()).length
  check(await evaluate(clickInDlg('预检 HAR')) === 'clicked', '点击「预检 HAR」')
  await waitFor(`(${dlgText}).includes('扫描 7 条')`, 15000, 'har preview stats')
  text = await evaluate(dlgText)
  check(text.includes('新建 2 条') && text.includes('跳过 5 条'), '预检统计：新建 2 / 跳过 5', text.slice(0, 220))
  check(text.includes('/users/*/orders'), '敏感路径段泛化为通配', text.slice(0, 260))
  check(text.includes('HAR 第 2 条'), '批内重复保留最后一条（第 2 条）', text.slice(0, 260))
  check(text.includes('手机号'), '脱敏汇总出现「手机号」', text.slice(0, 260))
  check(text.includes('只支持 http/https'), '非 http 协议有跳过原因', text.slice(0, 300))
  check(text.includes('二进制'), 'base64 / 二进制响应有跳过原因', text.slice(0, 300))
  check(text.includes('路径为空'), '站点根路径有跳过原因', text.slice(0, 320))
  check(text.includes('保留最后一条'), '批内重复用中文原因解释', text.slice(0, 320))
  check(text.includes('泛化为 * 通配段'), '路径泛化警示在预检中展示', text.slice(0, 320))
  check(!text.includes('13800138000') && !text.includes('13900139000')
    && !text.includes('4111111111111111') && !text.includes('a.b@example.com'),
  '预检弹窗内无敏感明文')
  check((await listRules()).length === countBefore, '预检零写入（API 复核）')
  await shot('02-har-preview')

  // 4) 确认写入 → 结果页 → API 复核落库
  check(await evaluate(dlgState(`(${dlgByTitle(DIALOG)})?.querySelector('.har-commit-btn')`)) === 'enabled',
    '「确认写入 2 条」可点')
  check(await evaluate(clickInDlg('确认写入')) === 'clicked', '点击「确认写入」')
  await waitFor(`(${dlgText}).includes('已新建')`, 15000, 'har commit result')
  text = await evaluate(dlgText)
  check(text.includes('默认停用'), '结果页提示新规则默认停用', text.slice(0, 220))
  check(await evaluate(clickInDlg('留在本页')) === 'clicked', '点击「留在本页」')
  await waitFor(`!(${dlgExists})`, 10000, 'har dialog closed')
  let rules = await listRules()
  check(rules.length === countBefore + 2, '规则库新增 2 条（API 复核）', `+${rules.length - countBefore}`)
  const rUsers = ruleByPath(rules, '/users/*/orders', 'GET')
  const rOrder = ruleByPath(rules, '/orders/create', 'POST')
  check(Boolean(rUsers) && rUsers.name === 'HAR GET /users/*/orders', 'HAR 命名口径落库',
    rUsers?.name || '')
  check(rUsers && rUsers.enabled === false && rOrder && rOrder.enabled === false, '新规则默认停用')
  check(rUsers && rUsers.targetHost === 'api.example.com', '目标服务写入 targetHost', rUsers?.targetHost || '')
  check(rUsers && rUsers.responseBody.includes('<REDACTED:phone>')
    && rUsers.responseBody.includes('<REDACTED:email>')
    && !rUsers.responseBody.includes('13900139000'),
  '落库响应体按值脱敏', (rUsers?.responseBody || '').slice(0, 110))
  const headersUsers = rUsers ? JSON.stringify(rUsers.responseHeaders || {}) : ''
  check(!headersUsers.includes('Set-Cookie') && !headersUsers.includes('X-Trace')
    && headersUsers.includes('X-Page'),
  '敏感响应头丢弃、无害头保留', headersUsers.slice(0, 110))
  check(rOrder && rOrder.responseBody.includes('<REDACTED:card>')
    && !rOrder.responseBody.includes('4111111111111111'),
  'POST 规则卡号脱敏', (rOrder?.responseBody || '').slice(0, 90))
  await shot('03-after-import')

  // 5) 重跑同一 HAR：默认 skip 全部命中已有规则，提交按钮禁用
  await evaluate(clickWhere('button.har-import-btn', '导入 HAR'))
  await waitFor(dlgExists, 10000, 'har dialog reopen')
  check(await evaluate(setTextarea(harTextarea, JSON.stringify(mixedHar))) === 'set', '再次粘贴同一 HAR')
  check(await evaluate(clickInDlg('预检 HAR')) === 'clicked', '再次预检')
  await waitFor(`(${dlgText}).includes('扫描 7 条')`, 15000, 'rerun preview stats')
  text = await evaluate(dlgText)
  check(text.includes('新建 0 条') && text.includes('跳过 7 条'), '重跑不再新建（跳过 7）', text.slice(0, 220))
  check(text.includes('已存在同 method+path+目标服务的规则'), '已有规则冲突有中文原因', text.slice(0, 320))
  check(text.includes('HAR GET /users/*/orders'), '冲突明细指向已有规则名', text.slice(0, 360))
  check(await evaluate(dlgState(`(${dlgByTitle(DIALOG)})?.querySelector('.har-commit-btn')`)) === 'disabled',
    '无可写入项时「确认写入」禁用')
  check(await evaluate(clickInDlg('返回调整')) === 'clicked', '返回调整')
  await waitFor(`(${dlgText}).includes('导入规则说明')`, 10000, 'back to scope')

  // 6) 覆盖响应（合并）：只替换响应字段
  check(await evaluate(clickStrategyRadio('覆盖响应（合并）')) === 'clicked', '选择「覆盖响应（合并）」')
  await waitFor(`(() => {
    const d = ${dlgByTitle(DIALOG)}
    const checked = d?.querySelector('.har-strategy .el-radio.is-checked')
    return Boolean(checked && (checked.innerText || '').includes('覆盖响应'))
  })()`, 5000, 'strategy radio switched')
  check(await evaluate(setTextarea(harTextarea, JSON.stringify(overwriteHar))) === 'set', '粘贴覆盖用 HAR')
  check(await evaluate(clickInDlg('预检 HAR')) === 'clicked', '覆盖策略预检')
  await waitFor(`(${dlgText}).includes('覆盖 1 条')`, 15000, 'overwrite preview')
  text = await evaluate(dlgText)
  check(text.includes('覆盖响应') && text.includes('HAR POST /orders/create'),
    '预检标注将覆盖并指向已有规则', text.slice(0, 260))
  await shot('04-har-overwrite-preview')
  check(await evaluate(clickInDlg('确认写入')) === 'clicked', '确认覆盖写入')
  await waitFor(`(${dlgText}).includes('已覆盖')`, 15000, 'overwrite result')
  check(await evaluate(clickInDlg('留在本页')) === 'clicked', '关闭覆盖结果')
  await waitFor(`!(${dlgExists})`, 10000, 'dialog closed after overwrite')
  rules = await listRules()
  check(rules.length === countBefore + 2, '覆盖策略不新增规则', String(rules.length))
  const rOrderAfter = ruleByPath(rules, '/orders/create', 'POST')
  check(rOrderAfter?.statusCode === 202 && rOrderAfter?.responseBody === 'new body',
    '覆盖只并响应体与状态码', `${rOrderAfter?.statusCode} ${rOrderAfter?.responseBody}`)
  check(rOrderAfter?.name === 'HAR POST /orders/create', '覆盖保留规则名称', rOrderAfter?.name || '')

  // 7) 启用后真实 /mock 命中返回脱敏模板
  const freshUsers = ruleByPath(await listRules(), '/users/*/orders', 'GET')
  const enableBody = {
    name: freshUsers.name, path: freshUsers.path, method: freshUsers.method,
    matchHeaders: freshUsers.matchHeaders || null, matchQuery: freshUsers.matchQuery || null,
    bodyMatchType: freshUsers.bodyMatchType || null, bodyMatchValue: freshUsers.bodyMatchValue || null,
    statusCode: freshUsers.statusCode, contentType: freshUsers.contentType,
    responseBody: freshUsers.responseBody, responseHeaders: freshUsers.responseHeaders || null,
    delayMs: freshUsers.delayMs ?? 0, priority: freshUsers.priority ?? 0, enabled: true,
    environmentId: env.id, expiresAt: freshUsers.expiresAt || null, permanent: true,
    sourceIps: freshUsers.sourceIps || null, targetHost: freshUsers.targetHost || null,
    matchBody: freshUsers.matchBody || null, responseSequence: freshUsers.responseSequence || null,
    matchConditions: freshUsers.matchConditions || null,
    faultInjection: freshUsers.faultInjection || null
  }
  const enableRes = await jget(`/api/http-rules/${freshUsers.id}`, {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(enableBody)
  })
  check(enableRes.status === 200, 'API 启用导入的草稿', String(enableRes.status))
  const hit = await fetch(`${base}/mock/${code}/users/13800138000/orders`, { headers: { 'X-Mock-Env': envCode } })
  const hitText = await hit.text()
  check(hit.status === 200, '原敏感路径请求命中通配规则', String(hit.status))
  check(hitText.includes('<REDACTED:phone>') && !hitText.includes('13900139000'),
    '命中响应不含明文手机号', hitText.slice(0, 100))
  check(hit.headers.get('x-mock-rule-id') === String(freshUsers.id), '命中回显规则 id',
    hit.headers.get('x-mock-rule-id') || '')

  // 8) 生产环境：入口禁用
  const prodEnv = await jget(`/api/projects/${projectId}/environments`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code: 'prod', name: 'prod env', production: true })
  })
  if (prodEnv.status === 200 || prodEnv.status === 201) {
    await goto(`/p/${code}/e/prod/recordings`)
    await waitFor(`(document.querySelector('.ui-page-title')?.textContent || '').includes('流量录制')`,
      15000, 'prod recordings page')
    const state = await evaluate(elState(`document.querySelector('.har-import-btn')`))
    check(state === 'disabled', '生产环境「导入 HAR」禁用', state)
  } else {
    bad('生产环境「导入 HAR」禁用', `prod env create HTTP ${prodEnv.status}`)
  }
} catch (error) {
  bad('CDP 流程异常', String(error?.message || error).slice(0, 240))
  try { await shot('99-crash') } catch { /* 截图失败不掩盖首因 */ }
} finally {
  await jget(`/api/projects/${projectId}`, { method: 'DELETE' }).catch(() => {})
  console.log(`\n[ui-har] PASS=${pass} FAIL=${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
