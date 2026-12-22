import fs from 'node:fs'

// 「按接口」Case workbench CDP assertions. Driven by scripts/ui_frontend_cases_smoke.sh, which
// starts an isolated backend on a random port, seeds one interface with a fallback + a switchable
// Case + a disabled rule, serves the built console with `vite preview` and drives headless Chrome.
// This module only talks to the page.
//
// What it proves, in order: the cards really aggregate by method+path, the switch is a plain rule
// the platform accepts, the created Case is answerable over /mock/, the traffic that request just
// made shows up as 24h hit counts and evidence in the workbench (and links to the log row behind it),
// the SDK catalogue advertises it, and 按规则 still shows the same rule (so nothing new was invented).
//
// Required environment:
//   UI_APP         preview origin, e.g. http://127.0.0.1:4173
//   UI_CDP         Chrome DevTools endpoint
//   UI_PROJECT     seeded project code
//   UI_PROJECT_ID  seeded project id (the console lists rules by id)
//   UI_BASE        platform origin (for the API assertions)
// Optional:
//   UI_CASE_PATH          the interface the fixture seeds, default /api/cases/pay
//   UI_FALLBACK_ID        id of the unconditional fallback rule, for the hit-stats rows
//   UI_DECLINED_ID        id of the switchable Case nobody calls, which must have no stats row
//   UI_SHOT_DIR   screenshot directory
const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const base = process.env.UI_BASE
const projectCode = process.env.UI_PROJECT
const projectId = process.env.UI_PROJECT_ID
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-frontend-cases-shots'

if (!app || !cdp || !base || !projectCode || !projectId) {
  throw new Error('UI_APP, UI_CDP, UI_BASE, UI_PROJECT and UI_PROJECT_ID are required')
}
fs.mkdirSync(shotDir, { recursive: true })

const PATH = process.env.UI_CASE_PATH || '/api/cases/pay'
const results = {}
const failures = []

/**
 * Every live request this gate makes is booked here, so each count the panel has to show is derived from
 * what actually answered rather than typed in by hand. A check that hard-codes 3 hits goes stale the moment
 * the gate learns to send a fourth one, and a stale number reads as a broken page.
 */
const live = []
const deletedRules = new Set()
const book = (entry, path) => {
  live.push({ ...entry, path })
  return live[live.length - 1]
}
const hitsOfRule = (id) => (id == null ? 0 : live.filter((t) => String(t.ruleId) === String(id)).length)
const hitsOnPath = (path) => live.filter((t) => t.path === path && !deletedRules.has(String(t.ruleId))).length
const orphanHitCount = () => live.filter((t) => deletedRules.has(String(t.ruleId))).length
const envHitCount = () => live.length - orphanHitCount()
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

async function waitFor(expression, timeoutMs = 20000, label = expression) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try {
      if (await evaluate(expression)) return
    } catch (error) {
      // The page may still be navigating; retry until the deadline.
    }
    await new Promise((resolve) => setTimeout(resolve, 200))
  }
  throw new Error(`timeout: ${label}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await new Promise((resolve) => setTimeout(resolve, 400))
}

async function shot(name) {
  const image = await send('Page.captureScreenshot', { format: 'png', fromSurface: true })
  fs.writeFileSync(`${shotDir}/${name}.png`, Buffer.from(image.data, 'base64'))
}

function check(label, condition, detail) {
  if (condition) {
    results[label] = typeof detail === 'undefined' ? true : detail
  } else {
    failures.push(`${label}${detail === undefined ? '' : `: ${JSON.stringify(detail)}`}`)
  }
}

// Element Plus binds its inputs through v-model, which listens to the native `input` event; writing
// `.value` alone leaves the component state untouched.
const fillScript = (selector, value) => `(() => {
  const host = document.querySelector('${selector}')
  const input = host && (host.tagName === 'INPUT' || host.tagName === 'TEXTAREA' ? host : host.querySelector('input, textarea'))
  if (!input) return 'missing'
  const proto = input.tagName === 'TEXTAREA' ? HTMLTextAreaElement : HTMLInputElement
  Object.getOwnPropertyDescriptor(proto.prototype, 'value').set.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  input.dispatchEvent(new Event('change', { bubbles: true }))
  return input.value
})()`

const clickScript = (selector) => `(() => {
  const node = document.querySelector('${selector}')
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`

const scope = `/p/${projectCode}/e/dev/http-rules`

const clickCasePick = (name) => evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.querySelector('.case-name')?.innerText.trim() === ${JSON.stringify(name)})
  if (!row) return 'missing'
  const pick = row.querySelector('.case-pick')
  if (!pick) return 'missing pick'
  pick.click()
  return 'clicked'
})()`)

const clickCaseBatchButton = (label) => evaluate(`(() => {
  const bar = document.querySelector('[data-testid="ecw-case-batch"]')
  const button = bar && [...bar.querySelectorAll('button')]
    .find((node) => node.innerText.replace(/\\s+/g, ' ').trim() === ${JSON.stringify(label)})
  if (!button) return 'missing'
  button.click()
  return 'clicked'
})()`)

async function confirmBox(label, expected) {
  await waitFor(`Boolean([...document.querySelectorAll('.el-message-box')].find((node) => node.offsetParent))`, 10000, label)
  const text = await evaluate(`(() => {
    const box = [...document.querySelectorAll('.el-message-box')].find((node) => node.offsetParent)
    return box ? box.innerText.replace(/\\s+/g, ' ').trim() : ''
  })()`)
  if (expected) check(`${label} states the consequence`, expected.test(text), text)
  await evaluate(`(() => {
    const box = [...document.querySelectorAll('.el-message-box')].find((node) => node.offsetParent)
    if (!box) return 'missing'
    const buttons = [...box.querySelectorAll('.el-message-box__btns button')]
    const button = buttons[buttons.length - 1]
    if (!button) return 'missing button'
    button.click()
    return button.innerText.trim()
  })()`)
  await waitFor(`!([...document.querySelectorAll('.el-message-box')].find((node) => node.offsetParent))`, 8000, `${label} closes`)
  return text
}

const fetchPlatformRules = () => evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)})
  if (!res.ok) return { status: res.status, rules: [] }
  const list = await res.json()
  return {
    status: res.status,
    rules: list.map((rule) => ({ id: rule.id, name: rule.name, path: rule.path, enabled: rule.enabled }))
  }
})()`)

await send('Page.enable')
await send('Runtime.enable')
// Headless Chrome starts at 800x600, which is the drawer layout: under 1260px the rule list stays
// hidden until opened and under 1240px the workbench drops its third column. Pin a desktop viewport so
// the assertions describe what a person on a laptop actually sees.
await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false })

// 1) The page opens on the interface view and groups rules by method+path.
await goto(scope)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-root"]'))`, 20000, 'workbench renders')
await waitFor(`document.querySelectorAll('[data-testid="ecw-card"]').length >= 2`, 12000, 'interface cards load')
const cards = await evaluate(`(() => {
  const nodes = [...document.querySelectorAll('[data-testid="ecw-card"]')]
  return nodes.map((node) => node.innerText.replace(/\\s+/g, ' ').trim())
})()`)
check('both seeded interfaces render as cards', cards.length === 2, cards)
check('a card names the interface and counts its Cases',
  cards.some((text) => text.includes(`POST ${PATH}`) && /\d+ Case/.test(text)), cards[0])
check('the marker rule reads as hand-switchable, the plain one as the fallback',
  cards.some((text) => text.includes('可手动切') && text.includes('默认兜底')), cards)
const stored = await evaluate(`localStorage.getItem('mock.httpRules.view')`)
check('the view choice is not written until the person picks one', stored === null, stored)
await shot('01-endpoint-view')

// 2) Selecting an interface shows its Cases and the impact panel answers "who is affected".
// Cards are ordered by "someone touched it last", so pick the interface under test by its path
// instead of assuming which one sits on top.
const clickCard = `(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes(${JSON.stringify(PATH)}))
  if (!card) return 'missing'
  card.click()
  return card.innerText.replace(/\\s+/g, ' ').trim()
})()`
const clickedCard = await evaluate(clickCard)
check('the interface card is clickable and names its interface', String(clickedCard).includes(PATH), clickedCard)
check('the card counts Cases and states the fallback situation',
  /Case/.test(String(clickedCard)) && /可切|无兜底|有兜底/.test(String(clickedCard)), String(clickedCard).slice(0, 120))
check('the disabled interface is marked as such instead of looking empty',
  cards.some((text) => text.includes('停用') || text.includes('没有可手动切换')), cards[1])
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 2`, 10000, 'case rows')
const rows = await evaluate(`(() => {
  const nodes = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
  return nodes.map((node) => node.innerText.replace(/\\s+/g, ' ').trim())
})()`)
check('hit order lists the higher priority Case first',
  rows[0]?.includes('declined') && Number(rows[0].match(/pri (\d+)/)?.[1]) > 0, rows[0])
// The Case detail starts closed: picking an interface must not open it or steal width from the Case list.
check('picking an interface does not open a Case detail by default',
  await evaluate(`!document.querySelector('[data-testid="ecw-side"]')
    && !document.querySelector('.ecw-grid').classList.contains('has-side')
    && !document.querySelector('[data-testid="ecw-case-row"].is-active')`))
// Wide left column and readable paths: 1440px must not scroll sideways, the interface list is at least 400px,
// and a path wraps instead of being clipped to an ellipsis.
const layout = await evaluate(`(() => {
  const left = document.querySelector('.ecw-col-endpoints').getBoundingClientRect()
  const pathNode = [...document.querySelectorAll('[data-testid="ecw-card"] .ep-path')]
    .find((node) => node.innerText.includes(${JSON.stringify(PATH)}))
  const style = pathNode ? getComputedStyle(pathNode) : null
  return {
    overflowX: document.documentElement.scrollWidth - window.innerWidth,
    leftWidth: Math.round(left.width),
    pathWhiteSpace: style?.whiteSpace || '',
    pathTextOverflow: style?.textOverflow || ''
  }
})()`)
check('at 1440px the page has no horizontal scroll and the interface list is wide enough',
  layout.overflowX <= 0 && layout.leftWidth >= 400 && layout.leftWidth <= 530, layout)
check('interface paths wrap instead of being truncated to an ellipsis',
  layout.pathWhiteSpace !== 'nowrap' && layout.pathTextOverflow !== 'ellipsis', layout)
// Clicking a Case row is what opens its detail/impact panel.
await evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes('declined'))
  if (!row) return 'missing'
  row.click()
  return 'selected'
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 10000, 'side panel')
const side = await evaluate(`document.querySelector('[data-testid="ecw-side"]').innerText.replace(/\\s+/g, ' ')`)
check('the side panel states who the Case affects', side.includes('会影响谁'), side.slice(0, 160))
const columns = await evaluate(`(() => {
  const rect = (selector) => document.querySelector(selector)?.getBoundingClientRect() || { width: 0 }
  return {
    left: Math.round(rect('.ecw-col-endpoints').width),
    middle: Math.round(rect('.ecw-col-cases').width),
    side: Math.round(rect('.ecw-col-side').width),
    overflowX: document.documentElement.scrollWidth - window.innerWidth
  }
})()`)
check('opening the side panel keeps a usable middle column without horizontal scroll',
  columns.left >= 400 && columns.middle >= 340 && columns.overflowX <= 0, columns)
// The command has to be readable, not only copyable: a person deciding whether to touch this Case
// needs to see exactly what they would paste.
const expectedCommand = `window.__mock.case("POST ${PATH}", "declined")`
const switchCommand = await evaluate(`document.querySelector('[data-testid="ecw-switch-command"]')
  ? document.querySelector('[data-testid="ecw-switch-command"]').innerText.replace(/\\s+/g, ' ').trim()
  : ''`)
check('the side panel shows the exact switch command',
  switchCommand.includes(expectedCommand), switchCommand)
await shot('02-case-rows')

// Re-clicking the open Case closes the panel; so do the close button, Esc, and switching interfaces,
// and each path clears the active row instead of leaving a highlight behind.
const clickCaseByName = (name) => evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes(${JSON.stringify(name)}))
  if (!row) return 'missing'
  row.click()
  return 'clicked'
})()`)
await clickCaseByName('declined')
await waitFor(`!document.querySelector('[data-testid="ecw-side"]')`, 5000, 'same-case click closes the side panel')
check('re-clicking the selected Case closes its panel and clears the active row',
  await evaluate(`!document.querySelector('[data-testid="ecw-case-row"].is-active')`))
await clickCaseByName('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 5000, 'side panel reopens')
await evaluate(clickScript('[data-testid="ecw-side-close"]'))
await waitFor(`!document.querySelector('[data-testid="ecw-side"]')`, 5000, 'close button closes the side panel')
check('the close button collapses the side panel too',
  await evaluate(`!document.querySelector('[data-testid="ecw-case-row"].is-active')`))
await clickCaseByName('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 5000, 'side panel opens for Esc')
await evaluate(`document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))`)
await waitFor(`!document.querySelector('[data-testid="ecw-side"]')`, 5000, 'Esc closes the side panel')
check('Esc collapses the side panel and clears the active row',
  await evaluate(`!document.querySelector('[data-testid="ecw-case-row"].is-active')`))
await clickCaseByName('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 5000, 'side panel opens before switching')
await evaluate(`(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes('/api/cases/orders'))
  card?.click()
  return Boolean(card)
})()`)
await waitFor(`!document.querySelector('[data-testid="ecw-side"]')`, 5000, 'switching interface closes the side panel')
check('switching interface collapses the panel and clears the selection',
  await evaluate(`!document.querySelector('.ecw-grid').classList.contains('has-side')`))
await evaluate(clickCard)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 2`, 10000, 'pay rows back')

// The batch toolbar lives in normal flow inside the list column: it appears only when something is
// selected, never overlaps an interface card, and its labels speak about the selection, not "all".
check('no batch toolbar is shown before anything is selected',
  await evaluate(`!document.querySelector('[data-testid="ecw-batch"]')`))
await evaluate(`(() => {
  const pick = document.querySelector('[data-testid="ecw-card"] .ep-pick')
  if (!pick) return 'missing'
  pick.click()
  return 'clicked'
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-batch"]'))`, 5000, 'batch toolbar appears')
const batch = await evaluate(`(() => {
  const bar = document.querySelector('[data-testid="ecw-batch"]')
  const cards = [...document.querySelectorAll('[data-testid="ecw-card"]')]
  const barRect = bar.getBoundingClientRect()
  const overlapping = cards.filter((card) => {
    const r = card.getBoundingClientRect()
    return r.left < barRect.right && r.right > barRect.left && r.top < barRect.bottom && r.bottom > barRect.top
  }).length
  const buttons = [...bar.querySelectorAll('button')].map((node) => node.innerText.replace(/\\s+/g, ' ').trim())
  const dangerNode = [...bar.querySelectorAll('button')].find((node) => node.innerText.trim() === '删除')
  return {
    position: getComputedStyle(bar).position,
    text: bar.innerText.replace(/\\s+/g, ' ').trim(),
    buttons,
    overlapping,
    danger: Boolean(dangerNode) && /danger/.test(dangerNode.className)
  }
})()`)
check('the batch toolbar stays in normal flow and never covers an interface card',
  batch.position === 'static' && batch.overlapping === 0, batch)
check('the batch toolbar counts the selection and uses selection wording',
  /已选 1 个接口/.test(batch.text)
    && batch.buttons.includes('启用所选') && batch.buttons.includes('停用所选')
    && batch.buttons.includes('删除') && batch.buttons.includes('取消选择')
    && !batch.text.includes('全部启用') && !batch.text.includes('全部停用') && !batch.text.includes('全部删除'),
  batch)
check('the batch delete action is a danger button', batch.danger, batch.buttons)
await shot('02b-batch-toolbar')
await evaluate(`(() => {
  const cancel = [...document.querySelectorAll('[data-testid="ecw-batch"] button')]
    .find((node) => node.innerText.trim() === '取消选择')
  cancel?.click()
  return Boolean(cancel)
})()`)
await waitFor(`!document.querySelector('[data-testid="ecw-batch"]')`, 5000, 'batch toolbar hides when selection clears')

// 2c) Case-level batch toolbar: every Case row carries a checkbox that must not open the detail
// panel, the header checkbox selects all with an indeterminate state, and the toolbar lives in normal
// flow above the Case rows so it never covers them.
check('no Case batch toolbar is shown before any Case is selected',
  await evaluate(`!document.querySelector('[data-testid="ecw-case-batch"]')`))
const casePickStats = await evaluate(`({
  picks: document.querySelectorAll('[data-testid="ecw-case-row"] [data-testid="ecw-case-pick"]').length,
  rows: document.querySelectorAll('[data-testid="ecw-case-row"]').length
})`)
check('every Case row carries a checkbox', casePickStats.picks === casePickStats.rows && casePickStats.rows >= 2, casePickStats)
check('clicking a Case checkbox selects it without opening the detail panel',
  await clickCasePick('declined') === 'clicked')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar appears')
const caseBatch = await evaluate(`(() => {
  const bar = document.querySelector('[data-testid="ecw-case-batch"]')
  const rows = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
  const barRect = bar.getBoundingClientRect()
  const overlapping = rows.filter((row) => {
    const r = row.getBoundingClientRect()
    return r.left < barRect.right && r.right > barRect.left && r.top < barRect.bottom && r.bottom > barRect.top
  }).length
  const buttons = [...bar.querySelectorAll('button')].map((node) => node.innerText.replace(/\\s+/g, ' ').trim())
  const dangerNode = [...bar.querySelectorAll('button')].find((node) => node.innerText.trim() === '删除')
  const all = document.querySelector('[data-testid="ecw-case-pick-all"]')
  return {
    position: getComputedStyle(bar).position,
    text: bar.innerText.replace(/\\s+/g, ' ').trim(),
    buttons,
    overlapping,
    danger: Boolean(dangerNode) && /danger/.test(dangerNode.className),
    indeterminate: Boolean(all && all.querySelector('.el-checkbox__input.is-indeterminate')),
    sideOpen: Boolean(document.querySelector('[data-testid="ecw-side"]')),
    activeRows: document.querySelectorAll('[data-testid="ecw-case-row"].is-active').length,
    rowChecked: Boolean(rows.find((node) => node.querySelector('.case-name')?.innerText.trim() === 'declined')
      ?.querySelector('.case-pick .el-checkbox__input.is-checked'))
  }
})()`)
check('the Case batch toolbar stays in normal flow above the rows and never covers a Case',
  caseBatch.position === 'static' && caseBatch.overlapping === 0, caseBatch)
check('the Case batch toolbar counts the selection and lists the expected actions',
  /已选 1 个 Case/.test(caseBatch.text)
    && ['启用所选', '停用所选', '复制为新 Case', '删除', '取消选择'].every((label) => caseBatch.buttons.includes(label)),
  caseBatch)
check('Case batch delete is a danger button and the header checkbox is indeterminate',
  caseBatch.danger && caseBatch.indeterminate, caseBatch)
check('picking a Case for batch checks its box without expanding its detail panel',
  caseBatch.sideOpen === false && caseBatch.activeRows === 0 && caseBatch.rowChecked === true, caseBatch)
await new Promise((resolve) => setTimeout(resolve, 300))
await shot('02c-case-batch-toolbar')
// Header checkbox selects every Case, then toggles them all off again.
await evaluate(clickScript('[data-testid="ecw-case-pick-all"]'))
await waitFor(`(() => {
  const count = document.querySelector('[data-testid="ecw-case-batch-count"]')?.innerText || ''
  const rows = document.querySelectorAll('[data-testid="ecw-case-row"]').length
  return count.includes('已选') && count.includes(String(rows))
})()`, 5000, 'all Cases selected')
const allPicked = await evaluate(`(() => {
  const all = document.querySelector('[data-testid="ecw-case-pick-all"]')
  return {
    text: document.querySelector('[data-testid="ecw-case-batch-count"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
    indeterminate: Boolean(all && all.querySelector('.el-checkbox__input.is-indeterminate')),
    rows: document.querySelectorAll('[data-testid="ecw-case-row"]').length
  }
})()`)
check('the header checkbox selects every Case and stops being indeterminate',
  allPicked.text === `已选 ${allPicked.rows} 个 Case` && allPicked.indeterminate === false, allPicked)
await evaluate(clickScript('[data-testid="ecw-case-pick-all"]'))
await waitFor(`!document.querySelector('[data-testid="ecw-case-batch"]')`, 5000, 'select-all toggles the Case toolbar off')
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar back')
await evaluate(clickScript('[data-testid="ecw-case-batch-cancel"]'))
await waitFor(`!document.querySelector('[data-testid="ecw-case-batch"]')`, 5000, 'Case batch cancel hides toolbar')
check('cancel clears Case checkboxes instead of leaving them ticked',
  await evaluate(`document.querySelectorAll('[data-testid="ecw-case-row"] .el-checkbox.is-checked').length === 0`))

// Batch disable/enable go through the ordinary rule endpoint, then clear the selection and refresh.
const declinedRule = async () => {
  const platform = await fetchPlatformRules()
  return platform.rules.find((rule) => rule.name === 'cases-declined') || null
}
check('the fixture Case starts enabled', (await declinedRule())?.enabled === true)
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar for disable')
await clickCaseBatchButton('停用所选')
await confirmBox('batch disable', /停用所选 1 个 Case/)
await waitFor(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.querySelector('.case-name')?.innerText.trim() === 'declined')
  return Boolean(row) && row.innerText.includes('已停用')
})()`, 10000, 'declined row marked disabled')
const disabledState = {
  batchGone: await evaluate(`!document.querySelector('[data-testid="ecw-case-batch"]')`),
  rule: await declinedRule()
}
check('batch disable refreshes the row and clears the Case selection',
  disabledState.batchGone && disabledState.rule?.enabled === false, disabledState)
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar for enable')
await clickCaseBatchButton('启用所选')
await confirmBox('batch enable', /启用所选 1 个 Case/)
await waitFor(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.querySelector('.case-name')?.innerText.trim() === 'declined')
  return Boolean(row) && !row.innerText.includes('已停用')
})()`, 10000, 'declined row enabled again')
const enabledState = {
  batchGone: await evaluate(`!document.querySelector('[data-testid="ecw-case-batch"]')`),
  rule: await declinedRule()
}
check('batch enable restores the Case and clears the Case selection',
  enabledState.batchGone && enabledState.rule?.enabled === true, enabledState)

// Batch clone creates ordinary disabled copies; batch delete removes the copy for good.
const rowsBeforeClone = await evaluate(`document.querySelectorAll('[data-testid="ecw-case-row"]').length`)
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar for clone')
await clickCaseBatchButton('复制为新 Case')
await confirmBox('batch clone', /各复制一份（默认停用）/)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length === ${rowsBeforeClone + 1}`, 10000, 'cloned Case row appears')
const clonedRule = (await fetchPlatformRules()).rules.find((rule) => rule.name === 'cases-declined（副本）') || null
check('batch clone clears the selection and writes an ordinary disabled copy on the same interface',
  (await evaluate(`!document.querySelector('[data-testid="ecw-case-batch"]')`))
    && Boolean(clonedRule) && clonedRule.enabled === false && clonedRule.path === PATH, clonedRule)
await evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.querySelector('.case-row-meta')?.innerText.includes('#${clonedRule?.id} ·'))
  const pick = row?.querySelector('.case-pick')
  if (!pick) return 'missing'
  pick.click()
  return 'clicked'
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar for delete')
await clickCaseBatchButton('删除')
await confirmBox('batch delete', /批量删除不支持撤销/)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length === ${rowsBeforeClone}`, 10000, 'cloned Case row removed')
const afterDeleteRules = await fetchPlatformRules()
check('batch delete clears the selection and removes the cloned Case',
  (await evaluate(`!document.querySelector('[data-testid="ecw-case-batch"]')`))
    && !afterDeleteRules.rules.some((rule) => rule.name === 'cases-declined（副本）')
    && afterDeleteRules.rules.find((rule) => rule.name === 'cases-declined')?.enabled === true,
  afterDeleteRules.rules.map((rule) => rule.name))

// Switching interface or refreshing clears Case selection so no stale batch bar survives.
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar before interface switch')
await evaluate(`(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes('/api/cases/orders'))
  card?.click()
  return Boolean(card)
})()`)
await waitFor(`!document.querySelector('[data-testid="ecw-case-batch"]')`, 5000, 'interface switch clears Case selection')
check('switching interface leaves no Case ticked',
  await evaluate(`document.querySelectorAll('[data-testid="ecw-case-row"] .el-checkbox.is-checked').length === 0`))
await evaluate(clickCard)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 2`, 10000, 'pay rows back after Case batch checks')
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar before reload')
await evaluate(`(() => {
  const button = [...document.querySelectorAll('.ecw-bar-actions button')].find((node) => node.innerText.trim() === '刷新')
  button?.click()
  return Boolean(button)
})()`)
await waitFor(`!document.querySelector('[data-testid="ecw-case-batch"]')`, 10000, 'refresh clears Case selection')
check('refreshing the list clears Case selection and its toolbar',
  await evaluate(`document.querySelectorAll('[data-testid="ecw-case-row"] .el-checkbox.is-checked').length === 0`))

// 3) Creating a Case from the dialog writes an ordinary rule: header marker + a priority above the
// fallback. That is the whole phase-1 contract, so the console must not need anything else.
await evaluate(clickScript('[data-testid="ecw-add-case"]'))
await waitFor(`(() => {
  const dialog = document.querySelector('[data-testid="ecw-dialog"]')
  return Boolean(dialog) && dialog.offsetParent !== null
})()`, 10000, 'create dialog opens')
const filled = await evaluate(fillScript('[data-testid="ecw-case-name"]', 'ui-timeout'))
check('the Case name field accepts an ASCII name', filled === 'ui-timeout', filled)
const markerPreview = await evaluate(`document.querySelector('.dlg-marker')?.innerText || ''`)
check('the dialog previews the header the platform will read',
  markerPreview.includes('X-Mock-Case: ui-timeout'), markerPreview)
const selfCheck = await evaluate(`document.querySelector('[data-testid="ecw-self-check"]').innerText.replace(/\\s+/g, ' ')`)
check('the self-check shows the hit order before saving', /命中顺序/.test(selfCheck), selfCheck.slice(0, 180))
await shot('03-create-dialog')
await evaluate(clickScript('[data-testid="ecw-save"]'))
await waitFor(`(() => {
  const dialog = document.querySelector('[data-testid="ecw-dialog"]')
  return !dialog || dialog.offsetParent === null
})()`, 15000, 'dialog closes after save')

// Reading through the page keeps the auth context identical to what the console itself uses.
const created = await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)})
  if (!res.ok) return { status: res.status }
  const list = await res.json()
  // The API serializes the match maps as JSON text, so the assertion parses them like the console does.
  const markerOf = (rule) => {
    let headers = rule.matchHeaders
    if (typeof headers === 'string') { try { headers = JSON.parse(headers) } catch (error) { headers = null } }
    return headers && headers['X-Mock-Case']
  }
  const hit = list.find((rule) => markerOf(rule) === 'ui-timeout')
  return { status: res.status, total: list.length, hit: hit || null }
})()`)
check('the saved Case is an ordinary rule with the marker header',
  created.status === 200 && Boolean(created.hit)
    && Number(created.hit.priority) > 0 && created.hit.path === PATH,
  { status: created.status, hit: created.hit && { id: created.hit.id, priority: created.hit.priority } })

// 4) The platform answers with that Case, and says so in the evidence header. The marker asks with a
// value that *contains* the Case name because that is how a legacy header matches: a longer string still
// lands on the same rule, so the evidence has to credit the Case rather than treat it as a failed switch.
const ANSWERED_MARKER = 'my-ui-timeout-2'
const answered = book(await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/mock/${projectCode}${PATH}`)}, {
    method: 'POST',
    headers: { 'X-Mock-Env': 'dev', 'X-Mock-Case': ${JSON.stringify(ANSWERED_MARKER)} }
  })
  return { status: res.status, echo: res.headers.get('x-mock-case'), ruleId: res.headers.get('x-mock-rule-id') }
})()`), PATH)
check('a marker that contains the Case name still gets that Case as an answer',
  answered.status === 200 && answered.echo === 'ui-timeout'
    && String(answered.ruleId) === String(created.hit?.id), answered)
const ignored = book(await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/mock/${projectCode}${PATH}`)}, { method: 'POST', headers: { 'X-Mock-Env': 'dev' } })
  return { status: res.status, echo: res.headers.get('x-mock-case'), ruleId: res.headers.get('x-mock-rule-id') }
})()`), PATH)
check('without the header the fallback still answers, so nobody else changes',
  ignored.status === 200 && !ignored.echo, ignored)

// 4a) Two reads a 200 used to hide. A marker naming a Case nobody defined is answered by the fallback,
// and a hit whose rule was deleted afterwards belongs to no card. Both have to show up as what they are.
const unclaimed = book(await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/mock/${projectCode}${PATH}`)}, {
    method: 'POST',
    headers: { 'X-Mock-Env': 'dev', 'X-Mock-Case': 'ui-nope' }
  })
  return { status: res.status, echo: res.headers.get('x-mock-case'), ruleId: res.headers.get('x-mock-rule-id') }
})()`), PATH)
check('an unknown Case is answered by the fallback, without pretending to be a Case',
  unclaimed.status === 200 && !unclaimed.echo
    && String(unclaimed.ruleId) === String(process.env.UI_FALLBACK_ID), unclaimed)

// 4a-bis) The other half of the claim rule, on its own interface so the counts above stay untouched: a
// structured `equals` marker answers the exact value only. Its rule also carries a business condition
// (query `tier` contains gold) because that is the one place the workbench prints a condition chip, and
// the chip has to read as a sentence rather than as `tier contains gold`.
const STRICT_PATH = '/api/cases/strict'
const STRICT_CASE = 'strict-ok'
const NEAR_MARKER = 'my-strict-ok-2'
const strict = await evaluate(`(async () => {
  const envs = await (await fetch(${JSON.stringify(`/api/projects/${projectId}/environments`)})).json()
  const env = (envs || []).find((entry) => entry.code === 'dev')
  if (!env) return { error: 'no dev environment' }
  const write = (payload) => fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)}, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(payload)
  })
  const baseRule = {
    path: ${JSON.stringify(STRICT_PATH)}, method: 'POST', environmentId: env.id,
    statusCode: 200, contentType: 'application/json', permanent: true, enabled: true
  }
  const fallback = await write({ ...baseRule, name: 'strict-default', priority: 0, responseBody: '{"tier":"plain"}' })
  const equals = await write({
    ...baseRule, name: 'strict-equals', priority: 30, responseBody: '{"tier":"gold"}',
    matchConditions: [
      { source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: ${JSON.stringify(STRICT_CASE)} },
      { source: 'QUERY', field: 'tier', operator: 'contains', value: 'gold' }
    ]
  })
  if (!fallback.ok || !equals.ok) {
    return { fallbackStatus: fallback.status, equalsStatus: equals.status, body: await equals.text() }
  }
  const fallbackRule = await fallback.json()
  const equalsRule = await equals.json()
  const ask = async (marker) => {
    const res = await fetch(${JSON.stringify(`/mock/${projectCode}${STRICT_PATH}?tier=gold-pro`)}, {
      method: 'POST', headers: { 'X-Mock-Env': 'dev', 'X-Mock-Case': marker }
    })
    return { status: res.status, echo: res.headers.get('x-mock-case'), ruleId: res.headers.get('x-mock-rule-id') }
  }
  return {
    fallbackId: fallbackRule.id,
    equalsId: equalsRule.id,
    exact: await ask(${JSON.stringify(STRICT_CASE)}),
    near: await ask(${JSON.stringify(NEAR_MARKER)})
  }
})()`)
check('the isolated project can hold a structured equals Case next to its fallback',
  Boolean(strict.fallbackId) && Boolean(strict.equalsId), strict)
book(strict.exact, STRICT_PATH)
book(strict.near, STRICT_PATH)
check('the exact marker is answered by the equals rule and echoes its own Case',
  strict.exact?.status === 200 && strict.exact?.echo === STRICT_CASE
    && String(strict.exact?.ruleId) === String(strict.equalsId), strict.exact)
check('a marker that merely contains it does not pass a strict equals read',
  strict.near?.status === 200 && !strict.near?.echo
    && String(strict.near?.ruleId) === String(strict.fallbackId), strict.near)

const ghost = await evaluate(`(async () => {
  const envs = await (await fetch(${JSON.stringify(`/api/projects/${projectId}/environments`)})).json()
  const env = (envs || []).find((entry) => entry.code === 'dev')
  if (!env) return { error: 'no dev environment' }
  const created = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)}, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({
      name: 'ui-ghost',
      path: ${JSON.stringify(PATH)},
      method: 'POST',
      environmentId: env.id,
      statusCode: 200,
      contentType: 'application/json',
      responseBody: '{"ghost":true}',
      permanent: true,
      priority: 30,
      enabled: true,
      matchHeaders: { 'X-Mock-Case': 'ui-ghost' }
    })
  })
  if (!created.ok) return { createStatus: created.status, body: await created.text() }
  const rule = await created.json()
  const hit = await fetch(${JSON.stringify(`/mock/${projectCode}${PATH}`)}, {
    method: 'POST',
    headers: { 'X-Mock-Env': 'dev', 'X-Mock-Case': 'ui-ghost' }
  })
  const removed = await fetch(${JSON.stringify('/api/http-rules/')} + rule.id, { method: 'DELETE' })
  return {
    id: rule.id, hit: hit.status, echo: hit.headers.get('x-mock-case'),
    ruleId: hit.headers.get('x-mock-rule-id'), removed: removed.status
  }
})()`)
check('a Case was hit once and then deleted, which is the orphan the totals have to account for',
  Number(ghost.hit) === 200 && ghost.echo === 'ui-ghost'
    && Number(ghost.removed) === 200 && Number(ghost.id) > 0, ghost)
book({ status: ghost.hit, echo: ghost.echo, ruleId: ghost.ruleId }, PATH)
deletedRules.add(String(ghost.id))

// 4b) The traffic a person just made has to be visible in the workbench, per Case and per interface,
// and a Case nobody hit must say so instead of showing a zero. Reload first: the panel reads the
// aggregation when the environment opens, which is the documented refresh contract.
const stats = await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules/hit-stats?environment=dev`)})
  if (!res.ok) return { status: res.status }
  const body = await res.json()
  const row = (id) => (body.rules || []).find((entry) => String(entry.ruleId) === String(id)) || null
  return {
    status: res.status,
    windowHours: body.windowHours,
    totals: body.totals,
    endpoint: (body.endpoints || []).find((entry) => entry.key === ${JSON.stringify(`POST ${PATH}`)}) || null,
    hitCase: row(${JSON.stringify(String(created.hit?.id || 0))}),
    fallback: row(${JSON.stringify(process.env.UI_FALLBACK_ID || '')}),
    strictCase: row(${JSON.stringify(String(strict.equalsId || 0))}),
    strictFallback: row(${JSON.stringify(String(strict.fallbackId || 0))}),
    // The Case that was hit then deleted must have no row of its own, only the separate orphan count.
    ghost: row(${JSON.stringify(String(ghost.id || 0))}),
    // The seeded Case that nobody switched must be missing from the rows, not shown as 0.
    neverHit: row(${JSON.stringify(process.env.UI_DECLINED_ID || '')})
  }
})()`)
check('the aggregation answers for the environment that was just hit',
  stats.status === 200 && stats.windowHours === 24, { status: stats.status, windowHours: stats.windowHours })
// The expected numbers come from the ledger, not from a comment: the day the gate sends another
// request, the checks follow it instead of failing on a stale literal.
check('the live requests are counted, per Case and per interface',
  Number(stats.hitCase?.hits) === hitsOfRule(created.hit?.id)
    && Number(stats.fallback?.hits) === hitsOfRule(process.env.UI_FALLBACK_ID)
    && Number(stats.endpoint?.hits) === hitsOnPath(PATH)
    && Number(stats.totals?.hits) === envHitCount(),
  { hitCase: stats.hitCase?.hits, fallback: stats.fallback?.hits, endpoint: stats.endpoint?.hits,
    expected: { hitCase: hitsOfRule(created.hit?.id), fallback: hitsOfRule(process.env.UI_FALLBACK_ID),
      endpoint: hitsOnPath(PATH), totals: envHitCount() } })
check('the deleted Case is kept out of the totals and named on its own line',
  Number(stats.totals?.orphanRules) === deletedRules.size
    && Number(stats.totals?.orphanHits) === orphanHitCount()
    && Number(stats.endpoint?.hits) + hitsOnPath(STRICT_PATH) === Number(stats.totals?.hits),
  { totals: stats.totals, endpoint: stats.endpoint?.hits, strict: hitsOnPath(STRICT_PATH) })
check('a strict equals row claims the exact marker and counts only the request that satisfied it',
  Number(stats.strictCase?.hits) === hitsOfRule(strict.equalsId)
    && stats.strictCase?.lastCaseHeader === STRICT_CASE
    && stats.strictCase?.lastCaseName === STRICT_CASE && stats.strictCase?.lastCaseClaimed === true,
  stats.strictCase)
check('the substring that strict equals rejected lands on the fallback, unclaimed',
  Number(stats.strictFallback?.hits) === hitsOfRule(strict.fallbackId)
    && stats.strictFallback?.lastCaseHeader === NEAR_MARKER && !stats.strictFallback?.lastCaseName
    && stats.strictFallback?.lastCaseClaimed === false,
  stats.strictFallback)
check('the newest evidence names the Case header the caller sent',
  stats.hitCase?.lastCaseHeader === ANSWERED_MARKER && String(stats.hitCase?.lastTraceId || '').startsWith('tr-')
    && Number(stats.hitCase?.lastStatus) === 200,
  stats.hitCase && { case: stats.hitCase.lastCaseHeader, trace: stats.hitCase.lastTraceId, status: stats.hitCase.lastStatus })
check('the platform itself says the Case was claimed when the marker named the answering rule',
  stats.hitCase?.lastCaseName === 'ui-timeout' && stats.hitCase?.lastCaseClaimed === true,
  stats.hitCase && { name: stats.hitCase.lastCaseName, claimed: stats.hitCase.lastCaseClaimed })
// The claim follows the answering rule's own read, so a longer marker that still contains the Case name
// is credited to it instead of looking like a switch that silently failed.
check('a containing marker is claimed by the Case it matched, not compared name for name',
  stats.hitCase?.lastCaseHeader === ANSWERED_MARKER
    && stats.hitCase?.lastCaseName === 'ui-timeout' && stats.hitCase?.lastCaseClaimed === true,
  stats.hitCase && { header: stats.hitCase.lastCaseHeader, name: stats.hitCase.lastCaseName,
    claimed: stats.hitCase.lastCaseClaimed })
check('the fallback row states that the marker it answered belongs to no Case',
  Number(stats.fallback?.hits) === hitsOfRule(process.env.UI_FALLBACK_ID) && stats.fallback?.lastCaseHeader === 'ui-nope'
    && !stats.fallback?.lastCaseName && stats.fallback?.lastCaseClaimed === false,
  stats.fallback && { case: stats.fallback.lastCaseHeader, name: stats.fallback.lastCaseName,
    claimed: stats.fallback.lastCaseClaimed })
check('a switchable Case nobody hit has no row at all, so the panel cannot invent a zero',
  Boolean(process.env.UI_DECLINED_ID) && stats.neverHit === null,
  { declinedId: process.env.UI_DECLINED_ID || null, neverHit: stats.neverHit })

await goto(scope)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-root"]'))`, 20000, 'workbench reloads')
const expectedCards = 2 + (strict.equalsId ? 1 : 0)
await waitFor(`document.querySelectorAll('[data-testid="ecw-card"]').length >= ${expectedCards}`, 12000, 'cards reload')
const payCard = `(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes(${JSON.stringify(PATH)}))
  if (!card) return 'missing'
  card.click()
  return card.innerText.replace(/\\s+/g, ' ').trim()
})()`
const hitCard = await evaluate(payCard)
check('the interface card states its own recent traffic',
  String(hitCard).includes(`近 24h ${hitsOnPath(PATH)} 次命中`), String(hitCard).slice(0, 160))
const bar = await evaluate(`document.querySelector('[data-testid="ecw-traffic-totals"]')?.innerText || ''`)
check('the bar counts the environment traffic, not just this interface',
  bar.includes(`近 24h ${envHitCount()} 次命中`), { bar, path: hitsOnPath(PATH), strict: hitsOnPath(STRICT_PATH) })
const orphan = await evaluate(`document.querySelector('[data-testid="ecw-traffic-orphan"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the hits the bar leaves out are disclosed next to it, not hidden',
  orphan.includes(`另有 ${orphanHitCount()} 次命中来自 ${deletedRules.size} 条已删除规则，未计入合计`), orphan)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 2`, 10000, 'case rows again')
const hitRows = await evaluate(`(() => {
  const nodes = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
  return nodes.map((node) => ({
    text: node.innerText.replace(/\\s+/g, ' ').trim(),
    hit: node.querySelector('[data-testid="ecw-case-hit"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
    evidence: node.querySelector('[data-testid="ecw-case-evidence"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
    claim: node.querySelector('[data-testid="ecw-case-claim"]')?.innerText.replace(/\\s+/g, ' ').trim() || ''
  }))
})()`)
const counted = (text) => Number((String(text).match(/近 24h (\d+) 次/) || [])[1] ?? -1)
const rowNamed = (name) => hitRows.find((row) => row.text.includes(name)) || null
check('the hit Case shows its count, its last request and the status it answered',
  hitRows.some((row) => row.hit.includes(`近 24h ${hitsOfRule(created.hit?.id)} 次 · 最近`)
    && row.evidence.includes(`X-Mock-Case: ${ANSWERED_MARKER}`) && /200/.test(row.evidence)
    && row.claim === ''), hitRows)
// Which row carries which number is the difference between "this Case answered once" and "some row
// somewhere has a one", so the rows are read by name and compared against the ledger.
check('the Case that was hit is not confused with the one that answered by default',
  counted(rowNamed('ui-timeout')?.hit) === hitsOfRule(created.hit?.id)
    && counted(rowNamed('cases-fallback')?.hit) === hitsOfRule(process.env.UI_FALLBACK_ID)
    && /无命中/.test(String(rowNamed('declined')?.hit))
    && hitRows.every((row) => row.hit.includes('近 24h')), hitRows.map((row) => [row.text.slice(0, 32), row.hit]))
// The row that matters for the fix: a Case header was sent, the fallback answered, and the console says so.
check('the fallback row points out the marker nobody owns instead of showing a clean 200',
  hitRows.some((row) => row.evidence.includes('X-Mock-Case: ui-nope')
    && /未匹配任何 Case 规则，由兜底规则回答/.test(row.claim)), hitRows.map((row) => [row.evidence, row.claim]))
const trafficLine = await evaluate(`document.querySelector('[data-testid="ecw-traffic"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the interface line reads as a traffic statement, not a placeholder',
  trafficLine.includes(`近 24h ${hitsOnPath(PATH)} 次命中`), { trafficLine, path: hitsOnPath(PATH) })
const cardClaim = await evaluate(`document.querySelector('[data-testid="ecw-card-claim"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the interface line carries the same un-claimed warning as its row',
  /携带 X-Mock-Case: ui-nope，未匹配任何 Case 规则，由兜底规则回答/.test(cardClaim), cardClaim)
// Picking the interface leaves the panel closed; a Case row click is what opens it.
check('picking the interface again leaves the detail panel closed',
  await evaluate(`!document.querySelector('[data-testid="ecw-side"]')`))
await evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes('declined'))
  if (!row) return 'missing'
  row.click()
  return 'selected'
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 10000, 'side panel after clicking a Case')
const sideUsage = await evaluate(`document.querySelector('[data-testid="ecw-usage"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the sidebar talks about the window instead of the old 暂无数据 placeholder',
  /近 24h/.test(sideUsage) && !sideUsage.includes('暂无数据'), sideUsage.slice(0, 220))
// The sidebar follows the selected Case: an un-switched Case must read as 无, and the Case that actually
// answered has to show the request behind the number.
await evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes('ui-timeout'))
  if (!row) return 'missing'
  row.click()
  return 'selected'
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-usage-evidence"]'))`, 10000, 'usage evidence block')
const usageEvidence = await evaluate(`document.querySelector('[data-testid="ecw-usage-evidence"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the side panel keeps the evidence for the Case that answered',
  /X-Mock-Case:\s*my-ui-timeout-2/.test(usageEvidence) && /tr-/.test(usageEvidence) && /200/.test(usageEvidence),
  usageEvidence.slice(0, 200))
const timeoutClaim = await evaluate(`(() => {
  const node = document.querySelector('[data-testid="ecw-usage-claim"]')
  return { text: (node?.innerText || '').replace(/\\s+/g, ' ').trim(), warn: Boolean(node?.classList.contains('is-warn')) }
})()`)
check('a claimed marker reads as生效, not as a warning',
  timeoutClaim.warn === false, timeoutClaim)
check('a marker that only contains the Case name says which Case answered and how',
  timeoutClaim.text === 'X-Mock-Case: my-ui-timeout-2 已生效（由 Case「ui-timeout」按包含命中）', timeoutClaim)

// The same panel on the fallback has to say the uncomfortable part: something asked for a Case and this
// rule answered instead.
await evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes('ui-nope'))
  if (!row) return 'missing'
  row.click()
  return 'selected'
})()`)
await waitFor(`/ui-nope/.test(document.querySelector('[data-testid="ecw-usage-claim"]')?.innerText || '')`,
  10000, 'fallback claim row')
const fallbackClaim = await evaluate(`document.querySelector('[data-testid="ecw-usage-claim"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the side panel names the un-claimed marker for the fallback too',
  /未匹配任何 Case 规则，由兜底规则回答/.test(fallbackClaim), fallbackClaim)
await shot('06-hit-stats')

// 4b-bis) The same panel on the strict interface, so both reads are proven in the browser and not only in
// hit-stats: an exact `equals` marker credits itself by name with no 按包含 tail, the substring it refused
// is named on the fallback, and the business condition speaks Chinese instead of an operator literal.
await evaluate(`(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes(${JSON.stringify(STRICT_PATH)}))
  if (!card) return 'missing'
  card.click()
  return 'opened'
})()`)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 2`, 10000, 'strict rows')
const strictCardClaim = await evaluate(`document.querySelector('[data-testid="ecw-card-claim"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the strict interface names the substring marker its fallback had to take',
  strictCardClaim.includes(`携带 X-Mock-Case: ${NEAR_MARKER}，未匹配任何 Case 规则，由兜底规则回答`), strictCardClaim)
const strictRows = await evaluate(`(() => {
  const nodes = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
  return nodes.map((node) => ({
    text: node.innerText.replace(/\\s+/g, ' ').trim(),
    hit: node.querySelector('[data-testid="ecw-case-hit"]')?.innerText.replace(/\\s+/g, ' ').trim() || '',
    conds: [...node.querySelectorAll('[data-testid="ecw-case-cond"]')].map((chip) => chip.innerText.replace(/\\s+/g, ' ').trim())
  }))
})()`)
const strictCaseRow = strictRows.find((row) => row.text.includes(STRICT_CASE)) || null
check('the strict Case row carries only the request that satisfied its equals read',
  counted(strictCaseRow?.hit) === hitsOfRule(strict.equalsId)
    && strictRows.every((row) => row.hit.includes('近 24h')), strictRows.map((row) => row.hit))
check('a condition chip reads as the matcher\'s sentence, not as an operator literal',
  (strictCaseRow?.conds || []).includes('tier 包含 gold')
    && strictRows.every((row) => !/\b(equals|contains|notExists|regex)\b/.test(row.conds.join(' '))),
  strictRows.map((row) => row.conds))
await evaluate(`(() => {
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes(${JSON.stringify(STRICT_CASE)}))
  if (!row) return 'missing'
  row.click()
  return 'selected'
})()`)
await waitFor(`(/已生效/.test(document.querySelector('[data-testid="ecw-usage-claim"]')?.innerText || ''))`,
  10000, 'strict usage claim')
const strictClaim = await evaluate(`document.querySelector('[data-testid="ecw-usage-claim"]')?.innerText.replace(/\\s+/g, ' ').trim() || ''`)
const strictClaimWarn = await evaluate(`Boolean(document.querySelector('[data-testid="ecw-usage-claim"]')?.classList.contains('is-warn'))`)
check('an exact equals marker is credited by name, without the 按包含 tail a contains read earns',
  strictClaim === `X-Mock-Case: ${STRICT_CASE} 已生效` && strictClaimWarn === false, { strictClaim, strictClaimWarn })
await shot('06b-strict-equals')

// An interface nobody called must read as 「无命中」 rather than as broken or as a zero.
const quietCard = `(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes('/api/cases/orders'))
  if (!card) return 'missing'
  card.click()
  return card.innerText.replace(/\\s+/g, ' ').trim()
})()`
const quiet = await evaluate(quietCard)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 1`, 10000, 'quiet case rows')
const quietHit = await evaluate(`document.querySelector('[data-testid="ecw-case-hit"]')?.innerText.replace(/\\s+/g, ' ').trim() || ''`)
check('an interface without traffic says 无命中, never 暂无数据',
  quietHit === '近 24h 无命中', { quietHit, quiet: String(quiet).slice(0, 120) })
await evaluate(`(() => {
  const row = document.querySelector('[data-testid="ecw-case-row"]')
  row?.click()
  return Boolean(row)
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 5000, 'quiet side panel')
const quietSide = await evaluate(`document.querySelector('[data-testid="ecw-usage"]')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the empty state explains what 无命中 does and does not mean',
  /无命中/.test(quietSide) && !/暂无数据/.test(quietSide), quietSide.slice(0, 200))
await shot('07-no-traffic')

// 4c) 「看证据」 hands the person to the log row that proves the number, with the filters in the URL.
await evaluate(payCard)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-evidence"]'))`, 10000, 'evidence button')
await evaluate(`(() => {
  // Several Cases can carry evidence; the proof has to be the one that was actually hit.
  const row = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
    .find((node) => node.innerText.includes('ui-timeout'))
  const button = row?.querySelector('[data-testid="ecw-case-evidence"]')
  if (!button) return 'missing'
  button.click()
  return 'clicked'
})()`)
await waitFor(`location.pathname.endsWith('/logs')`, 15000, 'logs page opens from the Case row')
const logsUrl = await evaluate('location.pathname + location.search')
check('the evidence link keeps the rule filter and a way back',
  /ruleId=/.test(logsUrl) && /returnTo=/.test(logsUrl) && /type=HTTP/.test(logsUrl), logsUrl)
await waitFor(`(() => {
  // The log list is a master-detail list: one .md-item per row, not a table.
  const rows = document.querySelectorAll('.md-list-panel .md-item')
  return rows.length >= 1
})()`, 15000, 'log rows load')
const evidenceListText = await evaluate(`document.querySelector('.md-list-panel')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the list stays filtered to the rule the workbench counted',
  evidenceListText.includes(PATH) && /命中/.test(evidenceListText), evidenceListText.slice(0, 240))
// The Case header itself only appears in the request detail, which is the point of 「看证据」.
await evaluate(clickScript('.md-list-panel .md-item'))
await waitFor(`Boolean(document.querySelector('.md-detail-panel'))`, 15000, 'log detail opens')
const detailText = await evaluate(`document.querySelector('.md-detail-panel')?.innerText.replace(/\\s+/g, ' ') || ''`)
check('the detail carries the X-Mock-Case header that produced the number',
  /X-Mock-Case/i.test(detailText) && /ui-timeout/.test(detailText), detailText.slice(0, 260))
await shot('08-evidence-logs')
await goto(scope)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-root"]'))`, 20000, 'back to the workbench')

// 5) The SDK catalogue the console wrote into is the same list the debug panel shows.
const catalogue = await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/mock-client/config?projectCode=${projectCode}&envCode=dev`)})
  const body = await res.json()
  const iface = (body.interfaces || []).find((entry) => entry.path === ${JSON.stringify(PATH)})
  return { status: res.status, iface: iface || null }
})()`)
check('the platform publishes the new Case per interface',
  Boolean(catalogue.iface) && catalogue.iface.cases.some((entry) => entry.name === 'ui-timeout' && entry.switchable),
  catalogue.iface?.cases?.map((entry) => `${entry.name}:${entry.switchable}`))

// 6) The workbench re-renders with the new Case without a reload.
// A reload selects whichever interface saw traffic last, and this gate has by now touched two of them,
// so the card under test is clicked rather than assumed.
await evaluate(payCard)
await waitFor(`[...document.querySelectorAll('[data-testid="ecw-case-row"]')]
  .some((node) => node.innerText.includes('ui-timeout'))`, 10000, 'pay rows after the reload')
const rowsAfter = await evaluate(`(() => {
  const nodes = [...document.querySelectorAll('[data-testid="ecw-case-row"]')]
  return nodes.map((node) => node.innerText.replace(/\\s+/g, ' ').trim())
})()`)
check('the new Case shows up as switchable in its interface card',
  rowsAfter.some((text) => text.includes('ui-timeout') && text.includes('可手动切')), rowsAfter.length)

// 7) Sequence limits are stated where the field is, not in a wiki.
await evaluate(clickScript('[data-testid="ecw-add-case"]'))
await waitFor(`(() => {
  const dialog = document.querySelector('[data-testid="ecw-dialog"]')
  return Boolean(dialog) && dialog.offsetParent !== null
})()`, 10000, 'second dialog opens')
// Probe first, then click. The switch lives inside a <label>, so which node is safe to click is
// worth recording rather than trusting; the loop keeps the assertion honest instead of silent.
const switchProbe = await evaluate(`(() => {
  return [...document.querySelectorAll('.dlg-switch-line')].map((node) => ({
    text: node.innerText.replace(/\\s+/g, ' ').trim().slice(0, 30),
    switch: Boolean(node.querySelector('.el-switch')),
    input: Boolean(node.querySelector('.el-switch__input')),
    disabled: Boolean(node.querySelector('.el-switch.is-disabled'))
  }))
})()`)
const clickSequenceSwitch = (strategy) => `(() => {
  const line = [...document.querySelectorAll('.dlg-switch-line')].find((node) => node.innerText.includes('按顺序序列'))
  if (!line) return 'no line'
  const node = ${strategy === 'input' ? "line.querySelector('.el-switch__input')" : "line.querySelector('.el-switch') || line"}
  if (!node) return 'no node'
  node.click()
  return 'clicked'
})()`
const readLimits = `(() => {
  const items = [...document.querySelectorAll('.dlg-limits li')].map((node) => node.innerText)
  return { seq: Boolean(document.querySelector('.dlg-seq')), items }
})()`
const attempts = []
let sequence = { seq: false, items: [] }
for (const strategy of ['input', 'switch']) {
  const clicked = await evaluate(clickSequenceSwitch(strategy))
  await new Promise((resolve) => setTimeout(resolve, 700))
  sequence = await evaluate(readLimits)
  attempts.push({ strategy, clicked, ...sequence })
  if (sequence.items.length) break
}
await shot('05-sequence-limits')
const limits = sequence.items.join('\n')
check('the sequence panel states the platform limits',
  /20 步/.test(limits) && /内存/.test(limits) && /多实例/.test(limits) && /生产/.test(limits),
  { switchProbe, attempts })
await evaluate(`(() => {
  const cancel = [...document.querySelectorAll('.el-dialog__footer button')].find((node) => node.innerText.includes('取消'))
  cancel?.click()
  return Boolean(cancel)
})()`)

// 8) 「按规则」 shows the same rule, and the explicit choice survives a reload. Leaving the endpoint
// view with Cases ticked must not carry a stale selection back.
await clickCasePick('declined')
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'Case batch toolbar before tab switch')
await evaluate(`(() => {
  const group = document.querySelector('[data-testid="rules-view-switch"]')
  const button = [...group.querySelectorAll('.el-radio-button')].find((node) => node.innerText.includes('按规则'))
  ;(button.querySelector('input') || button).click()
  return true
})()`)
await waitFor(`(() => {
  const panel = document.querySelector('.rule-list-panel')
  return Boolean(panel) && panel.innerText.trim().length > 20
})()`, 12000, 'rule list has content')
const listText = await evaluate(`document.querySelector('.rule-list-panel').innerText.replace(/\\s+/g, ' ')`)
check('按规则 lists the Case as a normal rule', listText.includes('ui-timeout') || listText.includes(PATH), listText.slice(0, 160))
check('the explicit choice is remembered',
  await evaluate(`localStorage.getItem('mock.httpRules.view')`) === 'rule')
await goto(scope)
await waitFor(`Boolean(document.querySelector('.rule-list-panel'))`, 15000, 'reload keeps 按规则')
check('after a reload the remembered view is used',
  Boolean(await evaluate(`document.querySelector('.rule-list-panel')`))
    && !(await evaluate(`document.querySelector('[data-testid="ecw-root"]')`)))
await evaluate(`(() => {
  const group = document.querySelector('[data-testid="rules-view-switch"]')
  const button = [...group.querySelectorAll('.el-radio-button')].find((node) => node.innerText.includes('按接口'))
  ;(button.querySelector('input') || button).click()
  return true
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-root"]'))`, 10000, 'back to endpoint view')
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 1`, 10000, 'endpoint rows after tab return')
check('switching to 按规则 and back clears the Case selection and toolbar',
  await evaluate(`!document.querySelector('[data-testid="ecw-case-batch"]')
    && document.querySelectorAll('[data-testid="ecw-case-row"] .el-checkbox.is-checked').length === 0`))
await shot('04-back-to-endpoints')

// 9) Narrow viewport: the Case detail is a drawer with a scrim over the list, closed by clicking the scrim.
await send('Emulation.setDeviceMetricsOverride', { width: 900, height: 800, deviceScaleFactor: 1, mobile: false })
await new Promise((resolve) => setTimeout(resolve, 300))
await evaluate(`(() => {
  const card = [...document.querySelectorAll('[data-testid="ecw-card"]')]
    .find((node) => node.innerText.includes(${JSON.stringify(PATH)}))
  card?.click()
  return Boolean(card)
})()`)
await waitFor(`document.querySelectorAll('[data-testid="ecw-case-row"]').length >= 1`, 10000, 'narrow case rows')
// On a narrow screen the Case batch toolbar wraps inside its column instead of forcing sideways scroll.
await evaluate(`(() => {
  const pick = document.querySelector('[data-testid="ecw-case-row"] .case-pick')
  if (!pick) return 'missing'
  pick.click()
  return 'clicked'
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-case-batch"]'))`, 5000, 'narrow Case batch toolbar')
const narrowCaseBatch = await evaluate(`(() => {
  const bar = document.querySelector('[data-testid="ecw-case-batch"]')
  const rect = bar.getBoundingClientRect()
  const buttons = [...bar.querySelectorAll('button')]
  return {
    overflowX: document.documentElement.scrollWidth - window.innerWidth,
    insideViewport: rect.left >= 0 && rect.right <= window.innerWidth + 1,
    buttonsInside: buttons.length > 0 && buttons.every((node) => node.getBoundingClientRect().right <= window.innerWidth + 1),
    buttons: buttons.map((node) => node.innerText.trim())
  }
})()`)
check('on a narrow screen the Case batch toolbar wraps without horizontal scroll or clipped buttons',
  narrowCaseBatch.overflowX <= 0 && narrowCaseBatch.insideViewport && narrowCaseBatch.buttonsInside,
  narrowCaseBatch)
await evaluate(clickScript('[data-testid="ecw-case-batch-cancel"]'))
await waitFor(`!document.querySelector('[data-testid="ecw-case-batch"]')`, 5000, 'narrow Case batch toolbar hides')
await evaluate(`(() => {
  const row = document.querySelector('[data-testid="ecw-case-row"]')
  row?.click()
  return Boolean(row)
})()`)
await waitFor(`Boolean(document.querySelector('[data-testid="ecw-side"]'))`, 5000, 'narrow drawer opens')
const drawer = await evaluate(`(() => {
  const side = document.querySelector('[data-testid="ecw-side"]')
  const scrim = document.querySelector('.ecw-side-scrim')
  const sideRect = side.getBoundingClientRect()
  return {
    position: getComputedStyle(side).position,
    scrim: Boolean(scrim) && getComputedStyle(scrim).display !== 'none',
    width: Math.round(sideRect.width)
  }
})()`)
check('on a narrow screen the Case detail is a drawer with a scrim',
  drawer.position === 'fixed' && drawer.scrim && drawer.width <= 400, drawer)
await shot('09-narrow-drawer')
await evaluate(clickScript('.ecw-side-scrim'))
await waitFor(`!document.querySelector('[data-testid="ecw-side"]')`, 5000, 'scrim closes the narrow drawer')
await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false })
await new Promise((resolve) => setTimeout(resolve, 250))

console.error(`${failures.length ? 'FAIL' : 'PASS'} ${JSON.stringify({ ...results, failures })}`)
console.log(JSON.stringify({ ...results, failures }, null, 2))
ws.close()
if (failures.length) process.exit(1)
