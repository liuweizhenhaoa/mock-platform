import fs from 'node:fs'

// First-screen entry smoke for both operating modes.
//   UI_MODE=local  -> no login screen, fixed 本机用户 identity
//   UI_MODE=auth   -> root redirects to /login, then the console opens after login
//
// Requires a preview server backed by the matching isolated backend and a headless
// Chrome with --remote-debugging-port (default 9224).

const cdp = process.env.UI_CDP || 'http://127.0.0.1:9224'
const app = process.env.UI_APP
const mode = process.env.UI_MODE || 'auth'
const username = process.env.UI_USER || 'admin'
const password = process.env.UI_PASSWORD || 'admin123'
const shotPath = process.env.UI_SHOT || `/tmp/mock-entry-${mode}.png`

if (!app) throw new Error('UI_APP is required')
if (!['local', 'auth'].includes(mode)) throw new Error(`unknown UI_MODE: ${mode}`)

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
    } catch (e) {
      // page may still be navigating
    }
    await new Promise((r) => setTimeout(r, 250))
  }
  throw new Error(`timeout: ${label}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
}

async function shot(file) {
  const { data } = await send('Page.captureScreenshot', { format: 'png' })
  fs.writeFileSync(file, Buffer.from(data, 'base64'))
}

await send('Page.enable')
await send('Runtime.enable')
await send('Network.enable')
await send('Network.clearBrowserCookies')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 800, deviceScaleFactor: 1, mobile: false
})

const result = { mode }

if (mode === 'local') {
  console.error('step: local entry')
  await goto('/')
  await waitFor(
    `location.pathname !== '/login' && document.body.innerText.includes('本机用户')`,
    20000,
    'local console'
  )
  result.entry = await evaluate(`(() => ({
    path: location.pathname,
    hasLocalBadge: document.body.innerText.includes('本机用户'),
    hasLocalModeTag: document.body.innerText.includes('本机免登录'),
    hasLoginInput: Boolean(document.querySelector('input[placeholder="用户名"]')),
    passwordInputs: document.querySelectorAll('input[type="password"]').length,
    hasConsoleNav: document.body.innerText.includes('HTTP Mock') &&
      document.body.innerText.includes('调用日志')
  }))()`)
  if (result.entry.path === '/login') throw new Error('local mode opened the login page')
  if (!result.entry.hasLocalBadge) throw new Error('local identity badge missing')
  if (!result.entry.hasLocalModeTag) throw new Error('local mode tag missing')
  if (result.entry.passwordInputs || result.entry.hasLoginInput) {
    throw new Error(`local mode still renders login inputs: ${JSON.stringify(result.entry)}`)
  }
  if (!result.entry.hasConsoleNav) throw new Error('console navigation missing')

  console.error('step: local rule list')
  await evaluate(`(async () => {
    const projects = await (await fetch('/api/projects')).json()
    const project = projects[0]
    const envs = await (await fetch('/api/projects/' + project.id + '/environments')).json()
    const env = envs.find((e) => e.isDefault) || envs[0]
    localStorage.setItem('mock.projectId', String(project.id))
    location.href = '/p/' + project.code + '/e/' + env.code + '/http-rules'
  })()`)
  await waitFor(`location.pathname.includes('/http-rules')`, 15000, 'scoped rule list')
  await waitFor(
    `document.querySelectorAll('.el-table__body-wrapper tbody tr').length > 0`,
    20000,
    'rule rows'
  )
  result.rules = await evaluate(`(() => ({
    rows: document.querySelectorAll('.el-table__body-wrapper tbody tr').length,
    hasOwnerLabel: document.body.innerText.includes('本机用户'),
    hasLoginInput: Boolean(document.querySelector('input[placeholder="用户名"]'))
  }))()`)
  if (!result.rules.hasOwnerLabel) throw new Error('local rule owner label missing')
  if (result.rules.hasLoginInput) throw new Error('login input rendered inside local console')
  await shot(shotPath)
} else {
  console.error('step: auth redirect')
  await goto('/')
  await waitFor(`location.pathname === '/login'`, 20000, 'login redirect')
  result.redirect = await evaluate(`(() => ({
    path: location.pathname,
    hasLoginForm: Boolean(document.querySelector('input[placeholder="用户名"]')),
    passwordInputs: document.querySelectorAll('input[type="password"]').length,
    hasLocalBadge: document.body.innerText.includes('本机用户')
  }))()`)
  if (!result.redirect.hasLoginForm || result.redirect.passwordInputs < 1) {
    throw new Error(`login form missing: ${JSON.stringify(result.redirect)}`)
  }
  if (result.redirect.hasLocalBadge) throw new Error('auth login page shows the local badge')

  console.error('step: auth login')
  await evaluate(`(() => {
    const setValue = (el, value) => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
      setter.call(el, value)
      el.dispatchEvent(new Event('input', { bubbles: true }))
      el.dispatchEvent(new Event('change', { bubbles: true }))
    }
    const user = document.querySelector('input[placeholder="用户名"]')
    const pass = document.querySelector('input[placeholder="密码"]')
    setValue(user, ${JSON.stringify(username)})
    setValue(pass, ${JSON.stringify(password)})
    const button = [...document.querySelectorAll('button')].find((b) => b.innerText.trim() === '登录')
    if (!button) throw new Error('login button missing')
    button.click()
    return true
  })()`)
  await waitFor(
    `location.pathname !== '/login' && document.body.innerText.includes(${JSON.stringify(username)})`,
    25000,
    'console after login'
  )
  result.entry = await evaluate(`(() => ({
    path: location.pathname,
    hasUserBadge: document.body.innerText.includes(${JSON.stringify(username)}),
    hasLocalModeTag: document.body.innerText.includes('本机免登录'),
    hasConsoleNav: document.body.innerText.includes('HTTP Mock') &&
      document.body.innerText.includes('调用日志'),
    widthOk: document.documentElement.scrollWidth <= document.documentElement.clientWidth
  }))()`)
  if (!result.entry.hasUserBadge) throw new Error('authenticated user badge missing')
  if (result.entry.hasLocalModeTag) throw new Error('auth console shows the local mode tag')
  if (!result.entry.hasConsoleNav) throw new Error('console navigation missing after login')
  if (!result.entry.widthOk) throw new Error('horizontal scroll after login')
  await shot(shotPath)
}

console.log(JSON.stringify(result, null, 2))
ws.close()
