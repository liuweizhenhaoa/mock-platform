import fs from 'node:fs'

// P1 usability UI smoke: log detail -> "存为规则" prefill for HTTP and METHOD, and the
// rule-level "复制 curl" entry point. Requires an isolated local-mode backend (default 8089)
// and a preview served at UI_APP (default 5173) proxying to it.
//
//   UI_BACKEND=http://127.0.0.1:8089 UI_APP=http://127.0.0.1:5173 \
//   UI_CDP=http://127.0.0.1:9224 node scripts/verify-p1-usability-ui.mjs
const backend = process.env.UI_BACKEND || 'http://127.0.0.1:8089'
const app = process.env.UI_APP || 'http://127.0.0.1:5173'
const cdp = process.env.UI_CDP || 'http://127.0.0.1:9224'
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-p1-verify/shots'
fs.mkdirSync(shotDir, { recursive: true })

const runTag = process.env.UI_RUN_TAG || Date.now().toString().slice(-6)
const projectCode = `P1UI${runTag}`
const httpPath = `/api/from-log-${runTag}`
const methodClass = `com.example.FromLog${runTag}`
let projectId = ''

async function api(path, options = {}) {
  const response = await fetch(`${backend}${path}`, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options
  })
  const text = await response.text()
  let data = null
  try {
    data = text ? JSON.parse(text) : null
  } catch (error) {
    data = text
  }
  return { status: response.status, data }
}

console.error('fixture: project')
const created = await api('/api/projects', {
  method: 'POST',
  body: JSON.stringify({ code: projectCode, name: 'P1 usability', description: 'log->rule' })
})
if (created.status !== 200 && created.status !== 201) {
  throw new Error(`project create failed: ${created.status} ${JSON.stringify(created.data)}`)
}
projectId = created.data.id
const tokenResponse = await api(`/api/projects/${projectId}/tokens`)
const agentToken = tokenResponse.data?.agentToken
if (!agentToken) throw new Error(`agent token missing: ${JSON.stringify(tokenResponse)}`)

console.error('fixture: unmatched HTTP call and METHOD hit')
const hit = await fetch(`${backend}/mock/${projectCode}${httpPath}?tag=abc`, {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ q: 1 })
})
if (hit.status !== 404) throw new Error(`expected unmatched 404, got ${hit.status}`)
const methodHit = await api(`/api/agent/hits?token=${encodeURIComponent(agentToken)}`, {
  method: 'POST',
  body: JSON.stringify({
    projectCode,
    environment: 'default',
    className: methodClass,
    methodName: 'load',
    args: '"abc"',
    matched: false,
    missReason: 'NO_RULE',
    durationMs: 3
  })
})
if (methodHit.status !== 202) {
  throw new Error(`agent hit failed: ${methodHit.status} ${JSON.stringify(methodHit.data)}`)
}
const logs = await api(`/api/projects/${projectId}/logs?size=20`)
const httpLog = (logs.data.content || []).find((log) => log.type === 'HTTP' && log.requestPath === httpPath)
const methodLog = (logs.data.content || []).find((log) => log.type === 'METHOD' && log.target === `${methodClass}#load`)
if (!httpLog || !methodLog) {
  throw new Error(`fixture logs missing: ${JSON.stringify((logs.data.content || []).map((l) => l.target))}`)
}

const targets = await (await fetch(`${cdp}/json/list`)).json()
const page = targets.find((target) => target.type === 'page')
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

function send(method, params = {}) {
  const id = nextId++
  ws.send(JSON.stringify({ id, method, params }))
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject })
    setTimeout(() => {
      if (pending.has(id)) {
        pending.delete(id)
        reject(new Error(`CDP timeout: ${method}`))
      }
    }, 30000)
  })
}

async function evaluate(expression) {
  const result = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true })
  if (result.exceptionDetails) {
    throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text)
  }
  return result.result.value
}

async function waitFor(expression, timeoutMs = 20000, label = expression) {
  const started = Date.now()
  while (Date.now() - started < timeoutMs) {
    if (await evaluate(expression)) return true
    await new Promise((resolve) => setTimeout(resolve, 250))
  }
  throw new Error(`timeout: ${label}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000)
  await new Promise((resolve) => setTimeout(resolve, 500))
}

async function shot(name) {
  const result = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(result.data, 'base64'))
}

const clickRowButton = (rowText, text) => evaluate(`(() => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .find((tr) => tr.innerText.includes(${JSON.stringify(rowText)}))
  if (!row) return false
  const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim().includes(${JSON.stringify(text)}))
  if (!button) return false
  button.click()
  return true
})()`)

const clickDrawerButton = (text) => evaluate(`(() => {
  const drawer = [...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)
  if (!drawer) return false
  const button = [...drawer.querySelectorAll('button')].find((b) => b.innerText.trim() === ${JSON.stringify(text)})
  if (!button) return false
  button.click()
  return true
})()`)

async function containerInputValues(selector, labels) {
  return evaluate(`(() => {
    const drawer = [...document.querySelectorAll(${JSON.stringify(selector)})].find((d) => d.offsetParent)
    if (!drawer) return null
    const result = {}
    for (const label of ${JSON.stringify(labels)}) {
      const item = [...drawer.querySelectorAll('.el-form-item')]
        .find((node) => (node.querySelector('label')?.innerText || '').includes(label))
      result[label] = item?.querySelector('input, textarea')?.value ?? null
    }
    result.text = drawer.innerText
    result.values = [...drawer.querySelectorAll('input, textarea')].map((input) => input.value)
    return result
  })()`)
}

const drawerInputValues = (labels) => containerInputValues('.el-drawer', labels)

const scoped = `/p/${projectCode}/e/default`
const result = {}

await send('Page.enable')
await send('Runtime.enable')
await send('Network.enable')
await send('Network.clearBrowserCookies')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 900, deviceScaleFactor: 1, mobile: false
})

console.error('step: HTTP log -> rule')
await goto(`${scoped}/logs`)
await waitFor(`document.body.innerText.includes(${JSON.stringify(httpPath)})`, 20000, 'http log row')
if (!(await clickRowButton(httpPath, '定位'))) throw new Error('log detail button missing')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent))`, 10000, 'detail drawer')
await waitFor(`document.body.innerText.includes('存为规则')`, 10000, 'save-as-rule button')
await shot('01-log-detail')
if (!(await clickDrawerButton('存为规则'))) throw new Error('save-as-rule click failed')
await waitFor(`location.pathname.endsWith('/http-rules')`, 10000, 'http rules route')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent))`, 10000, 'prefilled drawer')
await new Promise((resolve) => setTimeout(resolve, 500))
result.httpPrefill = await drawerInputValues(['规则名称', '路径', '匹配值'])
if (!String(result.httpPrefill['规则名称'] || '').includes(`POST ${httpPath}`)) {
  throw new Error(`http name not prefilled: ${JSON.stringify(result.httpPrefill)}`)
}
if (result.httpPrefill['路径'] !== httpPath) {
  throw new Error(`http path not prefilled: ${JSON.stringify(result.httpPrefill)}`)
}
if (!result.httpPrefill.values.includes('tag') || !result.httpPrefill.values.includes('abc')) {
  throw new Error(`http query match row missing: ${JSON.stringify(result.httpPrefill.values)}`)
}
if (!result.httpPrefill.values.some((value) => String(value).includes('"q": 1'))) {
  throw new Error(`http body match not prefilled: ${JSON.stringify(result.httpPrefill.values)}`)
}
await shot('02-http-prefilled')

console.error('step: save prefilled HTTP rule')
if (!(await evaluate(`(() => {
  const footer = document.querySelector('.el-drawer__footer')
  const button = [...footer.querySelectorAll('button')].find((b) => b.innerText.trim() === '保存')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('save button missing')
await waitFor(`![...document.querySelectorAll('.el-drawer')].some((d) => d.offsetParent)`, 15000, 'drawer closed')
await waitFor(`document.body.innerText.includes(${JSON.stringify(`POST ${httpPath}`)})`, 15000, 'saved rule row')
result.rules = await api(`/api/projects/${projectId}/http-rules`)
const savedRule = (result.rules.data || []).find((rule) => rule.path === httpPath && rule.method === 'POST')
if (!savedRule) throw new Error('saved HTTP rule missing in API')
if (savedRule.bodyMatchType !== 'JSON') throw new Error(`body match type: ${savedRule.bodyMatchType}`)
if (!String(savedRule.matchQuery || '').includes('abc')) throw new Error('query match missing on saved rule')
result.curlButton = await evaluate(`(async () => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .find((tr) => tr.innerText.includes(${JSON.stringify(httpPath)}))
  if (!row) return false
  const more = [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '更多')
  if (!more) return false
  more.click()
  const started = Date.now()
  while (Date.now() - started < 5000) {
    const item = [...document.querySelectorAll('.el-dropdown-menu .el-dropdown-menu__item')]
      .find((i) => i.offsetParent && i.innerText.includes('复制 curl'))
    if (item) {
      document.body.click()
      return true
    }
    await new Promise((resolve) => setTimeout(resolve, 100))
  }
  return false
})()`)
if (!result.curlButton) throw new Error('rule-level curl action missing')
await shot('03-saved-rule')

console.error('step: save and reuse a rule template')
const templateName = `Tpl ${runTag}`
const setInput = (scopeSelector, label, value) => evaluate(`(() => {
  const scope = document.querySelector(${JSON.stringify(scopeSelector)})
  if (!scope) return false
  const item = [...scope.querySelectorAll('.el-form-item')]
    .find((node) => (node.querySelector('label')?.innerText || '').includes(${JSON.stringify(label)}))
  const input = item?.querySelector('input, textarea')
  if (!input) return false
  const setter = Object.getOwnPropertyDescriptor(input instanceof HTMLTextAreaElement
    ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype, 'value').set
  setter.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  input.dispatchEvent(new Event('change', { bubbles: true }))
  return true
})()`)
if (!(await evaluate(`(() => {
  const button = [...document.querySelectorAll('button')].find((b) => b.innerText.trim() === '新建规则')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('create button missing')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent))`, 10000, 'create drawer')
await setInput('.el-drawer', '规则名称', `Tpl rule ${runTag}`)
await setInput('.el-drawer', '路径', `/tpl/${runTag}`)
if (!(await evaluate(`(() => {
  const drawer = [...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)
  const button = [...drawer.querySelectorAll('button')].find((b) => b.innerText.trim() === '存为模板')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('save-as-template button missing')
await waitFor(`Boolean([...document.querySelectorAll('.el-message-box')].find((d) => d.offsetParent))`, 10000, 'template name prompt')
await evaluate(`(() => {
  const box = [...document.querySelectorAll('.el-message-box')].find((d) => d.offsetParent)
  const input = box.querySelector('input')
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
  setter.call(input, ${JSON.stringify(templateName)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  const button = [...box.querySelectorAll('button')].find((b) => b.innerText.trim() === '保存模板')
  if (button) button.click()
  return true
})()`)
await waitFor(`document.body.innerText.includes('模板已保存')`, 15000, 'template saved notice')
const templateList = await api(`/api/projects/${projectId}/rule-templates`)
if (!(templateList.data || []).some((item) => item.name === templateName)) {
  throw new Error(`template missing in API: ${JSON.stringify(templateList.data)}`)
}
await setInput('.el-drawer', '路径', '/tpl/changed')
await evaluate(`(() => {
  const drawer = [...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)
  const button = [...drawer.querySelectorAll('button')].find((b) => b.innerText.includes('管理模板'))
  if (button) button.click()
  return true
})()`)
await waitFor(`Boolean([...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)?.innerText.includes(${JSON.stringify(templateName)}))`, 10000, 'template manager row')
if (!(await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)
  const row = [...dialog.querySelectorAll('tbody tr')].find((tr) => tr.innerText.includes(${JSON.stringify(templateName)}))
  const button = row && [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '应用')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('template apply button missing')
await new Promise((resolve) => setTimeout(resolve, 500))
const applied = await drawerInputValues(['路径'])
if (applied['路径'] !== `/tpl/${runTag}`) {
  throw new Error(`template not applied: ${JSON.stringify(applied)}`)
}
result.template = { name: templateName, appliedPath: applied['路径'] }
await shot('03b-template-applied')

console.error('step: edit template and review versions')
const renamedTemplate = `${templateName} v2`
if (!(await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)
  const row = dialog && [...dialog.querySelectorAll('tbody tr')].find((tr) => tr.innerText.includes(${JSON.stringify(templateName)}))
  const button = row && [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '编辑')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('template edit button missing')
await waitFor(`[...document.querySelectorAll('.el-dialog')].some((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('编辑模板'))`, 10000, 'template edit dialog')
await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('编辑模板'))
  const input = dialog.querySelector('input')
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
  setter.call(input, ${JSON.stringify(renamedTemplate)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return true
})()`)
if (!(await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('编辑模板'))
  const button = [...dialog.querySelectorAll('button')].find((b) => b.innerText.trim() === '保存')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('template edit save button missing')
await waitFor(`document.body.innerText.includes('模板已更新')`, 15000, 'template updated notice')
await waitFor(`![...document.querySelectorAll('.el-dialog')].some((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('编辑模板'))`, 10000, 'edit dialog closed')
await waitFor(`Boolean([...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)?.innerText.includes(${JSON.stringify(renamedTemplate)}))`, 15000, 'renamed template row')
if (!(await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)
  const row = dialog && [...dialog.querySelectorAll('tbody tr')].find((tr) => tr.innerText.includes(${JSON.stringify(renamedTemplate)}))
  const button = row && [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '版本')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('template versions button missing')
await waitFor(`[...document.querySelectorAll('.el-dialog')].some((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('版本历史'))`, 10000, 'template versions dialog')
await new Promise((resolve) => setTimeout(resolve, 500))
result.templateVersions = await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('版本历史'))
  const rows = [...dialog.querySelectorAll('tbody tr')].map((tr) => tr.innerText)
  return { count: rows.length, rows }
})()`)
if (result.templateVersions.count !== 2) {
  throw new Error(`expected 2 template versions: ${JSON.stringify(result.templateVersions)}`)
}
if (!result.templateVersions.rows.some((row) => row.includes('创建模板'))
  || !result.templateVersions.rows.some((row) => row.includes('更新模板'))) {
  throw new Error(`template version summaries missing: ${JSON.stringify(result.templateVersions)}`)
}
await shot('03c-template-versions')
await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('版本历史'))
  dialog.querySelector('.el-dialog__headerbtn')?.click()
  return true
})()`)
await waitFor(`![...document.querySelectorAll('.el-dialog')].some((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('版本历史'))`, 10000, 'versions dialog closed')
const allTemplates = await api(`/api/projects/${projectId}/rule-templates`)
const renamedRow = (allTemplates.data || []).find((item) => item.name === renamedTemplate)
if (!renamedRow) throw new Error('renamed template missing in API')
result.templateVersions.api = (await api(`/api/projects/${projectId}/rule-templates/${renamedRow.id}/versions`)).data

console.error('step: METHOD log -> rule')
await goto(`${scoped}/logs`)
await waitFor(`document.body.innerText.includes(${JSON.stringify(methodClass)})`, 20000, 'method log row')
if (!(await clickRowButton(methodClass, '定位'))) throw new Error('method log detail button missing')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent))`, 10000, 'method detail drawer')
await waitFor(`document.body.innerText.includes('存为规则')`, 10000, 'method save-as-rule button')
if (!(await clickDrawerButton('存为规则'))) throw new Error('method save-as-rule click failed')
await waitFor(`location.pathname.endsWith('/method-rules')`, 10000, 'method rules route')
await waitFor(`Boolean([...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent))`, 10000, 'method prefill dialog')
await new Promise((resolve) => setTimeout(resolve, 500))
result.methodPrefill = await containerInputValues('.el-dialog', ['类名', '方法名', '匹配值'])
if (result.methodPrefill['类名'] !== methodClass) {
  throw new Error(`method class not prefilled: ${JSON.stringify(result.methodPrefill)}`)
}
if (result.methodPrefill['方法名'] !== 'load') {
  throw new Error(`method name not prefilled: ${JSON.stringify(result.methodPrefill)}`)
}
if (!String(result.methodPrefill['匹配值'] || '').includes('"abc"')) {
  throw new Error(`method args not prefilled: ${JSON.stringify(result.methodPrefill)}`)
}
await shot('04-method-prefilled')

console.error('step: save and reuse a METHOD template')
const methodTemplateName = `MTpl ${runTag}`
if (!(await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)
  const button = dialog && [...dialog.querySelectorAll('button')].find((b) => b.innerText.trim() === '存为模板')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('method save-as-template button missing')
await waitFor(`Boolean([...document.querySelectorAll('.el-message-box')].find((d) => d.offsetParent))`, 10000, 'method template prompt')
await evaluate(`(() => {
  const box = [...document.querySelectorAll('.el-message-box')].find((d) => d.offsetParent)
  const input = box.querySelector('input')
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
  setter.call(input, ${JSON.stringify(methodTemplateName)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  const button = [...box.querySelectorAll('button')].find((b) => b.innerText.trim() === '保存模板')
  if (button) button.click()
  return true
})()`)
await waitFor(`document.body.innerText.includes('模板已保存')`, 15000, 'method template saved notice')
const methodTemplates = await api(`/api/projects/${projectId}/rule-templates`)
const savedMethodTemplate = (methodTemplates.data || [])
  .find((item) => item.name === methodTemplateName && item.resourceType === 'METHOD')
if (!savedMethodTemplate) {
  throw new Error(`method template missing in API: ${JSON.stringify(methodTemplates.data)}`)
}
await setInput('.el-dialog', '方法名', 'changed')
await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent)
  const button = dialog && [...dialog.querySelectorAll('button')].find((b) => b.innerText.includes('管理模板'))
  if (button) button.click()
  return true
})()`)
await waitFor(`[...document.querySelectorAll('.el-dialog')].some((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('方法规则模板'))`, 10000, 'method template manager')
if (!(await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.offsetParent && (d.querySelector('.el-dialog__title')?.innerText || '').includes('方法规则模板'))
  const row = dialog && [...dialog.querySelectorAll('tbody tr')].find((tr) => tr.innerText.includes(${JSON.stringify(methodTemplateName)}))
  const button = row && [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '应用')
  if (!button) return false
  button.click()
  return true
})()`))) throw new Error('method template apply button missing')
await new Promise((resolve) => setTimeout(resolve, 500))
const methodApplied = await containerInputValues('.el-dialog', ['方法名'])
if (methodApplied['方法名'] !== 'load') {
  throw new Error(`method template not applied: ${JSON.stringify(methodApplied)}`)
}
result.methodTemplate = { name: methodTemplateName, appliedMethodName: methodApplied['方法名'] }
await shot('05-method-template-applied')

console.log(JSON.stringify(result, null, 2))
console.log('P1 usability UI smoke passed')
ws.close()
process.exit(0)
