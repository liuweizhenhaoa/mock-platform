// P2 visual audit capture against an isolated preview build.
// Usage:
//   UI_APP=http://127.0.0.1:PORT UI_CDP=http://127.0.0.1:PORT \
//   UI_PROJECT=DEMO UI_ENV=dev UI_OUT=evidence/style-refactor/p2 node capture.mjs
import { mkdirSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'

const APP = process.env.UI_APP
const CDP = process.env.UI_CDP
const PROJECT = process.env.UI_PROJECT || 'DEMO'
const ENV = process.env.UI_ENV || 'dev'
const OUT = resolve(process.env.UI_OUT || 'evidence/style-refactor/p2')
if (!APP || !CDP) {
  console.error('UI_APP and UI_CDP are required')
  process.exit(1)
}
mkdirSync(OUT, { recursive: true })

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function listPages() {
  const res = await fetch(`${CDP}/json/list`)
  if (!res.ok) throw new Error(`CDP list failed: ${res.status}`)
  return res.json()
}

let page = (await listPages()).find((item) => item.type === 'page')
if (!page) {
  const res = await fetch(`${CDP}/json/new?about:blank`, { method: 'PUT' })
  page = await res.json()
}

const ws = new WebSocket(page.webSocketDebuggerUrl)
await new Promise((res, rej) => {
  ws.onopen = res
  ws.onerror = () => rej(new Error('CDP websocket failed'))
})

let seq = 0
const pending = new Map()
const waiters = new Map()
const issues = []
ws.onmessage = (event) => {
  const msg = JSON.parse(event.data)
  if (msg.id && pending.has(msg.id)) {
    const { resolve: ok, reject } = pending.get(msg.id)
    pending.delete(msg.id)
    if (msg.error) reject(new Error(msg.error.message))
    else ok(msg.result)
    return
  }
  if (msg.method === 'Runtime.exceptionThrown') {
    const detail = msg.params?.exceptionDetails
    issues.push(`exception: ${detail?.exception?.description || detail?.text || 'unknown'}`)
  }
  if (msg.method === 'Runtime.consoleAPICalled' && ['error', 'warning'].includes(msg.params?.type)) {
    const text = (msg.params.args || [])
      .map((arg) => arg.value ?? arg.description ?? '')
      .join(' ')
      .trim()
    if (text) issues.push(`${msg.params.type}: ${text}`)
  }
  if (msg.method && waiters.has(msg.method)) {
    for (const fn of waiters.get(msg.method)) fn(msg.params)
    waiters.delete(msg.method)
  }
}

function send(method, params = {}) {
  const id = ++seq
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject })
    ws.send(JSON.stringify({ id, method, params }))
  })
}

function once(method, timeout = 15000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`timeout ${method}`)), timeout)
    const fn = (params) => {
      clearTimeout(timer)
      resolve(params)
    }
    const list = waiters.get(method) || []
    list.push(fn)
    waiters.set(method, list)
  })
}

async function evaluate(expression) {
  const { result } = await send('Runtime.evaluate', {
    expression,
    returnByValue: true,
    awaitPromise: true
  })
  return result?.value
}

async function goto(path) {
  const loaded = once('Page.loadEventFired')
  await send('Page.navigate', { url: `${APP}${path}` })
  await loaded.catch(() => {})
  for (let i = 0; i < 80; i += 1) {
    const ready = await evaluate(`(() => {
      const page = document.querySelector('.page') || document.querySelector('.pt-shell')
      if (!page) return false
      if (document.querySelector('.el-loading-mask')) return false
      const text = document.body.innerText || ''
      return !text.includes('加载中')
    })()`)
    if (ready) break
    await sleep(250)
  }
  await sleep(600)
}

async function shot(name) {
  const { data } = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  const file = resolve(OUT, name)
  writeFileSync(file, Buffer.from(data, 'base64'))
  console.log(`shot ${file}`)
}

async function viewport(width, height) {
  await send('Emulation.setDeviceMetricsOverride', {
    width,
    height,
    deviceScaleFactor: 1,
    mobile: width < 600
  })
}

async function clickTab(label) {
  const clicked = await evaluate(`(() => {
    const tab = [...document.querySelectorAll('.el-tabs__item')]
      .find((item) => item.innerText.trim().includes(${JSON.stringify(label)}))
    if (!tab) return false
    tab.click()
    return true
  })()`)
  if (clicked) await sleep(700)
  return clicked
}

async function expandFirstRow() {
  const opened = await evaluate(`(() => {
    const row = document.querySelector('.el-table__row')
    if (!row) return false
    row.click()
    return true
  })()`)
  if (!opened) return false
  for (let i = 0; i < 40; i += 1) {
    const visible = await evaluate(`!!document.querySelector('.el-drawer') && document.querySelector('.el-drawer').getBoundingClientRect().width > 0`)
    if (visible) break
    await sleep(200)
  }
  await sleep(700)
  return opened
}

const base = `/p/${PROJECT}/e/${ENV}`

await send('Page.enable')
await send('Runtime.enable')
await viewport(1440, 1000)

await goto(`${base}/overview`)
await shot('overview.png')

await goto(`${base}/logs`)
await shot('logs.png')
if (await expandFirstRow()) {
  await shot('log-detail.png')
  await evaluate(`(() => {
    const body = document.querySelector('.el-drawer__body')
    if (!body) return false
    const target = [...document.querySelectorAll('.el-drawer .pt-sec-head h2')]
      .find((h2) => h2.innerText.includes('diff'))
    if (target) target.scrollIntoView({ block: 'start' })
    else body.scrollTop = body.scrollHeight
    return true
  })()`)
  await sleep(500)
  await shot('log-detail-diff.png')
  await evaluate(`document.querySelector('.el-drawer__close-btn')?.click()`)
  await sleep(400)
}

await goto(`${base}/active-rules`)
await shot('active-rules.png')

await goto(`${base}/mq`)
await shot('mq-publish.png')
if (await clickTab('自动回复规则')) await shot('mq-rules.png')
if (await clickTab('消息记录')) await shot('mq-messages.png')

await goto(`${base}/cache`)
await shot('cache.png')

await goto(`${base}/templates`)
await shot('templates.png')

await goto(`${base}/activity`)
await shot('activity.png')

await goto('/settings')
await shot('settings.png')

await goto(`${base}/http-rules`)
await shot('http-rules.png')

await goto(`${base}/method-rules`)
await shot('method-rules.png')

await goto(`${base}/debug`)
await shot('debug.png')

await goto('/projects')
await shot('projects.png')

await viewport(390, 844)
await goto(`${base}/overview`)
await shot('overview-mobile.png')
await evaluate(`document.querySelector('.nav-toggle')?.click()`)
await sleep(400)
await shot('nav-mobile.png')

await viewport(1024, 900)
await goto(`${base}/mq`)
await shot('mq-tablet.png')

console.log(`\nCONSOLE ISSUES (${issues.length}):`)
for (const issue of issues) console.log(`- ${issue}`)

ws.close()
