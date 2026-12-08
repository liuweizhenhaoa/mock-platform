import fs from 'node:fs'

// P0-9 UI smoke: expiry defaults, active panel, versions, conflicts, activity,
// log owner quick actions and recycle-restore. Requires a prepared project whose
// seeded /p09/ui-conflict rule is owned by another actor (see runbook below).
//
//   UI_APP=http://127.0.0.1:4177 UI_PROJECT_CODE=... UI_PROJECT_ID=... UI_ENV_CODE=dev
//
const cdp = process.env.UI_CDP || 'http://127.0.0.1:9224'
const app = process.env.UI_APP || 'http://127.0.0.1:4177'
const projectCode = process.env.UI_PROJECT_CODE
const projectId = process.env.UI_PROJECT_ID
const envCode = process.env.UI_ENV_CODE || 'dev'
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-p09-shots'
if (!projectCode || !projectId) throw new Error('UI_PROJECT_CODE and UI_PROJECT_ID are required')
fs.mkdirSync(shotDir, { recursive: true })

const targets = await (await fetch(`${cdp}/json/list`)).json()
const page = targets.find((t) => t.type === 'page')
if (!page) throw new Error('no CDP page target')

const ws = new WebSocket(page.webSocketDebuggerUrl)
let nextId = 1
const pending = new Map()
ws.onmessage = (event) => {
  const msg = JSON.parse(event.data)
  if (process.env.DEBUG_CDP) console.error('CDP recv', msg.id)
  if (msg.id && pending.has(msg.id)) {
    const { resolve, reject } = pending.get(msg.id)
    pending.delete(msg.id)
    msg.error ? reject(new Error(JSON.stringify(msg.error))) : resolve(msg.result)
  }
}
await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject })

function send(method, params = {}) {
  const id = nextId++
  if (process.env.DEBUG_CDP) console.error('CDP send', id, method)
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

async function clickButton(scopeExpression, text) {
  return evaluate(`(() => {
    const scope = ${scopeExpression} || document
    const button = [...scope.querySelectorAll('button')].find((b) => b.innerText.trim().includes(${JSON.stringify(text)}))
    if (!button) return false
    button.click()
    return true
  })()`)
}

async function clickButtonMatching(scopeExpression, patternSource) {
  return evaluate(`(() => {
    const scope = ${scopeExpression} || document
    const pattern = new RegExp(${JSON.stringify(patternSource)})
    const button = [...scope.querySelectorAll('button')].find((b) => pattern.test(b.innerText.trim()))
    if (!button) return false
    button.click()
    return true
  })()`)
}

async function clickRowButton(ruleName, text) {
  return evaluate(`(() => {
    const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
      .find((tr) => tr.innerText.includes(${JSON.stringify(ruleName)}))
    if (!row) return false
    const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim().includes(${JSON.stringify(text)}))
    if (!button) return false
    button.click()
    return true
  })()`)
}

// Row actions collapsed into the 更多 dropdown; open it and pick an item.
async function openRowMenu(ruleName) {
  const opened = await evaluate(`(() => {
    const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
      .find((tr) => tr.innerText.includes(${JSON.stringify(ruleName)}))
    if (!row) return false
    const button = [...row.querySelectorAll('button')].find((b) => b.innerText.trim() === '更多')
    if (!button) return false
    button.click()
    return true
  })()`)
  if (!opened) return []
  await waitFor(`[...document.querySelectorAll('.el-dropdown-menu .el-dropdown-menu__item')].some((i) => i.offsetParent)`, 10000, 'row menu')
  return evaluate(`[...document.querySelectorAll('.el-dropdown-menu .el-dropdown-menu__item')]
    .filter((i) => i.offsetParent).map((i) => i.innerText.trim())`)
}

async function clickRowMenuItem(ruleName, text) {
  const items = await openRowMenu(ruleName)
  if (!items.some((item) => item.includes(text))) return false
  return evaluate(`(() => {
    const item = [...document.querySelectorAll('.el-dropdown-menu .el-dropdown-menu__item')]
      .find((i) => i.offsetParent && i.innerText.includes(${JSON.stringify(text)}))
    if (!item) return false
    item.click()
    return true
  })()`)
}

// Low-frequency columns live behind 列设置; enable one by its checkbox label.
async function enableColumn(label) {
  await evaluate(`(() => {
    const button = [...document.querySelectorAll('button')].find((b) => b.innerText.trim() === '列设置')
    button?.click()
    return Boolean(button)
  })()`)
  await waitFor(`Boolean([...document.querySelectorAll('.el-popover')].find((p) => p.offsetParent))`, 10000, 'column popover')
  const clicked = await evaluate(`(() => {
    const pop = [...document.querySelectorAll('.el-popover')].find((p) => p.offsetParent)
    const checkbox = [...pop.querySelectorAll('.el-checkbox')].find((c) => c.innerText.trim() === ${JSON.stringify(label)})
    checkbox?.click()
    return Boolean(checkbox)
  })()`)
  if (!clicked) throw new Error(`column checkbox not found: ${label}`)
  await evaluate(`document.body.click()`)
  await waitFor(`document.body.innerText.includes(${JSON.stringify(label)})`, 10000, `column ${label}`)
}

const runTag = process.env.UI_RUN_TAG || Date.now().toString().slice(-6)
const createdName = `UI 新建规则 ${runTag}`
const conflictName = `UI 冲突规则 ${runTag}`
const scoped = `/p/${projectCode}/e/${envCode}`
const result = {}

await send('Page.enable')
await send('Runtime.enable')
await send('Emulation.setDeviceMetricsOverride', {
  width: 1280, height: 800, deviceScaleFactor: 1, mobile: false
})

console.error('step: login')
await goto('/')
result.login = await evaluate(`(async () => {
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username: 'admin', password: 'admin123' })
  })
  const text = await response.text()
  localStorage.setItem('mock.projectId', '${projectId}')
  return { status: response.status, body: text }
})()`)
if (result.login.status !== 200) throw new Error(`login failed: ${JSON.stringify(result.login)}`)

console.error('step: rule list')
// 1. Rule list exposes Owner / 有效期 and keeps the foreign rule visible.
await goto(`${scoped}/http-rules`)
await waitFor(`document.body.innerText.includes('他人规则')`, 20000, 'http rules loaded')
await enableColumn('Owner')
await enableColumn('有效期至')
result.list = await evaluate(`(() => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .find((tr) => tr.innerText.includes('他人规则'))
  return {
    hasOwnerColumn: document.body.innerText.includes('Owner'),
    hasExpiryColumn: document.body.innerText.includes('有效期至'),
    rowText: row?.innerText || '',
    hasMoreButton: [...(row?.querySelectorAll('button') || [])].some((b) => b.innerText.trim() === '更多'),
    widthOk: document.documentElement.scrollWidth <= document.documentElement.clientWidth
  }
})()`)
if (!result.list.hasOwnerColumn || !result.list.hasExpiryColumn) throw new Error('owner/expiry columns missing')
if (!result.list.rowText.includes('other-user')) throw new Error(`foreign owner not shown: ${result.list.rowText}`)
if (!result.list.hasMoreButton) throw new Error('row action menu missing')
result.list.menuItems = await openRowMenu('他人规则')
if (!result.list.menuItems.includes('版本')) throw new Error(`version action missing: ${JSON.stringify(result.list.menuItems)}`)
await evaluate('document.body.click()')
await shot('01-http-rules')

console.error('step: create rule')
// 2. Create a rule from the UI and confirm the 24h default expiry.
await clickButton(`document.querySelector('.page')`, '新建规则')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent))`, 10000, 'create drawer')
result.createDefaults = await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const expiryItem = [...drawer.querySelectorAll('.el-form-item')]
    .find((item) => (item.querySelector('label')?.innerText || '').includes('有效期'))
  const text = drawer.textContent || ''
  return {
    expiryText: expiryItem?.innerText || '',
    semantics: text.includes('404 NO_RULE') && text.includes('不会回落真实接口')
  }
})()`)
if (!result.createDefaults.expiryText.includes('24 小时')) {
  throw new Error(`default expiry not 24h: ${result.createDefaults.expiryText}`)
}
if (!result.createDefaults.semantics) throw new Error('expiry semantics hint missing')

await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const inputFor = (label) => {
    const item = [...drawer.querySelectorAll('.el-form-item')]
      .find((node) => (node.querySelector('label')?.innerText || '').includes(label))
    return item?.querySelector('input')
  }
  const set = (input, value) => {
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
    setter.call(input, value)
    input.dispatchEvent(new Event('input', { bubbles: true }))
    input.dispatchEvent(new Event('change', { bubbles: true }))
  }
  set(inputFor('规则名称'), '${createdName}')
  set(inputFor('路径'), '/p09/ui-created')
  return true
})()`)
await clickButton(`document.querySelector('.el-drawer__footer')`, '保存')
await waitFor(`![...document.querySelectorAll('.el-drawer')].some((d) => d.offsetParent)`, 15000, 'drawer closed after save')
await waitFor(`document.body.innerText.includes('${createdName}')`, 15000, 'new rule row')
result.created = await evaluate(`(() => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .find((tr) => tr.innerText.includes('${createdName}'))
  return { text: row?.innerText || '', permanent: row?.innerText.includes('永久') || false }
})()`)
if (!result.created.text.includes('admin')) throw new Error('created rule owner missing')
if (result.created.permanent) throw new Error('default create should not be permanent')
await shot('02-created-rule')

console.error('step: version history')
// 3. Version history drawer shows v1 and diff/rollback actions.
if (!(await clickRowMenuItem(createdName, '版本'))) throw new Error('version action not clickable')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)) && document.body.innerText.includes('版本历史')`, 10000, 'history drawer')
await waitFor(`([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)?.querySelectorAll('.el-table__body-wrapper tbody tr').length || 0) > 0`, 10000, 'version rows')
result.history = await evaluate(`(() => {
  const drawer = [...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)
  return {
    versions: drawer.querySelectorAll('.el-table__body-wrapper tbody tr').length,
    hasDiff: [...drawer.querySelectorAll('button')].some((b) => b.innerText.trim() === '对比'),
    hasRollback: [...drawer.querySelectorAll('button')].some((b) => b.innerText.trim() === '回滚'),
    credentialNote: drawer.innerText.includes('不包含 Token、密码')
  }
})()`)
if (result.history.versions < 1 || !result.history.hasDiff || !result.history.hasRollback) {
  throw new Error(`history drawer incomplete: ${JSON.stringify(result.history)}`)
}
if (!result.history.credentialNote) throw new Error('credential redaction note missing')
await shot('03-version-history')
await evaluate(`[...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)?.querySelector('.el-drawer__close-btn')?.click()`)
await waitFor(`![...document.querySelectorAll('.el-drawer')].some((d) => d.offsetParent)`, 10000, 'history closed')

console.error('step: conflict')
// 4. Conflict with another owner's rule -> dialog with owner and force-create.
await clickButton(`document.querySelector('.page')`, '新建规则')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent))`, 10000, 'conflict create drawer')
await evaluate(`(() => {
  const drawer = document.querySelector('.el-drawer')
  const inputFor = (label) => {
    const item = [...drawer.querySelectorAll('.el-form-item')]
      .find((node) => (node.querySelector('label')?.innerText || '').includes(label))
    return item?.querySelector('input')
  }
  const set = (input, value) => {
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
    setter.call(input, value)
    input.dispatchEvent(new Event('input', { bubbles: true }))
  }
  set(inputFor('规则名称'), '${conflictName}')
  set(inputFor('路径'), '/p09/ui-conflict')
  return true
})()`)
await clickButton(`document.querySelector('.el-drawer__footer')`, '保存')
await waitFor(`Boolean(document.querySelector('.el-message-box')?.offsetParent) || document.body.innerText.includes('与已有规则冲突')`, 15000, 'conflict dialog')
result.conflict = await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.innerText.includes('与已有规则冲突'))
  const text = dialog?.innerText || ''
  return {
    shown: Boolean(dialog),
    owner: text.includes('other-user'),
    rule: text.includes('他人规则'),
    hasView: [...(dialog?.querySelectorAll('button') || [])].some((b) => b.innerText.trim() === '查看'),
    hasForce: [...(dialog?.querySelectorAll('button') || [])].some((b) => b.innerText.includes('仍然创建'))
  }
})()`)
if (!result.conflict.shown || !result.conflict.owner || !result.conflict.rule) {
  throw new Error(`conflict dialog incomplete: ${JSON.stringify(result.conflict)}`)
}
if (!result.conflict.hasView || !result.conflict.hasForce) throw new Error('conflict actions missing')
await shot('04-conflict-dialog')
await clickButton(`document.querySelector('.el-dialog')`, '仍然创建')
await waitFor(`!document.body.innerText.includes('与已有规则冲突')`, 15000, 'conflict resolved')
await waitFor(`document.body.innerText.includes('${conflictName}')`, 15000, 'forced rule row')

console.error('step: disable notice')
// 5. Disable-notification semantics + undo by re-enabling the switch.
result.disable = await evaluate(`(async () => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .find((tr) => tr.innerText.includes('${createdName}'))
  const toggle = row?.querySelector('.el-switch')
  if (!toggle) return { clicked: false }
  toggle.click()
  return { clicked: true }
})()`)
if (!result.disable.clicked) throw new Error('rule switch not found')
await waitFor(`[...document.querySelectorAll('.el-notification, .el-message')].some((n) => n.innerText.includes('404 NO_RULE'))`, 15000, 'disable notification')
result.disable.notice = await evaluate(`[...document.querySelectorAll('.el-notification, .el-message')]
  .map((n) => n.innerText).find((t) => t.includes('404 NO_RULE')) || ''`)
result.disable.mentionsNoFallback = result.disable.notice.includes('不会回落真实接口')
await shot('05-disable-notice')
await evaluate(`(() => {
  const row = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
    .find((tr) => tr.innerText.includes('${createdName}'))
  row?.querySelector('.el-switch')?.click()
  return true
})()`)
await new Promise((r) => setTimeout(r, 800))

console.error('step: active panel')
// 6. Active panel: owner/not-mine context, renew dialog and emergency-stop count.
await goto(`${scoped}/active-rules`)
await waitFor(`document.body.innerText.includes('生效中的 Mock')`, 20000, 'active panel')
await enableColumn('最近命中')
result.active = await evaluate(`(() => ({
  rows: document.querySelectorAll('.el-table__body-wrapper tbody tr').length,
  hasOwner: document.body.innerText.includes('other-user'),
  hasLastHit: document.body.innerText.includes('最近命中'),
  hasRemaining: document.body.innerText.includes('剩余有效期'),
  stopButton: [...document.querySelectorAll('button')].find((b) => b.innerText.includes('环境应急全停'))?.innerText || ''
}))()`)
if (!result.active.rows || !result.active.hasOwner || !result.active.hasLastHit) {
  throw new Error(`active panel incomplete: ${JSON.stringify(result.active)}`)
}
if (!(await clickRowMenuItem('他人规则', '续期'))) throw new Error('renew action not clickable')
await waitFor(`Boolean(document.querySelector('.el-dialog')) && document.body.innerText.includes('1 小时')`, 10000, 'renew dialog')
result.renew = await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.innerText.includes('1 小时'))
  const options = [...dialog.querySelectorAll('.el-radio')].map((r) => r.innerText.trim())
  return { options, modes: ['1 小时', '1 天', '7 天', '永久'].every((m) => options.includes(m)) }
})()`)
if (!result.renew.modes) throw new Error(`renew options incomplete: ${JSON.stringify(result.renew.options)}`)
await evaluate(`(() => {
  const dialog = [...document.querySelectorAll('.el-dialog')].find((d) => d.innerText.includes('1 小时'))
  const target = [...dialog.querySelectorAll('.el-radio')].find((r) => r.innerText.includes('1 天'))
  target?.click()
  return true
})()`)
await clickButton(`document.querySelector('.el-dialog')`, '确定续期')
await waitFor(`!document.body.innerText.includes('确定续期')`, 15000, 'renew applied')
await shot('06-active-panel')

await clickButton(`document.querySelector('.page')`, '环境应急全停')
await waitFor(`Boolean(document.querySelector('.el-message-box')?.offsetParent)`, 10000, 'emergency confirm')
result.emergency = await evaluate(`document.querySelector('.el-message-box')?.innerText || ''`)
if (!/将停用当前环境下 \d+ 条生效中的 Mock/.test(result.emergency)) {
  throw new Error(`emergency confirm missing count: ${result.emergency}`)
}
await clickButtonMatching(`document.querySelector('.el-message-box')`, '^(取消|Cancel)$')
await waitFor(`!document.querySelector('.el-message-box')?.offsetParent`, 10000, 'emergency cancelled')

console.error('step: activity')
// 7. Activity feed lists who changed what and exposes filters.
await goto(`${scoped}/activity`)
await waitFor(`document.querySelectorAll('.el-table__body-wrapper tbody tr').length > 0`, 20000, 'activity rows')
result.activity = await evaluate(`(() => {
  const rows = [...document.querySelectorAll('.el-table__body-wrapper tbody tr')]
  return {
    rows: rows.length,
    hasActor: rows.some((tr) => tr.innerText.includes('admin')),
    hasRolledBack: rows.some((tr) => tr.innerText.includes('回滚')),
    filters: document.body.innerText.includes('全部环境') && document.body.innerText.includes('操作类型') && document.body.innerText.includes('资源类型'),
    resourceLabel: rows.some((tr) => tr.innerText.includes('HTTP')),
    widthOk: document.documentElement.scrollWidth <= document.documentElement.clientWidth
  }
})()`)
if (!result.activity.rows || !result.activity.hasActor || !result.activity.filters) {
  throw new Error(`activity page incomplete: ${JSON.stringify(result.activity)}`)
}
if (!result.activity.widthOk) throw new Error('activity page has horizontal scroll')
await shot('07-activity')

console.error('step: log detail')
// 8. Log detail shows the hit rule owner and quick disable/enable actions.
result.hit = await evaluate(`(async () => {
  const response = await fetch('/mock/${projectCode}/p09/ui-conflict', { headers: { 'X-Mock-Env': '${envCode}' } })
  return { status: response.status, trace: response.headers.get('x-mock-trace-id') }
})()`)
if (result.hit.status !== 200 || !result.hit.trace) throw new Error(`hit failed: ${JSON.stringify(result.hit)}`)
await goto(`${scoped}/logs?traceId=${result.hit.trace}`)
await waitFor(`document.querySelectorAll('.el-table__body-wrapper tbody tr').length > 0`, 20000, 'log rows')
result.logList = await evaluate(`(() => ({
  ownerColumn: document.body.innerText.includes('规则 owner'),
  showsOther: document.body.innerText.includes('other-user')
}))()`)
if (!result.logList.ownerColumn || !result.logList.showsOther) {
  throw new Error(`log owner missing: ${JSON.stringify(result.logList)}`)
}
await clickButton(`document.querySelector('.el-table__body-wrapper tbody tr')`, '定位')
await waitFor(`Boolean([...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)) && document.body.innerText.includes('规则 owner')`, 20000, 'log drawer')
result.logDetail = await evaluate(`(() => {
  const drawer = [...document.querySelectorAll('.el-drawer')].find((d) => d.offsetParent)
  return {
    owner: drawer.innerText.includes('other-user'),
    actions: [...drawer.querySelectorAll('button')].map((b) => b.innerText.trim()).filter(Boolean),
    hasView: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('查看规则')),
    hasStop: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('停用这条规则')),
    hasEnable: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('临时开启 1 小时')),
    hasRequest: [...drawer.querySelectorAll('button')].some((b) => b.innerText.includes('申请停用'))
  }
})()`)
if (!result.logDetail.owner || !result.logDetail.hasView || !result.logDetail.hasStop
  || !result.logDetail.hasEnable || !result.logDetail.hasRequest) {
  throw new Error(`log quick actions incomplete: ${JSON.stringify(result.logDetail)}`)
}
await shot('08-log-detail')

console.error('step: recycle')
// 9. Delete -> recycle bin -> restore (new id), with undo hint on delete.
await goto(`${scoped}/http-rules`)
await waitFor(`document.body.innerText.includes('${createdName}')`, 20000, 'rules for delete')
if (!(await clickRowMenuItem(createdName, '删除'))) throw new Error('delete action not clickable')
await waitFor(`Boolean(document.querySelector('.el-message-box')?.offsetParent)`, 10000, 'delete confirm')
await clickButtonMatching(`document.querySelector('.el-message-box')`, '^(确定|OK)$')
await waitFor(`[...document.querySelectorAll('.el-notification, .el-message')].some((n) => n.innerText.includes('回收站'))`, 15000, 'delete notification')
result.deleteNotice = await evaluate(`[...document.querySelectorAll('.el-notification, .el-message')]
  .map((n) => n.innerText).find((t) => t.includes('回收站')) || ''`)
if (!result.deleteNotice.includes('5 秒内可撤销')) throw new Error(`delete undo hint missing: ${result.deleteNotice}`)

await goto(`${scoped}/recycle`)
await waitFor(`document.body.innerText.includes('${createdName}')`, 20000, 'recycle item')
result.recycle = await evaluate(`(() => ({
  days: document.body.innerText.includes('天'),
  credentialNote: document.body.innerText.includes('凭据') || document.body.innerText.includes('Token')
}))()`)
await clickRowButton(createdName, '恢复')
await waitFor(`Boolean(document.querySelector('.el-message-box')?.offsetParent)`, 10000, 'restore confirm')
result.restoreConfirm = await evaluate(`document.querySelector('.el-message-box')?.innerText || ''`)
if (!result.restoreConfirm.includes('新 ID')) throw new Error(`restore confirm missing new-id note: ${result.restoreConfirm}`)
await clickButtonMatching(`document.querySelector('.el-message-box')`, '^(确定|OK)$')
await waitFor(`!document.body.innerText.includes('${createdName}') || document.body.innerText.includes('暂无数据')`, 20000, 'recycle emptied')
await shot('09-recycle')

console.error('step: final width')
result.width = await evaluate(`({ scrollWidth: document.documentElement.scrollWidth, clientWidth: document.documentElement.clientWidth })`)
if (result.width.scrollWidth > result.width.clientWidth) throw new Error(`horizontal scroll at 1280: ${JSON.stringify(result.width)}`)

console.log(JSON.stringify(result, null, 2))
ws.close()
