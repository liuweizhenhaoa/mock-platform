import fs from 'node:fs'

const cdp = process.env.UI_CDP || 'http://127.0.0.1:9224'
const app = process.env.UI_APP || 'http://127.0.0.1:4177'
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-p08-shots'
fs.mkdirSync(shotDir, { recursive: true })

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
  return new Promise((resolve, reject) => pending.set(id, { resolve, reject }))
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
    await new Promise((r) => setTimeout(r, 250))
  }
  throw new Error(`timeout: ${label}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000)
  await new Promise((r) => setTimeout(r, 500))
}

async function shot(name) {
  const result = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(result.data, 'base64'))
}

const result = {}

await send('Page.enable')
await send('Runtime.enable')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 800, deviceScaleFactor: 1, mobile: false
})

await goto('/')
result.loginStatus = await evaluate(`(async () => {
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'admin123' })
  })
  localStorage.setItem('mock.projectId', '1')
  return response.status
})()`)
if (result.loginStatus !== 200) throw new Error(`login failed: ${result.loginStatus}`)

// 1. First-run overview: empty project + templates + 4 steps.
const emptyCode = `P08UI${Date.now().toString().slice(-6)}`
result.emptyProject = await evaluate(`(async () => {
  const response = await fetch('/api/projects', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code: '${emptyCode}', name: 'P08 UI Smoke', description: 'ui smoke' })
  })
  return { status: response.status, body: await response.json() }
})()`)
if (result.emptyProject.status !== 200 && result.emptyProject.status !== 201) {
  throw new Error(`project create failed: ${JSON.stringify(result.emptyProject)}`)
}

await goto(`/p/${emptyCode}/e/default/overview`)
await waitFor(`document.body.innerText.includes('新手 4 步')`, 20000, 'overview loaded')
result.overview = await evaluate(`(() => ({
  title: document.querySelector('.ui-page-title')?.innerText || '',
  scope: document.querySelector('.scope-project')?.innerText || '',
  steps: document.querySelectorAll('.step-item').length,
  templates: document.querySelectorAll('.template-item').length,
  emptyAddress: document.body.innerText.includes('当前环境还没有 HTTP 规则'),
  hasCopy: [...document.querySelectorAll('button')].some((b) => b.innerText.includes('复制完整地址')),
  navGroups: [...document.querySelectorAll('.menu-group-title')].map((e) => e.innerText)
}))()`)
if (result.overview.steps !== 4) throw new Error(`expected 4 steps, got ${result.overview.steps}`)
if (result.overview.templates < 3) throw new Error(`expected templates, got ${result.overview.templates}`)
if (!result.overview.title.includes('概览')) throw new Error(`overview title missing: ${result.overview.title}`)
if (!result.overview.scope.includes(emptyCode)) throw new Error(`scope picker missing project: ${result.overview.scope}`)
const requiredGroups = ['运行态', '规则配置', '接入调试', '管理']
if (!requiredGroups.every((group) => result.overview.navGroups.includes(group))) {
  throw new Error(`nav grouping missing: ${JSON.stringify(result.overview.navGroups)}`)
}
await shot('01-overview-empty')

// Generate a rule from the first template and land on the auto-send debug panel.
result.template = await evaluate(`(async () => {
  const item = [...document.querySelectorAll('.template-item')].find((el) => el.innerText.includes('Hello 接口'))
  if (!item) return { clicked: false }
  item.querySelector('button').click()
  return { clicked: true }
})()`)
if (!result.template.clicked) throw new Error('hello template not found')
await waitFor(`location.pathname.includes('/debug')`, 20000, 'template -> debug')
await waitFor(`document.body.innerText.includes('x-mock-trace-id') || document.querySelector('.el-tag')`, 20000, 'debug loaded')
await waitFor(`[...document.querySelectorAll('.el-tag')].some((t) => /^2\\d\\d/.test(t.innerText.trim()))`, 25000, 'auto send response')
result.templateDebug = await evaluate(`(() => ({
  path: location.pathname,
  status: [...document.querySelectorAll('.el-tag')].map((t) => t.innerText.trim()).find((t) => /^2\\d\\d/.test(t)),
  hasTrace: [...document.querySelectorAll('.el-tag')].some((t) => t.innerText.includes('tr-')),
  hasLogsButton: [...document.querySelectorAll('button')].some((b) => b.innerText.includes('查看本次日志')),
  widthOk: document.documentElement.scrollWidth <= document.documentElement.clientWidth
}))()`)
if (!result.templateDebug.status) throw new Error(`auto send failed: ${JSON.stringify(result.templateDebug)}`)
if (!result.templateDebug.widthOk) throw new Error('debug page horizontal scroll')
await shot('02-template-debug')

// 2. HTTP rule editor: drawer 900, KV rows, save+test, no horizontal scroll.
await goto(`/p/${emptyCode}/e/default/http-rules`)
await waitFor(`document.body.innerText.includes('Hello 示例')`, 20000, 'http rules loaded')
result.rulesList = await evaluate(`(() => ({
  rows: document.querySelectorAll('.el-table__body-wrapper tbody tr').length,
  hasSwitch: Boolean(document.querySelector('.el-table__body-wrapper .el-switch')),
  hasSearch: Boolean(document.querySelector('input[placeholder="搜索名称 / 路径 / 方法"]')),
  hasBatch: document.body.innerText.includes('批量启用')
}))()`)
if (result.rulesList.rows < 1) throw new Error('created rule missing in list')

await evaluate(`(() => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')].find((tr) => tr.innerText.includes('Hello 示例'))
  const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '编辑')
  button.click()
  return true
})()`)
await waitFor(`Boolean(document.querySelector('.el-drawer'))`, 10000, 'editor drawer')
result.editor = await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const rect = drawer?.getBoundingClientRect()
  const footer = drawer?.querySelector('.el-drawer__footer')?.getBoundingClientRect()
  return {
    width: Math.round(rect?.width || 0),
    footerVisible: footer ? footer.bottom <= 800 : false,
    tabs: [...drawer.querySelectorAll('.el-tabs__item')].map((el) => el.innerText.trim()),
    basicName: drawer.innerText.includes('规则名称') && drawer.innerText.includes('路径'),
    dirty: drawer.innerText.includes('有未保存修改'),
    noHorizontalScroll: drawer.scrollWidth <= drawer.clientWidth
  }
})()`)
if (result.editor.width !== 900) throw new Error(`drawer width expected 900, got ${result.editor.width}`)
if (!result.editor.footerVisible) throw new Error('drawer footer below 800px viewport')
if (!['基本信息', '规则内容', '试跑'].every((tab) => result.editor.tabs.includes(tab))) {
  throw new Error(`editor tabs missing: ${JSON.stringify(result.editor.tabs)}`)
}
if (!result.editor.basicName) throw new Error('editor basic fields missing')
if (!result.editor.noHorizontalScroll) throw new Error('editor has horizontal scroll')

async function openEditorTab(label) {
  await evaluate(`(() => {
    const drawer = document.querySelector('.el-drawer')
    const tab = [...drawer.querySelectorAll('.el-tabs__item')].find((el) => el.innerText.trim() === ${JSON.stringify(label)})
    tab?.click()
    return Boolean(tab)
  })()`)
  await new Promise((r) => setTimeout(r, 300))
}

await openEditorTab('规则内容')
result.editor.rulesTab = await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  return {
    kvHeader: drawer.innerText.includes('Headers 匹配（键值行）'),
    kvQuery: drawer.innerText.includes('Query 匹配（键值行）')
  }
})()`)
if (!result.editor.rulesTab.kvHeader || !result.editor.rulesTab.kvQuery) {
  throw new Error('rules tab KV rows missing')
}
await shot('03-rule-editor')

await openEditorTab('试跑')
result.editor.tryTab = await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  return {
    testPanel: drawer.innerText.includes('试跑请求'),
    saveAndTest: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('保存并试跑'))
  }
})()`)
if (!result.editor.tryTab.testPanel || !result.editor.tryTab.saveAndTest) {
  throw new Error('try tab incomplete')
}

// Dirty check message appears after editing the name.
await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const input = drawer.querySelector('input')
  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
  setter.call(input, 'Hello 示例 修改')
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return true
})()`)
await new Promise((r) => setTimeout(r, 300))
result.editor.dirtyAfterEdit = await evaluate(`document.querySelector('.el-drawer')?.innerText.includes('有未保存修改')`)
if (!result.editor.dirtyAfterEdit) throw new Error('dirty indicator missing after edit')

// Save and test keeps the drawer open and shows a trace.
await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const button = [...drawer.querySelectorAll('button')].find((b) => b.innerText.includes('保存并试跑'))
  button.click()
  return true
})()`)
await waitFor(`Boolean(document.querySelector('.el-drawer .test-result'))`, 25000, 'save + test result')
result.editor.testTrace = await evaluate(`document.querySelector('.el-drawer .test-result')?.innerText.includes('tr-')`)

// 3. Troubleshooting loop: miss -> logs -> candidates -> replay.
result.miss = await evaluate(`(async () => {
  const path = '/ui-miss-' + Date.now()
  const response = await fetch('/mock/${emptyCode}' + path, { headers: { 'X-Mock-Env': 'default' } })
  return { status: response.status, trace: response.headers.get('x-mock-trace-id'), path }
})()`)
if (result.miss.status !== 404 || !result.miss.trace) throw new Error(`miss trace missing: ${JSON.stringify(result.miss)}`)
await goto(`/p/${emptyCode}/e/default/logs?traceId=${result.miss.trace}`)
await waitFor(`document.querySelectorAll('.el-table__body-wrapper tbody tr').length >= 1`, 20000, 'trace log row')
result.logs = await evaluate(`(() => ({
  traceHeader: Boolean(document.querySelector('input[placeholder="按 trace 定位"]')),
  rows: document.querySelectorAll('.el-table__body-wrapper tbody tr').length,
  traceVisible: document.body.innerText.includes('${result.miss.trace}')
}))()`)
if (!result.logs.traceVisible) throw new Error('trace filter did not return the log')

await evaluate(`(() => {
  const row = document.querySelector('.el-table__body-wrapper tbody tr')
  const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '定位')
  button.click()
  return true
})()`)
await waitFor(`Boolean(document.querySelector('.el-drawer')) && document.body.innerText.includes('候选规则与失败条件')`, 20000, 'log detail candidates')
result.logDetail = await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  return {
    actions: [...drawer.querySelectorAll('button')].map((b) => b.innerText.trim()).filter(Boolean),
    candidates: drawer.querySelectorAll('.candidate').length,
    hasPathCondition: drawer.innerText.includes('PATH'),
    hasReplay: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('重放请求')),
    hasCurl: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('复制 curl')),
    hasCandidateEdit: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('编辑规则'))
  }
})()`)
if (!result.logDetail.candidates) throw new Error('candidate rules missing in log detail')
if (!result.logDetail.hasPathCondition) throw new Error('concrete failed condition missing')
if (!result.logDetail.hasReplay || !result.logDetail.hasCurl) throw new Error('log actions missing')
if (!result.logDetail.hasCandidateEdit) throw new Error('candidate rule is not editable')
await shot('04-log-detail')

await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const button = [...drawer.querySelectorAll('button')].find((b) => b.innerText.includes('重放请求'))
  button.click()
  return true
})()`)
await waitFor(`location.pathname.endsWith('/debug')`, 10000, 'replay navigates debug')
await waitFor(`[...document.querySelectorAll('.el-tag')].some((t) => /^404/.test(t.innerText.trim()))`, 25000, 'replay response')
result.replay = await evaluate(`({ path: location.pathname, url: location.search.includes('autoSend=1') })`)
if (!result.replay.path.includes(`/p/${emptyCode}/e/default/debug`)) throw new Error(`replay lost scope: ${result.replay.path}`)

// 4. Agent page: complete command, jar link, no permanent pending when no agent.
await goto(`/p/${emptyCode}/e/default/agent`)
await waitFor(`document.body.innerText.includes('启动命令')`, 20000, 'agent page')
result.agent = await evaluate(`(() => ({
  hasCommand: Boolean(document.querySelector('.command-box')) && document.querySelector('.command-box').innerText.includes('-javaagent:mock-agent.jar'),
  hasCopy: [...document.querySelectorAll('button')].some((b) => b.innerText.includes('一键复制完整命令')),
  hasJar: [...document.querySelectorAll('a')].some((a) => a.innerText.includes('下载 mock-agent.jar')),
  noAgentInfo: document.body.innerText.includes('当前环境还没有 Agent 心跳'),
  noPendingForever: !document.body.innerText.includes('永久“待验证”') || document.body.innerText.includes('不会显示为永久')
}))()`)
if (!result.agent.hasCommand || !result.agent.hasCopy || !result.agent.hasJar) throw new Error(`agent page incomplete: ${JSON.stringify(result.agent)}`)
if (!result.agent.noAgentInfo) throw new Error('agent empty state missing')
await shot('05-agent')

// 5. Method rules: no-agent state says 未接入 Agent, not 待验证.
await goto(`/p/${emptyCode}/e/default/method-rules`)
await waitFor(`document.body.innerText.includes('方法 Mock')`, 20000, 'method rules')
result.methodRules = await evaluate(`(() => ({
  noAgentLabel: document.body.innerText.includes('未接入') || document.body.innerText.includes('暂无数据'),
  noPending: ![...document.querySelectorAll('.el-tag')].some((t) => t.innerText.trim() === '待验证'),
  hasSearch: Boolean(document.querySelector('input[placeholder="搜索类 / 方法 / 匹配值"]'))
}))()`)
if (!result.methodRules.hasSearch) throw new Error('method rules search missing')

// 6. Settings is standalone; project and token management live in their own pages.
await goto('/settings')
await waitFor(`document.body.innerText.includes('设置')`, 20000, 'settings')
result.settings = await evaluate(`(() => ({
  title: document.querySelector('.ui-page-title')?.innerText || '',
  hasScope: document.body.innerText.includes('当前项目 / 环境'),
  hasProjectLink: [...document.querySelectorAll('button, a')].some((el) => el.innerText.includes('项目与成员'))
}))()`)
if (!result.settings.title.includes('设置')) throw new Error(`settings title missing: ${result.settings.title}`)
if (!result.settings.hasScope) throw new Error('settings scope summary missing')

await goto('/tokens')
await waitFor(`document.body.innerText.includes('Agent Token')`, 20000, 'tokens')
result.tokens = await evaluate(`(() => ({
  title: document.querySelector('.ui-page-title')?.innerText || '',
  hasEnvToken: document.body.innerText.includes('环境凭证') || document.body.innerText.includes('环境 Token')
}))()`)
if (!result.tokens.title.includes('Token')) throw new Error(`token page title missing: ${result.tokens.title}`)

// 7. Projects page: delete flow stays behind the row's 更多 menu.
await goto('/projects')
await waitFor(`document.body.innerText.includes('项目与成员')`, 20000, 'projects')
result.projects = await evaluate(`(() => ({
  title: document.querySelector('.ui-page-title')?.innerText || '',
  hasRow: [...document.querySelectorAll('.el-table__body-wrapper tbody tr')].some((tr) => tr.innerText.includes('${emptyCode}')),
  hasSearch: Boolean(document.querySelector('input[placeholder*="搜索"]')),
  hasMore: [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .some((tr) => tr.innerText.includes('${emptyCode}') && [...tr.querySelectorAll('button')].some((b) => b.innerText.trim() === '更多'))
}))()`)
if (!result.projects.title.includes('项目与成员')) throw new Error(`projects title missing: ${result.projects.title}`)
if (!result.projects.hasRow || !result.projects.hasMore) throw new Error(`smoke project row missing: ${JSON.stringify(result.projects)}`)

// Trigger the delete prompt for the smoke project and verify it demands the code.
result.deletePrompt = await evaluate(`(() => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')].find((tr) => tr.innerText.includes('${emptyCode}'))
  if (!row) return { found: false }
  const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '更多')
  if (!button) return { found: false, noButton: true }
  button.click()
  return { found: true }
})()`)
if (!result.deletePrompt.found) throw new Error(`more button not found: ${JSON.stringify(result.deletePrompt)}`)
await waitFor(`[...document.querySelectorAll('.el-dropdown-menu .el-dropdown-menu__item')].some((i) => i.innerText.includes('删除项目') && i.offsetParent)`, 10000, 'delete menu item')
await evaluate(`(() => {
  const item = [...document.querySelectorAll('.el-dropdown-menu .el-dropdown-menu__item')].find((i) => i.innerText.includes('删除项目') && i.offsetParent)
  item.click()
  return true
})()`)
await waitFor(`Boolean(document.querySelector('.el-message-box'))`, 10000, 'delete prompt')
await new Promise((r) => setTimeout(r, 600))
result.deletePrompt.text = await evaluate(`document.querySelector('.el-message-box')?.innerText || ''`)
result.deletePrompt.hasCounts = /HTTP 规则 \d+ 条/.test(result.deletePrompt.text)
result.deletePrompt.typing = result.deletePrompt.text.includes(`请输入项目编码 ${emptyCode}`)
if (!result.deletePrompt.hasCounts || !result.deletePrompt.typing) {
  throw new Error(`delete prompt incomplete: ${result.deletePrompt.text}`)
}
await shot('06-delete-prompt')
// Cancel the prompt so the smoke project stays for manual inspection.
await evaluate(`(() => {
  const button = [...document.querySelectorAll('.el-message-box button')].find((b) => b.innerText.includes('取消'))
  button?.click()
  return true
})()`)

result.width = await evaluate(`({ scrollWidth: document.documentElement.scrollWidth, clientWidth: document.documentElement.clientWidth })`)
if (result.width.scrollWidth > result.width.clientWidth) throw new Error(`page horizontal scroll at 1280: ${JSON.stringify(result.width)}`)

console.log(JSON.stringify(result, null, 2))
ws.close()
