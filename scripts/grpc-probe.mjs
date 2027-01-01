// gRPC mock probe (R44): speaks gRPC unary over cleartext HTTP/2 with Node's built-in http2
// module (no extra dependencies). Sends one framed message and reports the status + reply.
//
// Usage: node scripts/grpc-probe.mjs <port> <project|-> <env|-> <fullMethod> <payloadText>
//   project '-' omits the x-mock-project metadata header; env '-' omits x-mock-env.
// Output JSON: {"httpStatus":200,"grpcStatus":0,"grpcMessage":"","payloadText":"...",
//               "payloadBase64":"...","error":null}
import http2 from 'node:http2'

const [port, project, env, fullMethod, payloadText = ''] = process.argv.slice(2)
if (!port || !fullMethod) {
  console.error('usage: node scripts/grpc-probe.mjs <port> <project|-> <env|-> <fullMethod> <payload>')
  process.exit(2)
}

let done = false
function finish(result) {
  if (done) return
  done = true
  console.log(JSON.stringify(result))
  try { client.close() } catch { /* ignore */ }
  setTimeout(() => process.exit(0), 30)
}

const client = http2.connect(`http://127.0.0.1:${port}`)
client.on('error', (e) => finish({ error: e.message }))

const headers = {
  ':method': 'POST',
  ':path': fullMethod,
  'content-type': 'application/grpc',
  'te': 'trailers'
}
if (project !== '-') headers['x-mock-project'] = project
if (env !== '-') headers['x-mock-env'] = env

const req = client.request(headers)
let responseHeaders = {}
let trailers = null
const chunks = []
req.on('response', (h) => { responseHeaders = h })
req.on('trailers', (t) => { trailers = t })
req.on('data', (c) => chunks.push(c))
req.setTimeout(6000, () => finish({ error: 'timeout' }))
req.on('error', (e) => finish({ error: e.message }))
req.on('end', () => {
  const buf = Buffer.concat(chunks)
  let payload = Buffer.alloc(0)
  if (buf.length >= 5) {
    const len = buf.readUInt32BE(1)
    payload = buf.subarray(5, Math.min(buf.length, 5 + len))
  }
  const rawStatus = (trailers && trailers['grpc-status']) ?? responseHeaders['grpc-status'] ?? ''
  const rawMessage = (trailers && trailers['grpc-message']) ?? responseHeaders['grpc-message'] ?? ''
  let message = String(rawMessage)
  try { message = decodeURIComponent(message) } catch { /* keep raw */ }
  finish({
    httpStatus: responseHeaders[':status'],
    grpcStatus: rawStatus === '' ? null : Number(rawStatus),
    grpcMessage: message,
    payloadText: payload.toString('utf8'),
    payloadBase64: payload.toString('base64')
  })
})

const msg = Buffer.from(payloadText, 'utf8')
const frame = Buffer.alloc(5 + msg.length)
frame.writeUInt8(0, 0)
frame.writeUInt32BE(msg.length, 1)
msg.copy(frame, 5)
req.end(frame)
