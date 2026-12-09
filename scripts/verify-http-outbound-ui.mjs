import fs from 'node:fs'

// Headless acceptance for the outbound HTTP rule UI and the production mock lock.
// Requires an isolated backend/SPA pair and a headless Chrome CDP endpoint:
//   UI_APP=http://127.0.0.1:15174 UI_CDP=http://127.0.0.1:9224 node scripts/verify-http-outbound-ui.mjs

const cdp = process.env.UI_CDP || 'http://127.0.0.1:9224'
const app = process.env.UI_APP
const shotDir = process.env.UI_SHOT_DIR || '/tmp'
const projectCode = process.env.UI_PROJECT || 'DEMO'
const prodEnvCode = process.env.UI_PROD_ENV || 'prod-ui'
const devEnvCode = process.env.UI_DEV_ENV || 'dev'

if (!app) throw new Error('UI_APP is required')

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
    const timer = setTimeout(() => {
      pending.delete(id)
      reject(new Error(`CDP timeout: ${method}`))
    }, 30000)
    pending.set(id, {
      resolve: (value) => { clearTimeout(timer); resolve(value) },
      reject: (error) => { clearTimeout(timer); reject(error) }
    })
  })
}

async function evaluate(expression) {
  const { result, exceptionDetails } = await send('Runtime.evaluate', {
    expression,
    awaitPromise: true,
    returnByValue: true
  })
  if (exceptionDetails) {
    throw new Error(exceptionDetails.exception?.description || exceptionDetails.text)
  }
  return result.value
}

async function waitFor(expression, timeout = 20000, label = 'condition') {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) {
    try {
      if (await evaluate(expression)) return
    } catch (error) {
      // page may still be navigating / re-rendering
    }
    await new Promise((resolve) => setTimeout(resolve, 250))
  }
  throw new Error(`timeout: ${label}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
}

async function shot(name) {
  const { data } = await send('Page.captureScreenshot', { format: 'png' })
  const file = `${shotDir}/${name}.png`
  fs.writeFileSync(file, Buffer.from(data, 'base64'))
  return file
}

function setInput(script) {
  return evaluate(`(() => {
    const setValue = (el, value) => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
      setter.call(el, value)
      el.dispatchEvent(new Event('input', { bubbles: true }))
      el.dispatchEvent(new Event('change', { bubbles: true }))
    }
    ${script}
    return true
  })()`)
}

const formInput = (label) => `(() => {
  const item = [...document.querySelectorAll('.el-form-item')]
    .find((el) => el.innerText.includes(${JSON.stringify(label)}))
  return item?.querySelector('input') || null
})()`

await send('Page.enable')
await send('Runtime.enable')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 800, deviceScaleFactor: 1, mobile: false
})

console.error('step: prepare production environment through the API')
// Relative fetch needs a page origin; opening the SPA also proves the proxy is live.
await goto('/')
await waitFor(`document.body.innerText.includes('本机用户')`, 20000, 'local console entry')
const setup = await evaluate(`(async () => {
  const projects = await (await fetch('/api/projects')).json()
  const project = projects.find((item) => item.code === ${JSON.stringify(projectCode)})
  if (!project) throw new Error('project not found')
  let envs = await (await fetch('/api/projects/' + project.id + '/environments')).json()
  let prod = envs.find((item) => item.code === ${JSON.stringify(prodEnvCode)})
  if (!prod) {
    const response = await fetch('/api/projects/' + project.id + '/environments', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        code: ${JSON.stringify(prodEnvCode)},
        name: '生产验收环境',
        description: 'headless UI acceptance',
        production: true
      })
    })
    if (!response.ok) throw new Error(await response.text())
    prod = await response.json()
    envs = await (await fetch('/api/projects/' + project.id + '/environments')).json()
  }
  if (prod.production !== true) throw new Error('production flag was not stored')
  return { project, prod, envs }
})()`)

const suffix = Date.now().toString(36)
const ruleName = `出站 UI 验收 ${suffix}`
const rulePath = `/api/ui-outbound-${suffix}`

console.error('step: create a targetHost rule from the non-production UI')
await goto(`/p/${projectCode}/e/${devEnvCode}/http-rules`)
await waitFor(`document.body.innerText.includes('HTTP Mock')`, 20000, 'HTTP rules page')
await waitFor(`[...document.querySelectorAll('button')]
  .some((item) => item.innerText.trim() === '新建规则' && !item.disabled)`,
20000, 'enabled create entry')

await evaluate(`(() => {
  const button = [...document.querySelectorAll('button')]
    .find((item) => item.innerText.trim() === '新建规则' && !item.disabled)
  if (!button) throw new Error('enabled 新建规则 button missing')
  button.click()
  return true
})()`)
await waitFor(`Boolean([...document.querySelectorAll('.el-form-item')]
  .find((el) => el.innerText.includes('规则名称'))?.querySelector('input'))`, 15000, 'create editor')

await setInput(`setValue(${formInput('规则名称')}, ${JSON.stringify(ruleName)})`)
await setInput(`setValue(${formInput('路径')}, ${JSON.stringify(rulePath)})`)

await evaluate(`(() => {
  const tab = [...document.querySelectorAll('.el-tabs__item')]
    .find((item) => item.innerText.trim() === '请求匹配')
  if (!tab) throw new Error('请求匹配 tab missing')
  tab.click()
  return true
})()`)
await waitFor(`(() => {
  const item = [...document.querySelectorAll('.el-form-item')]
    .find((el) => el.innerText.includes('目标服务（出站拦截）'))
  return Boolean(item?.querySelector('input'))
})()`, 10000, 'targetHost field')

const targetHostInput = formInput('目标服务（出站拦截）')
// Bracketless IPv6 must be rejected in the browser before the request reaches the backend.
await setInput(`setValue(${targetHostInput}, '::1')`)
await waitFor(`document.body.innerText.includes('IPv6 目标服务需加方括号')`, 10000,
  'bracketed IPv6 validation')
// IPv6 with brackets and a port is accepted by the form.
await setInput(`setValue(${targetHostInput}, '[::1]:8080')`)
await waitFor(`!document.body.innerText.includes('IPv6 目标服务需加方括号')`, 10000,
  'bracketed IPv6 accepted')
// Save a conventional host:port target for the rest of the flow.
await setInput(`setValue(${targetHostInput}, 'api.example.com:8443')`)

await waitFor(`(() => {
  const text = document.querySelector('.editor-savebar')?.innerText || ''
  return text.includes('保存') && !text.includes('已保存')
})()`, 10000, 'save bar')
await evaluate(`(() => {
  const button = [...document.querySelectorAll('.editor-savebar button')]
    .find((item) => item.innerText.trim() === '保存')
  if (!button) throw new Error('save button missing')
  button.click()
  return true
})()`)
await waitFor(`document.body.innerText.includes('保存成功')`, 20000, 'rule save')
await waitFor(`document.body.innerText.includes(${JSON.stringify(ruleName)})`, 15000,
  'rule appears in list')

const savedRule = await evaluate(`(async () => {
  const response = await fetch('/api/projects/' + ${setup.project.id} + '/http-rules?environment=${devEnvCode}')
  const rules = await response.json()
  return rules.find((rule) => rule.name === ${JSON.stringify(ruleName)}) || null
})()`)
if (!savedRule) throw new Error('saved rule not returned by the API')
if (savedRule.targetHost !== 'api.example.com:8443') {
  throw new Error(`unexpected targetHost: ${savedRule.targetHost}`)
}

const listMarker = await evaluate(`(() => {
  const item = [...document.querySelectorAll('.rule-item')]
    .find((row) => row.innerText.includes(${JSON.stringify(ruleName)}))
  if (!item) return null
  return {
    hasOutboundFlag: [...item.querySelectorAll('.rule-flag')]
      .some((flag) => flag.innerText.trim() === '出站'),
    title: [...item.querySelectorAll('.rule-flag')]
      .map((flag) => flag.getAttribute('title')).filter(Boolean)
  }
})()`)
if (!listMarker?.hasOutboundFlag) {
  throw new Error(`outbound marker missing from the rule list: ${JSON.stringify(listMarker)}`)
}
const listShot = await shot('http-outbound-list')

console.error('step: production environment blocks HTTP rule creation')
await goto(`/p/${projectCode}/e/${prodEnvCode}/http-rules`)
await waitFor(`document.body.innerText.includes('生产环境禁止 Mock')`, 20000,
  'production lock alert')
const production = await evaluate(`(() => {
  const buttons = [...document.querySelectorAll('button')]
    .filter((button) => ['新建规则', '新建'].includes(button.innerText.trim()))
  return {
    alert: document.body.innerText.includes('生产环境禁止 Mock'),
    alertText: [...document.querySelectorAll('.el-alert')]
      .map((alert) => alert.innerText.replace(/\\s+/g, ' ').trim())
      .find((text) => text.includes('生产环境禁止 Mock')) || '',
    createButtons: buttons.map((button) => ({
      text: button.innerText.trim(),
      disabled: button.disabled || button.classList.contains('is-disabled')
    })),
    switchExists: Boolean(document.querySelector('.el-switch'))
  }
})()`)
if (!production.alert) throw new Error('production alert missing')
if (!production.createButtons.length) throw new Error('no create buttons found in production')
if (production.createButtons.some((button) => !button.disabled)) {
  throw new Error(`production create entry is enabled: ${JSON.stringify(production.createButtons)}`)
}
const productionShot = await shot('http-outbound-production-lock')

console.error('step: environment list shows the production badge')
await goto('/projects')
await waitFor(`document.body.innerText.includes('项目与成员')`, 20000, 'projects page')
await waitFor(`[...document.querySelectorAll('.project-card')]
  .some((item) => item.innerText.includes(${JSON.stringify(projectCode)}))`,
20000, 'project cards')
await evaluate(`(() => {
  const card = [...document.querySelectorAll('.project-card')]
    .find((item) => item.innerText.includes(${JSON.stringify(projectCode)}))
  if (!card) throw new Error('project card missing')
  const button = [...card.querySelectorAll('button')]
    .find((item) => item.innerText.trim() === '环境')
  if (!button) throw new Error('环境 button missing')
  button.click()
  return true
})()`)
await waitFor(`[...document.querySelectorAll('.el-dialog .el-table__body tr')]
  .some((row) => row.innerText.includes(${JSON.stringify(prodEnvCode)}))`,
15000, 'environment dialog row')
const badge = await evaluate(`(() => {
  const rows = [...document.querySelectorAll('.el-dialog .el-table__body tr')]
  const row = rows.find((item) => item.innerText.includes(${JSON.stringify(prodEnvCode)}))
  return {
    row: row?.innerText.replace(/\\s+/g, ' ').trim() || '',
    hasProductionBadge: Boolean(row && row.innerText.includes('生产 · 禁止 Mock'))
  }
})()`)
if (!badge.hasProductionBadge) {
  throw new Error(`production badge missing from environment row: ${JSON.stringify(badge)}`)
}
const environmentShot = await shot('http-outbound-environment-badge')

console.log(JSON.stringify({
  rule: { id: savedRule.id, name: savedRule.name, targetHost: savedRule.targetHost },
  listMarker,
  production,
  badge,
  screenshots: {
    list: listShot,
    production: productionShot,
    environment: environmentShot
  }
}, null, 2))

ws.close()
