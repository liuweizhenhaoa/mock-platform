import fs from 'node:fs'

// 「批量 Mock 向导」CDP UI smoke. Driven by scripts/ui_frontend_batch_mock_smoke.sh:
// isolated backend + isolated `vite preview` + headless Chrome. It never touches the resident
// 8081 / 5173 services.
//
// What it proves through the real page:
//   - empty rule list promotes 批量 Mock, wizard exit guard works
//   - S1 prefix normalization / root wildcard block + rewrite suggestion / wide prefix warning
//   - S2 unified Header condition, inline JSON validation, rule name default
//   - S3 summary + preview table + enable toggle labels
//   - S4 success page URL/curl + 试试调用 against the real /mock entry
//   - rule list wildcard flag, batch 加条件 / 改响应 with dry-run and committed effects
//   - duplicate conflict dialog defaults to 打开已有规则
//   - row menu 加精确例外 prefills the prefix and previews shadowing
//   - draft creation does not answer traffic; OpenAPI interface list creates N exact rules
//   - production environment disables the entry with the reason
const app = process.env.UI_APP
const cdp = process.env.UI_CDP
const base = process.env.UI_BASE
const projectCode = process.env.UI_PROJECT
const projectId = process.env.UI_PROJECT_ID
const openapiFile = process.env.UI_OPENAPI_FILE
const shotDir = process.env.UI_SHOT_DIR || '/tmp/mock-frontend-batch-ui-shots'

if (!app || !cdp || !base || !projectCode || !projectId || !openapiFile) {
  throw new Error('UI_APP, UI_CDP, UI_BASE, UI_PROJECT, UI_PROJECT_ID, UI_OPENAPI_FILE are required')
}
fs.mkdirSync(shotDir, { recursive: true })

const results = {}
const failures = []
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

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

async function waitFor(expression, timeoutMs = 20000, label = expression) {
  const deadline = Date.now() + timeoutMs
  let lastError = ''
  while (Date.now() < deadline) {
    try {
      if (await evaluate(expression)) return
    } catch (error) {
      lastError = error.message
    }
    await sleep(180)
  }
  throw new Error(`timeout: ${label}${lastError ? ` (${lastError})` : ''}`)
}

async function goto(path) {
  await send('Page.navigate', { url: `${app}${path}` })
  await waitFor(`document.readyState === 'complete'`, 15000, `load ${path}`)
  await sleep(500)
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

const visible = (selector) => `(() => {
  const node = document.querySelector(${JSON.stringify(selector)})
  return Boolean(node) && node.getClientRects().length > 0
})()`

const fill = (selector, value, index = 0) => `(() => {
  const hosts = document.querySelectorAll(${JSON.stringify(selector)})
  const host = hosts[${index}]
  const input = host && (host.tagName === 'INPUT' || host.tagName === 'TEXTAREA'
    ? host : host.querySelector('input, textarea'))
  if (!input) return 'missing'
  const proto = input.tagName === 'TEXTAREA' ? HTMLTextAreaElement : HTMLInputElement
  Object.getOwnPropertyDescriptor(proto.prototype, 'value').set.call(input, ${JSON.stringify(value)})
  input.dispatchEvent(new Event('input', { bubbles: true }))
  input.dispatchEvent(new Event('change', { bubbles: true }))
  return input.value
})()`

const click = (selector, index = 0) => `(() => {
  const nodes = document.querySelectorAll(${JSON.stringify(selector)})
  const node = nodes[${index}]
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`

const clickByText = (selector, text) => `(() => {
  const node = [...document.querySelectorAll(${JSON.stringify(selector)})]
    .find((item) => item.getClientRects().length > 0 && item.innerText.includes(${JSON.stringify(text)}))
  if (!node) return 'missing'
  node.click()
  return 'clicked'
})()`

const inputValueExpr = (selector) => `(() => {
  const host = document.querySelector(${JSON.stringify(selector)})
  const input = host && (host.tagName === 'INPUT' || host.tagName === 'TEXTAREA'
    ? host : host.querySelector('input, textarea'))
  return input ? input.value : ''
})()`

const inputPlaceholderExpr = (selector) => `(() => {
  const host = document.querySelector(${JSON.stringify(selector)})
  const input = host && (host.tagName === 'INPUT' || host.tagName === 'TEXTAREA'
    ? host : host.querySelector('input, textarea'))
  return input ? (input.getAttribute('placeholder') || '') : ''
})()`

const checkboxStateExpr = (selector) => `(() => {
  const host = document.querySelector(${JSON.stringify(selector)})
  if (!host) return null
  const input = host.matches('input[type="checkbox"]') ? host : host.querySelector('input[type="checkbox"]')
  return input ? input.checked : null
})()`

const textOf = (selector) => `(() => {
  const node = document.querySelector(${JSON.stringify(selector)})
  return node ? node.innerText.replace(/\\s+/g, ' ').trim() : ''
})()`

const waitText = (selector, needle, timeoutMs = 15000) =>
  waitFor(`(() => {
    const node = document.querySelector(${JSON.stringify(selector)})
    return Boolean(node) && node.getClientRects().length > 0
      && node.innerText.includes(${JSON.stringify(needle)})
  })()`, timeoutMs, `${selector} contains ${needle}`)

const waitWizardClosed = () => waitFor(`(() => {
  const node = document.querySelector('[data-testid="batch-wizard-dialog"]')
  return !node || node.getClientRects().length === 0
})()`, 12000, 'wizard dialog closes')

const fillEl = async (selector, value, index = 0) => {
  const res = await evaluate(fill(selector, value, index))
  if (res === 'missing') throw new Error(`fill target missing: ${selector}`)
  return res
}
const clickEl = async (selector, index = 0) => {
  const res = await evaluate(click(selector, index))
  if (res === 'missing') throw new Error(`click target missing: ${selector}`)
}
const clickTextEl = async (selector, text) => {
  const res = await evaluate(clickByText(selector, text))
  if (res === 'missing') throw new Error(`click-by-text missing: ${selector} / ${text}`)
}

// Select a checkbox-like control inside a container. Element Plus renders the native input inside
// a <label>, so clicking the input is the stable route.
const clickCheckbox = async (containerSelector, index = 0, childSelector = 'input[type="checkbox"]') => {
  const res = await evaluate(`(() => {
    const hosts = document.querySelectorAll(${JSON.stringify(containerSelector)})
    const host = hosts[${index}]
    if (!host) return 'missing-host'
    const input = host.matches('input[type="checkbox"]')
    ? host : host.querySelector(${JSON.stringify(childSelector)})
    if (!input) return 'missing-input'
    input.click()
    return 'clicked'
  })()`)
  if (res !== 'clicked') throw new Error(`checkbox click failed: ${containerSelector} (${res})`)
}

const scope = `/p/${projectCode}/e/dev/http-rules`

await send('Page.enable')
await send('Runtime.enable')
await send('DOM.enable')
await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 1000, deviceScaleFactor: 1, mobile: false })

// ---------------------------------------------------------------- 1) empty state entry
await goto(scope)
await waitFor(`Boolean(document.querySelector('[data-testid="rules-view-switch"]'))`, 20000, 'rules page renders')
// The default view is 按接口; switch to 按规则 to inspect the list empty state.
await clickTextEl('[data-testid="rules-view-switch"] .el-radio-button', '按规则')
await waitFor(visible('[data-testid="batch-mock-empty-entry"]'), 12000, 'empty state promotes batch mock')
const emptyEntry = await evaluate(textOf('[data-testid="batch-mock-empty-entry"]'))
check('empty rule list promotes 批量 Mock（推荐） as the primary action', emptyEntry.includes('批量 Mock（推荐）'), emptyEntry)
const emptyActions = await evaluate(`[...document.querySelectorAll('.empty-state button, .rule-list-panel button')]
  .filter((n) => n.getClientRects().length > 0).map((n) => n.innerText.trim())`)
check('empty state keeps 新建规则 / 导入文档 as secondary actions',
  emptyActions.some((t) => t.includes('新建规则')) && emptyActions.some((t) => t.includes('导入文档')), emptyActions)
await shot('01-empty-state')

// Open the wizard from the primary empty-state action.
await clickEl('[data-testid="batch-mock-empty-entry"]')
await waitFor(visible('[data-testid="batch-wizard-dialog"]'), 12000, 'wizard opens')
await waitFor(visible('[data-testid="batch-wizard"]'), 8000, 'wizard body renders')
const s1Meta = await evaluate(`(() => {
  const body = document.querySelector('[data-testid="batch-wizard"]')
  return {
    text: body.innerText.replace(/\\s+/g, ' ').trim(),
    steps: [...document.querySelectorAll('.wizard-steps .el-step__title')].map((n) => n.innerText.trim())
  }
})()`)
check('wizard renders 1 选范围 → 2 设条件与返回 → 3 确认并生成',
  s1Meta.steps.join('|') === '1 选范围|2 设条件与返回|3 确认并生成', s1Meta.steps)
check('S1 explains X-Mock-Env and 404 NO_RULE',
  s1Meta.text.includes('X-Mock-Env: dev') && s1Meta.text.includes('404 NO_RULE'), s1Meta.text.slice(0, 220))
const domainTab = await evaluate(`(() => {
  const node = [...document.querySelectorAll('.range-tab')].find((n) => n.innerText.includes('按域名'))
  return node ? { disabled: node.getAttribute('aria-disabled'), className: node.className } : null
})()`)
check('按域名（需后端支持） is rendered disabled', domainTab?.disabled === 'true' && String(domainTab?.className).includes('disabled'), domainTab)

// ---------------------------------------------------------------- 2) exit confirm guard
await fillEl('[data-testid="batch-prefix-input"]', '/api/tmp/')
await clickEl('[data-testid="batch-cancel"]')
await waitFor(`(() => {
  const box = document.querySelector('.el-message-box')
  return Boolean(box) && box.getClientRects().length > 0
})()`, 8000, 'exit confirm dialog')
const exitText = await evaluate(`document.querySelector('.el-message-box').innerText.replace(/\\s+/g, ' ').trim()`)
check('closing a dirty wizard asks 退出批量 Mock？ with the no-save copy',
  exitText.includes('退出批量 Mock？') && exitText.includes('退出后当前配置不会保存；已生成的规则不受影响。'), exitText)
check('exit confirm offers 继续编辑 / 退出',
  exitText.includes('继续编辑') && exitText.includes('退出'), exitText)
await shot('02-exit-confirm')
await clickTextEl('.el-message-box__btns button', '继续编辑')
await sleep(350)
check('继续编辑 keeps the wizard open', await evaluate(visible('[data-testid="batch-wizard-dialog"]')))

// ---------------------------------------------------------------- 3) S1 validation
await fillEl('[data-testid="batch-prefix-input"]', '/**')
await waitFor(visible('[data-testid="batch-root-error"]'), 6000, 'root wildcard error')
const rootError = await evaluate(textOf('[data-testid="batch-root-error"]'))
check('root /** is rejected with the readable error',
  rootError.includes('不支持根级通配，会吞掉整站所有接口'), rootError)
check('root rejection offers 改为 /api/** and 改为 /api/pay/** and points to 从文档导入',
  rootError.includes('改为 /api/**') && rootError.includes('改为 /api/pay/**') && rootError.includes('从文档导入'), rootError)
const nextDisabledForRoot = await evaluate(`document.querySelector('[data-testid="batch-next"]').disabled`)
check('root wildcard disables 下一步', nextDisabledForRoot === true, nextDisabledForRoot)
await shot('03-root-wildcard-blocked')

await clickTextEl('[data-testid="batch-root-error"] button', '/api/pay/**')
await sleep(250)
const afterSuggestion = await evaluate(inputValueExpr('[data-testid="batch-prefix-input"]'))
check('rewrite suggestion fills /api/pay/**', afterSuggestion === '/api/pay/**', afterSuggestion)
check('root error clears after applying the suggestion',
  !(await evaluate(visible('[data-testid="batch-root-error"]'))))

await fillEl('[data-testid="batch-prefix-input"]', '  /api/pay/*  ')
await waitText('.wizard-main', '已规范化：', 6000)
const normalizedText = await evaluate(textOf('.wizard-main'))
check('prefix normalization strips whitespace and trailing wildcard into /api/pay/**',
  normalizedText.includes('已规范化：') && normalizedText.includes('/api/pay/**'), normalizedText.slice(0, 240))

await fillEl('[data-testid="batch-prefix-input"]', '/api')
await waitFor(visible('[data-testid="batch-wide-warning"]'), 6000, 'wide prefix warning')
const wideText = await evaluate(textOf('[data-testid="batch-wide-warning"]'))
check('single-segment prefix shows the wide warning without blocking',
  wideText.includes('比较宽') && wideText.includes('/api'), wideText)
await fillEl('[data-testid="batch-prefix-input"]', '/api/pay/')
await waitText('.preview-panel', '/api/pay/**', 6000)
const previewBadge = await evaluate(textOf('.wizard-side .preview-panel'))
check('preview panel shows 1 条通配规则 for prefix mode', previewBadge.includes('1 条通配规则'), previewBadge.slice(0, 200))

// ---------------------------------------------------------------- 4) S2 conditions + validation
await clickEl('[data-testid="batch-next"]')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('统一条件（可选）')`, 8000, 'step 2 renders')
const s2Text = await evaluate(textOf('[data-testid="batch-wizard"]'))
check('S2 empty condition state explains the batch applies to all matching requests',
  s2Text.includes('未设置统一条件 · 这批接口对所有符合路径与方法的请求生效。'), s2Text.slice(0, 200))
check('S2 shows the three return strategies',
  s2Text.includes('统一响应体') && s2Text.includes('按 OpenAPI 文档批量生成') && s2Text.includes('从最近请求录制生成'), true)
const namePlaceholder = await evaluate(inputPlaceholderExpr('[data-testid="batch-rule-name"]'))
check('rule name placeholder defaults to /api/pay 前缀 Mock', namePlaceholder === '/api/pay 前缀 Mock', namePlaceholder)

await clickEl('[data-testid="batch-add-condition"]')
await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')]
  .some((n) => n.getClientRects().length > 0 && n.innerText.trim() === 'Header')`, 6000, 'condition dropdown opens')
const conditionMenu = await evaluate(`[...document.querySelectorAll('.el-dropdown-menu__item')]
  .filter((n) => n.getClientRects().length > 0).map((n) => n.innerText.trim())`)
check('condition source menu lists Header / Query / Body and disables 来源 IP',
  conditionMenu.includes('Header') && conditionMenu.includes('Query') && conditionMenu.includes('Body')
    && conditionMenu.some((t) => t.includes('来源 IP（需后端支持）')), conditionMenu)
await clickTextEl('.el-dropdown-menu__item', 'Header')
await waitFor(`document.querySelectorAll('[data-testid="batch-condition-row"]').length === 1`, 6000, 'condition row added')
await fillEl('[data-testid="batch-condition-row"] .cond-field', 'X-Mock-Case')
await fillEl('[data-testid="batch-condition-row"] .cond-value', 'batch-ui')
await waitFor(`document.querySelector('.caller-example')?.innerText.includes('X-Mock-Case')`, 6000, 'caller example')
const callerExample = await evaluate(textOf('.caller-example'))
check('condition row shows a caller-perspective example with the Header',
  callerExample.includes('X-Mock-Case: batch-ui'), callerExample)

// Invalid JSON blocks the next step; fixing it clears the error.
await fillEl('[data-testid="batch-unified-body"]', '{"code": 0,')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('响应体不是合法的 JSON')`, 6000, 'json error')
const nextDisabledForJson = await evaluate(`document.querySelector('[data-testid="batch-next"]').disabled`)
check('invalid JSON shows inline error and disables 下一步', nextDisabledForJson === true, nextDisabledForJson)
const validBody = JSON.stringify({ code: 0, message: 'batch-ui-ok', data: {} }, null, 2)
await fillEl('[data-testid="batch-unified-body"]', validBody)
await waitFor(`!document.querySelector('[data-testid="batch-next"]').disabled`, 6000, 'json error clears')
check('valid JSON re-enables 下一步', true)
const contentTypeText = await evaluate(`(() => {
  const inputs = [...document.querySelectorAll('[data-testid="batch-wizard"] input')]
  return inputs.some((n) => n.value === 'application/json')
})()`)
check('Content-Type is fixed to application/json', contentTypeText === true)
await shot('04-step2-conditions')

// --- 「响应方式」live 中招 notice (item 3): in step 2, selecting 超时/断连 surfaces a same-screen
// warning tied to the current range; 正常 never shows it. The count itself is locked by vitest.
const respCards = await evaluate(`[...document.querySelectorAll(
  '[data-testid="batch-response-reset"], [data-testid="batch-response-timeout"], [data-testid="batch-response-normal"]'
)].filter((n) => n.getClientRects().length > 0).length`)
check('S2 renders 正常/超时/断连 response preset cards', respCards === 3, respCards)
check('S2 starts with no 中招 warning (default 正常, no false trigger)',
  await evaluate(`!document.querySelector('[data-testid="batch-fault-batch-alert"]')`))
await clickEl('[data-testid="batch-response-reset"]')
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="batch-fault-batch-alert"]')
  return Boolean(node) && node.getClientRects().length > 0
})()`, 6000, 'batch fault notice appears for 断连')
const faultNoticeReset = await evaluate(textOf('[data-testid="batch-fault-batch-alert"]'))
check('断连 shows a same-screen 本批都会中招 count tied to the current range',
  faultNoticeReset.includes('中招') && /\d+\s*(条|个)|勾选接口后/.test(faultNoticeReset)
    && faultNoticeReset.includes('断连'), faultNoticeReset)
await clickEl('[data-testid="batch-response-timeout"]')
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="batch-fault-batch-alert"]')
  return Boolean(node) && node.innerText.includes('超时')
})()`, 6000, 'fault notice updates to 超时')
const faultNoticeTimeout = await evaluate(textOf('[data-testid="batch-fault-batch-alert"]'))
check('切到超时后提示同步为超时', faultNoticeTimeout.includes('超时'), faultNoticeTimeout)
await shot('04b-response-fault-notice')
await clickEl('[data-testid="batch-response-normal"]')
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="batch-fault-batch-alert"]')
  return !node || node.getClientRects().length === 0
})()`, 6000, 'fault notice clears after 正常')
check('回到正常后不再显示中招提示', true)
// The summary must reflect 正常 again once we advance.
await clickEl('[data-testid="batch-next"]')

// ---------------------------------------------------------------- 5) S3 summary + create
await waitFor(`(() => {
  const btn = document.querySelector('[data-testid="batch-primary"]')
  return Boolean(btn) && btn.getClientRects().length > 0 && btn.innerText.includes('生成并启用')
})()`, 15000, 'step 3 preview ready')
await waitFor(`document.querySelectorAll('[data-testid="batch-summary-grid"] .summary-item').length === 9`, 8000, '9 summary items')
await waitFor(`document.querySelectorAll('[data-testid="batch-preview-table"] .el-table__body tbody tr').length >= 1`, 8000, 'S3 preview rows')
const s3 = await evaluate(`(() => {
  const body = document.querySelector('[data-testid="batch-wizard"]')
  return {
    text: body.innerText.replace(/\\s+/g, ' ').trim(),
    summaryCount: document.querySelectorAll('[data-testid="batch-summary-grid"] .summary-item').length,
    modeItem: [...document.querySelectorAll('[data-testid="batch-summary-grid"] .summary-item')]
      .map((n) => n.innerText.replace(/\\s+/g, ' ').trim())
      .find((t) => t.includes('响应方式')) || '',
    rows: [...document.querySelectorAll('[data-testid="batch-preview-table"] .el-table__body tbody tr')]
      .map((tr) => tr.innerText.replace(/\\s+/g, ' ').trim()),
    primary: document.querySelector('[data-testid="batch-primary"]').innerText.trim(),
    behaviors: document.querySelectorAll('.behavior-list li').length
  }
})()`)
check('S3 renders all 9 summary items', s3.summaryCount === 9, s3.summaryCount)
check('S3 summary shows 响应方式 defaulting to 正常返回',
  s3.modeItem.includes('响应方式') && s3.modeItem.includes('正常返回'), s3.modeItem)
check('S3 preview table lists the wildcard rule with 通配 and 启用 · 200',
  s3.rows.length === 1 && s3.rows[0].includes('/api/pay/**') && s3.rows[0].includes('通配')
    && s3.rows[0].includes('X-Mock-Case') && s3.rows[0].includes('启用 · 200'), s3.rows)
check('S3 lists 4 生效后的行为 items', s3.behaviors === 4, s3.behaviors)
check('S3 primary button reads 生成并启用 1 条规则', s3.primary.includes('生成并启用 1 条规则'), s3.primary)
const enableChecked = await evaluate(checkboxStateExpr('[data-testid="batch-enable-checkbox"]'))
check('生成后立即启用 is checked by default', enableChecked === true, enableChecked)
await shot('05-step3-confirm')

await clickEl('[data-testid="batch-primary"]')
await waitFor(`(() => {
  const banner = document.querySelector('[data-testid="batch-success-banner"]')
  return Boolean(banner) && banner.getClientRects().length > 0
})()`, 15000, 'step 4 success')
const s4 = await evaluate(`(() => {
  const url = document.querySelector('[data-testid="batch-result-url"]')?.innerText || ''
  const curl = document.querySelector('[data-testid="batch-result-curl"]')?.innerText || ''
  const banner = document.querySelector('[data-testid="batch-success-banner"]')?.innerText || ''
  const chips = [...document.querySelectorAll('.chip-row .req-chip')].map((n) => n.innerText.trim())
  return { url, curl, banner, chips }
})()`)
check('S4 success banner says 已生成，立即生效', s4.banner.includes('已生成，立即生效'), s4.banner)
check('S4 shows the mock entry URL with X-Mock-Env', s4.url.includes(`/mock/${projectCode}/api/pay/`), s4.url)
check('S4 curl carries X-Mock-Env and the condition header',
  s4.curl.includes(`X-Mock-Env: dev`) && s4.curl.includes(`X-Mock-Case: batch-ui`) && s4.curl.includes('curl'), s4.curl)
check('S4 chips list X-Mock-Env and the condition',
  s4.chips.some((t) => t.includes('X-Mock-Env: dev')) && s4.chips.some((t) => t.includes('X-Mock-Case')), s4.chips)
await shot('06-step4-success')

await clickEl('[data-testid="batch-test-call"]')
await waitFor(visible('[data-testid="batch-test-result"]'), 12000, '试试调用 result')
const testResult = await evaluate(`(() => {
  const card = document.querySelector('[data-testid="batch-test-result"]')
  return card ? card.innerText.replace(/\\s+/g, ' ').trim() : ''
})()`)
check('试试调用 hits the real /mock entry and shows 200 with 命中规则',
  testResult.includes('状态码 200') && testResult.includes('命中规则 #') && testResult.includes('batch-ui-ok'), testResult.slice(0, 300))
await shot('07-step4-test-result')

await clickEl('[data-testid="batch-view-rules"]')
await waitWizardClosed()
await waitFor(`(() => {
  const row = [...document.querySelectorAll('.rule-item')]
    .find((n) => n.innerText.includes('/api/pay/**'))
  return Boolean(row) && row.innerText.includes('通配')
})()`, 12000, 'wildcard rule visible in list')
await waitText('[data-testid="batch-selected-count"]', '已选 1', 8000)
check('rule list flags the wildcard rule with 通配 and selects created rules', true)

// Verify the stored rule (condition + body) through the page's own API context.
const storedAfterCreate = await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)})
  const list = await res.json()
  const rule = list.find((item) => item.path === '/api/pay/**')
  if (!rule) return null
  const parse = (value) => {
    if (typeof value !== 'string') return value
    try { return JSON.parse(value) } catch (error) { return value }
  }
  return {
    id: rule.id,
    conditions: parse(rule.matchConditions),
    body: parse(rule.responseBody),
    statusCode: rule.statusCode,
    enabled: rule.enabled
  }
})()`)
check('stored wildcard rule carries X-Mock-Case=equals=batch-ui and the JSON body',
  Boolean(storedAfterCreate)
    && Array.isArray(storedAfterCreate.conditions)
    && storedAfterCreate.conditions.some((c) => c.source === 'HEADER' && c.field === 'X-Mock-Case' && c.operator === 'equals' && c.value === 'batch-ui')
    && storedAfterCreate.body?.message === 'batch-ui-ok', storedAfterCreate)
const wildcardRuleId = storedAfterCreate?.id

// ---------------------------------------------------------------- 6) batch 加条件 / 改响应
await clickEl('[data-testid="batch-open-conditions"]')
await waitFor(visible('[data-testid="batch-conditions-dialog"]'), 10000, 'conditions dialog opens')
await fillEl('[data-testid="batch-conditions-row"] .cond-field', 'X-Tenant')
await fillEl('[data-testid="batch-conditions-row"] .cond-value', 't1')
await waitFor(`document.querySelector('[data-testid="batch-conditions-dialog"]').innerText.includes('将影响 1 条规则')`, 12000, 'conditions dry-run')
const condDialogText = await evaluate(textOf('[data-testid="batch-conditions-dialog"]'))
check('加条件 dialog explains AND append and previews affected count',
  condDialogText.includes('原条件会保留并与新条件同时生效（AND）') && condDialogText.includes('将影响 1 条规则'), condDialogText.slice(0, 220))
await waitFor(`!document.querySelector('[data-testid="batch-conditions-commit"]').disabled`, 12000, 'conditions commit enabled')
const condCommitLabel = await evaluate(textOf('[data-testid="batch-conditions-commit"]'))
check('加条件 commit button reads 确认修改 1 条', condCommitLabel.includes('确认修改 1 条'), condCommitLabel)
await shot('08-batch-conditions')
await clickEl('[data-testid="batch-conditions-commit"]')
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="batch-conditions-dialog"]')
  return !node || node.getClientRects().length === 0
})()`, 12000, 'conditions dialog closes')
await waitFor(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)})
  const list = await res.json()
  const rule = list.find((item) => item.id === ${Number(wildcardRuleId)})
  if (!rule) return false
  const parsed = typeof rule.matchConditions === 'string' ? JSON.parse(rule.matchConditions) : rule.matchConditions
  return Array.isArray(parsed) && parsed.length === 2
    && parsed.some((c) => c.field === 'X-Tenant' && c.value === 't1')
    && parsed.some((c) => c.field === 'X-Mock-Case' && c.value === 'batch-ui')
})()`, 12000, 'conditions persisted')

// Select the rule again (batch refresh clears the selection), then 改响应.
await clickCheckbox(`.rule-item[data-rule-id="${Number(wildcardRuleId)}"] .row-check`)
await waitText('[data-testid="batch-selected-count"]', '已选 1', 8000)
await clickEl('[data-testid="batch-open-response"]')
await waitFor(visible('[data-testid="batch-response-dialog"]'), 10000, 'response dialog opens')
await waitFor(`document.querySelector('[data-testid="batch-response-dialog"]').innerText.includes('将覆盖 1 条规则')`, 8000, 'response dialog copy')
const responseDialogText = await evaluate(textOf('[data-testid="batch-response-dialog"]'))
check('改响应 dialog keeps matching conditions and states overwrite semantics',
  responseDialogText.includes('将覆盖 1 条规则的响应状态码与响应体') && responseDialogText.includes('匹配条件保持不变'), responseDialogText.slice(0, 220))
const updatedBody = JSON.stringify({ code: 0, message: 'batch-resp', data: { from: 'batch-dialogs' } }, null, 2)
await fillEl('[data-testid="batch-response-body"]', updatedBody)
await waitFor(`document.querySelector('[data-testid="batch-response-dialog"]').innerText.includes('当前响应一致')`, 12000, 'response dry-run consistent')
await waitFor(`!document.querySelector('[data-testid="batch-response-commit"]').disabled`, 8000, 'response commit enabled')
const respCommitLabel = await evaluate(textOf('[data-testid="batch-response-commit"]'))
check('改响应 commit button reads 确认修改 1 条', respCommitLabel.includes('确认修改 1 条'), respCommitLabel)
await shot('09-batch-response')
await clickEl('[data-testid="batch-response-commit"]')
await waitFor(`(() => {
  const node = document.querySelector('[data-testid="batch-response-dialog"]')
  return !node || node.getClientRects().length === 0
})()`, 12000, 'response dialog closes')
await waitFor(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)})
  const list = await res.json()
  const rule = list.find((item) => item.id === ${Number(wildcardRuleId)})
  if (!rule) return false
  const parsedBody = typeof rule.responseBody === 'string' ? JSON.parse(rule.responseBody) : rule.responseBody
  const parsedConds = typeof rule.matchConditions === 'string' ? JSON.parse(rule.matchConditions) : rule.matchConditions
  return parsedBody && parsedBody.message === 'batch-resp'
    && Number(rule.statusCode) === 200 && Array.isArray(parsedConds) && parsedConds.length === 2
})()`, 12000, 'response persisted with conditions intact')

const trafficAfterBatch = await evaluate(`(async () => {
  const hit = await fetch(${JSON.stringify(`/mock/${projectCode}/api/pay/orders`)}, {
    headers: { 'X-Mock-Env': 'dev', 'X-Mock-Case': 'batch-ui', 'X-Tenant': 't1' }
  })
  const hitBody = await hit.json().catch(() => null)
  const miss = await fetch(${JSON.stringify(`/mock/${projectCode}/api/pay/orders`)}, {
    headers: { 'X-Mock-Env': 'dev', 'X-Mock-Case': 'batch-ui' }
  })
  return { hitStatus: hit.status, hitBody, missStatus: miss.status }
})()`)
check('batch 改响应 takes effect on /mock (with both headers 200 batch-resp, missing X-Tenant 404)',
  trafficAfterBatch.hitStatus === 200 && trafficAfterBatch.hitBody?.message === 'batch-resp'
    && trafficAfterBatch.missStatus === 404, trafficAfterBatch)

// ---------------------------------------------------------------- 7) duplicate conflict prompt
await clickEl('[data-testid="batch-mock-entry"]')
await waitFor(visible('[data-testid="batch-wizard-dialog"]'), 10000, 'wizard reopens')
await fillEl('[data-testid="batch-prefix-input"]', '/api/pay/')
await clickEl('[data-testid="batch-next"]')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('统一条件（可选）')`, 8000, 'step 2 again')
// Duplicate detection compares method + path + conditions, so reproduce the stored condition set.
await clickEl('[data-testid="batch-add-condition"]')
await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')]
  .some((n) => n.getClientRects().length > 0 && n.innerText.trim() === 'Header')`, 6000, 'condition menu 1')
await clickTextEl('.el-dropdown-menu__item', 'Header')
await waitFor(`document.querySelectorAll('[data-testid="batch-condition-row"]').length === 1`, 6000, 'condition row 1')
await fillEl('[data-testid="batch-condition-row"] .cond-field', 'X-Mock-Case', 0)
await fillEl('[data-testid="batch-condition-row"] .cond-value', 'batch-ui', 0)
await clickEl('[data-testid="batch-add-condition"]')
await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')]
  .some((n) => n.getClientRects().length > 0 && n.innerText.trim() === 'Header')`, 6000, 'condition menu 2')
await clickTextEl('.el-dropdown-menu__item', 'Header')
await waitFor(`document.querySelectorAll('[data-testid="batch-condition-row"]').length === 2`, 6000, 'condition row 2')
await fillEl('[data-testid="batch-condition-row"] .cond-field', 'X-Tenant', 1)
await fillEl('[data-testid="batch-condition-row"] .cond-value', 't1', 1)
await waitFor(`!document.querySelector('[data-testid="batch-next"]').disabled`, 6000, 'step 2 valid with 2 conditions')
await clickEl('[data-testid="batch-next"]')
await waitFor(`(() => {
  const btn = document.querySelector('[data-testid="batch-primary"]')
  return Boolean(btn) && btn.getClientRects().length > 0 && btn.innerText.includes('生成并启用')
    && !btn.disabled && !btn.classList.contains('is-loading')
    && document.querySelectorAll('[data-testid="batch-summary-grid"] .summary-item').length === 9
})()`, 15000, 'step 3 preview again')
await clickEl('[data-testid="batch-primary"]')
await waitFor(visible('[data-testid="batch-conflict-dialog"]'), 12000, 'conflict dialog opens')
const conflict = await evaluate(`(() => {
  const dialog = document.querySelector('[data-testid="batch-conflict-dialog"]')
  const primary = dialog.querySelector('[data-testid="batch-conflict-open-existing"]')
  return {
    text: dialog.innerText.replace(/\\s+/g, ' ').trim(),
    openPrimary: Boolean(primary) && primary.className.includes('el-button--primary'),
    openLabel: primary ? primary.innerText.trim() : '',
    forceLabel: dialog.querySelector('[data-testid="batch-conflict-force"]')?.innerText.trim() || ''
  }
})()`)
check('duplicate preview opens 已存在相同路径的规则 without overwriting',
  conflict.text.includes('已存在相同路径的规则') && conflict.text.includes('不会静默覆盖已有规则'), conflict.text.slice(0, 240))
check('conflict dialog defaults its primary action to 打开已有规则 and offers 仍然新建重复规则',
  conflict.openPrimary && conflict.openLabel.includes('打开已有规则') && conflict.forceLabel.includes('仍然新建重复规则'),
  { openPrimary: conflict.openPrimary, openLabel: conflict.openLabel, forceLabel: conflict.forceLabel })
await shot('10-conflict-dialog')
await clickEl('[data-testid="batch-conflict-open-existing"]')
await waitWizardClosed()
await waitFor(`(() => {
  const host = document.querySelector('.path-input')
  const input = host && (host.tagName === 'INPUT' ? host : host.querySelector('input'))
  return Boolean(input) && input.value === '/api/pay/**'
})()`, 10000, 'existing rule opens prefilled')
check('打开已有规则 closes the wizard and opens the existing wildcard rule', true)

// ---------------------------------------------------------------- 8) row menu 加精确例外
const clickWildcardMenu = `(() => {
  const row = [...document.querySelectorAll('.rule-item')].find((n) => n.innerText.includes('/api/pay/**'))
  if (!row) return 'missing-row'
  const btn = row.querySelector('.row-more-btn')
  if (!btn) return 'missing-btn'
  btn.click()
  return 'clicked'
})()`
await evaluate(clickWildcardMenu)
await waitFor(`[...document.querySelectorAll('.el-dropdown-menu__item')]
  .some((n) => n.getClientRects().length > 0 && n.innerText.includes('加精确例外'))`, 8000, 'row menu opens')
await clickTextEl('.el-dropdown-menu__item', '加精确例外')
await waitFor(visible('.exact-exception-banner'), 10000, 'exact exception banner')
const exactBanner = await evaluate(`(() => {
  const host = document.querySelector('.path-input')
  const input = host && (host.tagName === 'INPUT' ? host : host.querySelector('input'))
  const banner = document.querySelector('.exact-exception-banner')
  return {
    path: input ? input.value : '',
    preview: banner?.querySelector('.exact-exception-preview')?.innerText.trim() || '',
    hint: banner?.innerText.replace(/\\s+/g, ' ').trim() || '',
    batchLink: document.querySelector('.path-batch-link')?.innerText.trim() || ''
  }
})()`)
check('加精确例外 prefills /api/pay/ from the wildcard rule',
  exactBanner.path === '/api/pay/' && exactBanner.preview.includes('原命中 /api/pay/**') && exactBanner.preview.includes('保存后命中 /api/pay/'), exactBanner)
await fillEl('.path-input', '/api/pay/settlements')
await waitFor(`document.querySelector('.exact-exception-preview')?.innerText.includes('保存后命中 /api/pay/settlements')`, 6000, 'exact exception preview updates')
check('path field links to 批量 Mock for prefix-wide coverage',
  exactBanner.batchLink.includes('想一次覆盖整个前缀？用「批量 Mock」'), exactBanner.batchLink)
await shot('11-exact-exception')

// ---------------------------------------------------------------- 9) draft mode
await clickEl('[data-testid="batch-mock-entry"]')
await waitFor(visible('[data-testid="batch-wizard-dialog"]'), 10000, 'wizard opens for draft')
await fillEl('[data-testid="batch-prefix-input"]', '/api/draft/')
await clickEl('[data-testid="batch-next"]')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('统一条件（可选）')`, 8000, 'draft step 2')
await clickEl('[data-testid="batch-next"]')
await waitFor(`(() => {
  const btn = document.querySelector('[data-testid="batch-primary"]')
  return Boolean(btn) && btn.getClientRects().length > 0 && btn.innerText.includes('生成并启用')
    && !btn.disabled && !btn.classList.contains('is-loading')
    && document.querySelectorAll('[data-testid="batch-summary-grid"] .summary-item').length === 9
})()`, 15000, 'draft step 3 preview')
await clickCheckbox('[data-testid="batch-enable-checkbox"]')
await waitFor(`(() => {
  const btn = document.querySelector('[data-testid="batch-primary"]')
  return Boolean(btn) && btn.innerText.includes('生成并保存为草稿（1 条）')
    && !btn.disabled && !btn.classList.contains('is-loading')
})()`, 6000, 'draft primary label')
const draftHint = await evaluate(textOf('[data-testid="batch-wizard"]'))
check('unchecking 生成后立即启用 switches label and hints 草稿不会响应任何流量',
  draftHint.includes('草稿不会响应任何流量，启用后可随时开启'), draftHint.slice(-260))
await clickEl('[data-testid="batch-primary"]')
await waitFor(visible('[data-testid="batch-success-banner"]'), 15000, 'draft success')
const draftSuccess = await evaluate(`(() => ({
  banner: document.querySelector('[data-testid="batch-success-banner"]').innerText.replace(/\\s+/g, ' ').trim(),
  hasTestCall: Boolean(document.querySelector('[data-testid="batch-test-call"]'))
    && document.querySelector('[data-testid="batch-test-call"]').getClientRects().length > 0,
  hasDraftAction: Boolean(document.querySelector('[data-testid="batch-view-rules-draft"]'))
    && document.querySelector('[data-testid="batch-view-rules-draft"]').getClientRects().length > 0
}))()`)
check('draft success page says 已保存为草稿 and hides 试试调用',
  draftSuccess.banner.includes('已保存为草稿') && !draftSuccess.hasTestCall && draftSuccess.hasDraftAction, draftSuccess)
await shot('12-draft-success')
await clickEl('[data-testid="batch-view-rules-draft"]')
await waitWizardClosed()
await waitFor(`(() => {
  const row = [...document.querySelectorAll('.rule-item')].find((n) => n.innerText.includes('/api/draft/**'))
  return Boolean(row) && row.innerText.includes('停用')
})()`, 12000, 'draft rule visible as 停用')
const draftTraffic = await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/mock/${projectCode}/api/draft/orders`)}, { headers: { 'X-Mock-Env': 'dev' } })
  return { status: res.status }
})()`)
check('draft rule does not answer /mock traffic (404)', draftTraffic.status === 404, draftTraffic)

// ---------------------------------------------------------------- 10) OpenAPI 选接口清单
await clickEl('[data-testid="batch-mock-entry"]')
await waitFor(visible('[data-testid="batch-wizard-dialog"]'), 10000, 'wizard opens for interfaces')
await clickEl('[data-testid="batch-range-interfaces"]')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('还没有选择 OpenAPI 文档')`, 8000, 'interface tab renders')
const fileInputNode = await send('DOM.querySelector', {
  nodeId: (await send('DOM.getDocument', { depth: -1 })).root.nodeId,
  selector: '[data-testid="batch-openapi-file"]'
})
if (!fileInputNode.nodeId) throw new Error('openapi file input not found')
await send('DOM.setFileInputFiles', { files: [openapiFile], nodeId: fileInputNode.nodeId })
await waitFor(`document.querySelectorAll('[data-testid="batch-interface-row"]').length >= 2`, 15000, 'openapi interfaces parsed')
const ifaceView = await evaluate(`(() => {
  const body = document.querySelector('[data-testid="batch-wizard"]')
  return {
    text: body.innerText.replace(/\\s+/g, ' ').trim(),
    rows: [...document.querySelectorAll('[data-testid="batch-interface-row"]')].map((n) => n.innerText.replace(/\\s+/g, ' ').trim()),
    footer: document.querySelector('[data-testid="batch-selection-footer"]')?.innerText.trim() || '',
    nextDisabled: document.querySelector('[data-testid="batch-next"]').disabled
  }
})()`)
check('OpenAPI upload lists interfaces with file chip and tag groups',
  ifaceView.rows.length === 2 && ifaceView.text.includes('pay-openapi.json')
    && ifaceView.rows.some((t) => t.includes('GET') && t.includes('/api/pay/orders'))
    && ifaceView.rows.some((t) => t.includes('POST') && t.includes('/api/pay/settlements')), ifaceView.rows)
check('0 selected shows 已选 0 个接口 · 至少勾选 1 个接口 and disables 下一步',
  ifaceView.footer.includes('已选 0 个接口') && ifaceView.footer.includes('至少勾选 1 个接口') && ifaceView.nextDisabled === true,
  { footer: ifaceView.footer, nextDisabled: ifaceView.nextDisabled })

await fillEl('[data-testid="batch-interface-search"]', 'settlements')
await waitFor(`document.querySelectorAll('[data-testid="batch-interface-row"]').length === 1`, 6000, 'search filters interfaces')
await fillEl('[data-testid="batch-interface-search"]', '')
await waitFor(`document.querySelectorAll('[data-testid="batch-interface-row"]').length >= 2`, 6000, 'search clears')
await clickCheckbox('[data-testid="batch-select-all"]')
await waitText('[data-testid="batch-selection-footer"]', '已选 2 个接口 · 将生成 2 条精确规则', 8000)
const ifacePreview = await evaluate(textOf('.wizard-side .preview-panel'))
check('selecting all shows N 条精确规则 in the preview panel', ifacePreview.includes('2 条精确规则'), ifacePreview.slice(0, 220))
check('interface selection enables 下一步', !(await evaluate(`document.querySelector('[data-testid="batch-next"]').disabled`)))
await shot('13-interfaces-selected')

await clickEl('[data-testid="batch-next"]')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('统一条件（可选）')`, 8000, 'interfaces step 2')
await clickEl('[data-testid="batch-strategy-openapi"]')
await waitFor(`document.querySelector('[data-testid="batch-wizard"]').innerText.includes('已选 2 个 OpenAPI 接口')`, 8000, 'openapi strategy copy')
await clickEl('[data-testid="batch-next"]')
await waitFor(`document.querySelectorAll('[data-testid="batch-preview-table"] .el-table__body tbody tr').length === 2`, 15000, '2 preview rows')
const ifaceS3 = await evaluate(`(() => ({
  rows: [...document.querySelectorAll('[data-testid="batch-preview-table"] .el-table__body tbody tr')]
    .map((tr) => tr.innerText.replace(/\\s+/g, ' ').trim()),
  primary: document.querySelector('[data-testid="batch-primary"]').innerText.trim()
}))()`)
check('S3 previews 2 exact interface rules',
  ifaceS3.rows.length === 2 && ifaceS3.rows.some((t) => t.includes('/api/pay/orders'))
    && ifaceS3.rows.some((t) => t.includes('/api/pay/settlements')), ifaceS3.rows)
check('S3 primary button reads 生成并启用 2 条规则', ifaceS3.primary.includes('生成并启用 2 条规则'), ifaceS3.primary)
await clickEl('[data-testid="batch-primary"]')
await waitFor(visible('[data-testid="batch-success-banner"]'), 15000, 'interfaces success')
const ifaceBanner = await evaluate(textOf('[data-testid="batch-success-banner"]'))
check('interface batch success says 已生成 2 条规则并立即启用',
  ifaceBanner.includes('已生成，立即生效') && ifaceBanner.includes('已生成 2 条规则'), ifaceBanner)
await shot('14-interfaces-success')
await clickEl('[data-testid="batch-view-rules"]')
await waitWizardClosed()
await waitFor(`(() => {
  const rows = [...document.querySelectorAll('.rule-item')].map((n) => n.innerText)
  return rows.some((t) => t.includes('/api/pay/orders')) && rows.some((t) => t.includes('/api/pay/settlements'))
})()`, 12000, 'exact interface rules visible')
const exactRules = await evaluate(`(async () => {
  const res = await fetch(${JSON.stringify(`/api/projects/${projectId}/http-rules`)})
  const list = await res.json()
  return list.filter((item) => item.path === '/api/pay/orders' || item.path === '/api/pay/settlements')
    .map((item) => ({ id: item.id, method: item.method, path: item.path, statusCode: item.statusCode }))
})()`)
check('stored interface batch created 2 exact rules with methods from the document',
  exactRules.length === 2
    && exactRules.some((r) => r.method === 'GET' && r.path === '/api/pay/orders')
    && exactRules.some((r) => r.method === 'POST' && r.path === '/api/pay/settlements'), exactRules)

// ---------------------------------------------------------------- 11) production environment
await goto(`/p/${projectCode}/e/prod/http-rules`)
await waitFor(`Boolean(document.querySelector('[data-testid="batch-mock-entry"]'))`, 15000, 'prod page renders')
const prodEntry = await evaluate(`(() => {
  const btn = document.querySelector('[data-testid="batch-mock-entry"]')
  return {
    disabled: Boolean(btn.disabled),
    className: btn.className,
    title: btn.getAttribute('title') || '',
    hasGuard: document.body.innerText.includes('生产环境禁止 Mock：不会新建、启用、导入或修改任何规则') || document.body.innerText.includes('生产环境禁止 Mock'),
    banner: [...document.querySelectorAll('.el-alert')].map((n) => n.innerText.replace(/\\s+/g, ' ').trim()).find((t) => t.includes('生产环境')) || ''
  }
})()`)
check('production environment disables 批量 Mock with 生产环境禁止 Mock reason',
  prodEntry.disabled && prodEntry.className.includes('is-disabled') && prodEntry.title.includes('生产环境禁止 Mock'), prodEntry)
check('production page shows the production guard notice', prodEntry.hasGuard, prodEntry)
await evaluate(click('[data-testid="batch-mock-entry"]'))
await sleep(350)
check('disabled production entry cannot open the wizard',
  !(await evaluate(visible('[data-testid="batch-wizard-dialog"]'))))
await clickTextEl('[data-testid="rules-view-switch"] .el-radio-button', '按规则')
await waitFor(visible('[data-testid="batch-mock-empty-entry"]'), 8000, 'prod empty state entry')
const prodEmpty = await evaluate(`(() => {
  const btn = document.querySelector('[data-testid="batch-mock-empty-entry"]')
  return { disabled: Boolean(btn.disabled), title: btn.getAttribute('title') || '', text: btn.innerText.trim() }
})()`)
check('production empty state promotes 批量 Mock but keeps it disabled with the reason',
  prodEmpty.disabled && prodEmpty.title.includes('生产环境禁止 Mock') && prodEmpty.text.includes('批量 Mock（推荐）'), prodEmpty)
await shot('15-production-disabled')

console.error(`${failures.length ? 'FAIL' : 'PASS'} ${JSON.stringify({ ...results, failures })}`)
console.log(JSON.stringify({ ...results, failures }, null, 2))
ws.close()
if (failures.length) process.exit(1)
