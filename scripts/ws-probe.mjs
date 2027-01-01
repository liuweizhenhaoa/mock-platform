// WebSocket mock probe (R43): connects to a mock-ws URL, sends each message in order, waits
// for a reply per message, and prints one JSON line describing the session outcome.
//
// Usage: node scripts/ws-probe.mjs <ws-url> [message ...]
//   Token __BIG__ sends a 70000-byte message (exceeds the 64KB mock limit).
//   With no messages it only waits for open and captures any immediate server close.
// Output: {"opened":bool,"replies":[...],"closed":{"code":1003,"reason":"..."}|null,"error":null}
const [url, ...rawMessages] = process.argv.slice(2)
if (!url) {
  console.error('usage: node scripts/ws-probe.mjs <ws-url> [message ...]')
  process.exit(2)
}
const messages = rawMessages.map((m) => (m === '__BIG__' ? 'x'.repeat(70000) : m))
const result = { opened: false, replies: [], closed: null, error: null }
const received = []
const waiters = []
let ws
let closeResolve
const closePromise = new Promise((resolve) => { closeResolve = resolve })

function onMessage(data) {
  const text = typeof data === 'string'
    ? data
    : `[binary ${data?.byteLength ?? data?.size ?? 0}]`
  if (waiters.length) waiters.shift().resolve(text)
  else received.push(text)
}

function nextMessage(ms = 4000) {
  if (received.length) return Promise.resolve(received.shift())
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      const idx = waiters.indexOf(entry)
      if (idx >= 0) waiters.splice(idx, 1)
      reject(new Error('message timeout'))
    }, ms)
    const entry = {
      resolve: (v) => { clearTimeout(timer); resolve(v); },
      reject: (e) => { clearTimeout(timer); reject(e); }
    }
    waiters.push(entry)
  })
}

function onClose() {
  while (waiters.length) {
    waiters.shift().reject(new Error(`closed ${result.closed?.code} ${result.closed?.reason}`))
  }
}

try {
  ws = new WebSocket(url)
  ws.addEventListener('message', (e) => onMessage(e.data))
  ws.addEventListener('close', (e) => {
    result.closed = { code: e.code, reason: e.reason || '' }
    onClose()
    closeResolve()
  })
  ws.addEventListener('error', () => { result.error = result.error || 'websocket error' })

  result.opened = await new Promise((resolve) => {
    const timer = setTimeout(() => resolve(false), 8000)
    ws.addEventListener('open', () => { clearTimeout(timer); resolve(true) })
    ws.addEventListener('close', () => { clearTimeout(timer); resolve(false) })
  })

  if (result.opened) {
    for (const msg of messages) {
      ws.send(msg)
      result.replies.push(await nextMessage())
    }
    // Give the server a beat to send a close frame after the last exchange.
    await Promise.race([closePromise, new Promise((r) => setTimeout(r, 300))])
  } else {
    await Promise.race([closePromise, new Promise((r) => setTimeout(r, 1500))])
  }
} catch (e) {
  result.error = e.message
} finally {
  try { ws?.close() } catch { /* already closed */ }
  console.log(JSON.stringify(result))
  setTimeout(() => process.exit(0), 50)
}
