// Browser-side gate for the mock SDK's dev interception, production build non-interception and
// runtime environment guard. Driven by scripts/verify-frontend-sdk-prod-guard.sh, which starts an
// isolated platform, seeds rules, builds a minimal Vite app straight from the docs and drives
// headless Chrome over CDP. This module starts the fake real backend / third-party server (and, for
// the production run, the static server serving `dist`) and captures every request as JSONL
// evidence before printing a JSON list of checks.
//
// Required environment:
//   GUARD_MODE          dev | prod
//   GUARD_APP           origin the browser opens (dev server or production static server)
//   GUARD_CDP           Chrome DevTools endpoint
//   GUARD_REAL_PORT     fake real backend port
//   GUARD_THIRD_PORT    third-party (cross-origin) port
//   GUARD_EVIDENCE_DIR  directory for JSONL captures
//   GUARD_PROJECT       seeded project code
// Optional (prod):
//   GUARD_PROD_PORT     port of the production static server
//   GUARD_DIST_DIR      production build output directory
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';

const mode = process.env.GUARD_MODE || 'dev';
const appUrl = process.env.GUARD_APP;
const cdp = process.env.GUARD_CDP;
const realPort = Number(process.env.GUARD_REAL_PORT || 0);
const thirdPort = Number(process.env.GUARD_THIRD_PORT || 0);
const evidenceDir = process.env.GUARD_EVIDENCE_DIR;
const projectCode = process.env.GUARD_PROJECT || 'SDKGUARD';
const prodPort = Number(process.env.GUARD_PROD_PORT || 0);
const distDir = process.env.GUARD_DIST_DIR || '';

if (!appUrl || !cdp || !realPort || !thirdPort || !evidenceDir || !['dev', 'prod'].includes(mode)) {
  throw new Error('GUARD_MODE, GUARD_APP, GUARD_CDP, GUARD_REAL_PORT, GUARD_THIRD_PORT and GUARD_EVIDENCE_DIR are required');
}
if (mode === 'prod' && (!prodPort || !distDir)) {
  throw new Error('GUARD_PROD_PORT and GUARD_DIST_DIR are required in prod mode');
}

fs.mkdirSync(evidenceDir, { recursive: true });
const evidenceFile = (name) => path.join(evidenceDir, `${mode}-${name}.jsonl`);
const logs = {
  browserNetwork: evidenceFile('browser-network'),
  browserResponses: evidenceFile('browser-responses'),
  realBackend: evidenceFile('real-backend'),
  thirdParty: evidenceFile('third-party'),
  staticServer: evidenceFile('static-server')
};
for (const file of Object.values(logs)) {
  fs.writeFileSync(file, '');
}

function appendJsonl(file, entry) {
  fs.appendFileSync(file, `${JSON.stringify({ at: new Date().toISOString(), ...entry })}\n`);
}

function readJsonl(file) {
  if (!fs.existsSync(file)) return [];
  return fs.readFileSync(file, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line));
}

function headerValue(headers, name) {
  if (!headers) return '';
  const wanted = name.toLowerCase();
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() === wanted) return String(value);
  }
  return '';
}

function hasMockHeaders(headers) {
  return Boolean(headerValue(headers, 'x-mock-env') || headerValue(headers, 'x-mock-case'));
}

function readRequestBody(req) {
  return new Promise((resolve) => {
    const chunks = [];
    req.on('data', (chunk) => chunks.push(chunk));
    req.on('end', () => resolve(Buffer.concat(chunks)));
  });
}

const servers = [];
function track(server) {
  servers.push(server);
  return server;
}
function listen(server, port, label) {
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, '127.0.0.1', () => {
      server.removeListener('error', reject);
      resolve();
    });
  }).catch((error) => {
    throw new Error(`${label} failed to listen on ${port}: ${error.message}`);
  });
}
async function closeServers() {
  for (const server of servers) {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(() => resolve()));
  }
}

const checks = [];
function check(name, ok, detail) {
  checks.push({ name, ok: Boolean(ok), detail: detail === undefined ? null : detail });
}

// ---------------------------------------------------------------------------------------------
// Fake servers
// ---------------------------------------------------------------------------------------------

const realBackend = track(http.createServer(async (req, res) => {
  const raw = await readRequestBody(req);
  const bodyText = raw.toString('utf8');
  appendJsonl(logs.realBackend, {
    method: req.method,
    url: req.url,
    headers: req.headers,
    body: bodyText
  });
  const payload = JSON.stringify({
    source: 'real-backend',
    method: req.method,
    url: req.url,
    sawMockEnv: Boolean(req.headers['x-mock-env']),
    sawMockCase: Boolean(req.headers['x-mock-case']),
    receivedHeader: req.headers['x-business'] || null,
    body: bodyText
  });
  res.writeHead(200, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    'X-Real-Backend': '1'
  });
  res.end(payload);
}));

const thirdParty = track(http.createServer(async (req, res) => {
  await readRequestBody(req);
  appendJsonl(logs.thirdParty, {
    method: req.method,
    url: req.url,
    headers: req.headers
  });
  const cors = {
    'access-control-allow-origin': '*',
    'access-control-allow-methods': 'GET,POST,OPTIONS',
    'access-control-allow-headers': '*',
    'cache-control': 'no-store'
  };
  if (req.method === 'OPTIONS') {
    res.writeHead(204, cors);
    res.end();
    return;
  }
  res.writeHead(200, {
    'content-type': 'application/json; charset=utf-8',
    'X-Third-Party': '1',
    ...cors
  });
  res.end(JSON.stringify({
    source: 'third-party',
    method: req.method,
    url: req.url,
    sawMockEnv: Boolean(req.headers['x-mock-env']),
    sawMockCase: Boolean(req.headers['x-mock-case'])
  }));
}));

const CONTENT_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
  '.map': 'application/json; charset=utf-8'
};

function startProductionServer() {
  const root = path.resolve(distDir);
  const server = track(http.createServer(async (req, res) => {
    const raw = await readRequestBody(req);
    const url = req.url || '/';
    const pathname = new URL(url, 'http://127.0.0.1').pathname;
    const isApi = pathname === '/api' || pathname.startsWith('/api/');
    appendJsonl(logs.staticServer, {
      kind: isApi ? 'api-proxy' : 'static',
      method: req.method,
      url,
      headers: req.headers,
      postData: raw.length > 0 ? raw.toString('utf8') : null
    });
    if (isApi) {
      const proxyReq = http.request({
        host: '127.0.0.1',
        port: realPort,
        path: url,
        method: req.method,
        headers: req.headers
      }, (proxyRes) => {
        res.writeHead(proxyRes.statusCode || 502, proxyRes.headers);
        proxyRes.pipe(res);
      });
      proxyReq.on('error', (error) => {
        res.writeHead(502, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ error: error.message }));
      });
      proxyReq.end(raw);
      return;
    }
    let relative = decodeURIComponent(pathname);
    if (relative === '/' || relative === '') relative = '/index.html';
    let filePath = path.resolve(root, `.${relative}`);
    if (!filePath.startsWith(root) || !fs.existsSync(filePath) || fs.statSync(filePath).isDirectory()) {
      filePath = path.join(root, 'index.html');
    }
    const extension = path.extname(filePath).toLowerCase();
    res.writeHead(200, {
      'content-type': CONTENT_TYPES[extension] || 'application/octet-stream',
      'cache-control': 'no-store'
    });
    res.end(fs.readFileSync(filePath));
  }));
  return listen(server, prodPort, 'production static server');
}

// ---------------------------------------------------------------------------------------------
// CDP client + network capture
// ---------------------------------------------------------------------------------------------

let ws;
const network = [];
const responses = new Map();

async function connectCdp() {
  const targets = await (await fetch(`${cdp}/json/list`)).json();
  const page = targets.find((target) => target.type === 'page');
  if (!page) throw new Error('no CDP page target');
  ws = new WebSocket(page.webSocketDebuggerUrl);
  let nextId = 1;
  const pending = new Map();
  ws.onmessage = (event) => {
    const msg = JSON.parse(event.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id);
      pending.delete(msg.id);
      msg.error ? reject(new Error(JSON.stringify(msg.error))) : resolve(msg.result);
      return;
    }
    if (msg.method === 'Network.requestWillBeSent') {
      const request = msg.params.request || {};
      const entry = {
        requestId: msg.params.requestId,
        type: msg.params.type,
        url: request.url,
        method: request.method,
        headers: request.headers || {},
        postData: request.postData ?? null
      };
      network.push(entry);
      appendJsonl(logs.browserNetwork, entry);
      return;
    }
    if (msg.method === 'Network.responseReceived') {
      const response = msg.params.response || {};
      const entry = {
        requestId: msg.params.requestId,
        url: response.url,
        status: response.status,
        headers: response.headers || {}
      };
      responses.set(msg.params.requestId, entry);
      appendJsonl(logs.browserResponses, entry);
    }
  };
  await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });
  const send = (method, params = {}) => {
    const id = nextId++;
    ws.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(new Error(`CDP timeout: ${method}`));
      }, 30000);
      pending.set(id, {
        resolve: (value) => { clearTimeout(timer); resolve(value); },
        reject: (error) => { clearTimeout(timer); reject(error); }
      });
    });
  };
  await send('Network.enable');
  await send('Network.setCacheDisabled', { cacheDisabled: true });
  await send('Page.enable');
  return send;
}

function pathnameOf(url) {
  try {
    return new URL(url).pathname;
  } catch {
    return '';
  }
}

function browserRequests(probe) {
  return network.filter((entry) => entry.url.includes(probe));
}

function browserResponseForProbe(probe) {
  for (let index = network.length - 1; index >= 0; index -= 1) {
    const entry = network[index];
    if (entry.url.includes(probe) && responses.has(entry.requestId)) {
      return { request: entry, response: responses.get(entry.requestId) };
    }
  }
  return null;
}

function distScan() {
  const files = [];
  const walk = (dir) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (/\.(js|mjs|html|css)$/i.test(entry.name)) files.push(full);
    }
  };
  walk(path.resolve(distDir));
  const markers = [
    'sdkguard',
    'x-mock-env',
    'x-mock-case',
    'x-mock-result',
    'mock-frontend-sdk:case',
    'platformdisabled',
    'crossoriginskipped',
    'virtual:mock-platform',
    'mock-platform/config',
    'mock-platform-panel-style'
  ];
  const found = [];
  let stubMarker = false;
  for (const file of files) {
    const text = fs.readFileSync(file, 'utf8');
    const lower = text.toLowerCase();
    for (const marker of markers) {
      if (lower.includes(marker)) found.push(`${path.basename(file)}:${marker}`);
    }
    if (text.includes('1.1.0-stub') || lower.includes('production build: sdk stripped')) stubMarker = true;
  }
  return { files: files.length, found, stubMarker };
}

// ---------------------------------------------------------------------------------------------
// Main
// ---------------------------------------------------------------------------------------------

let send;
try {
  await listen(realBackend, realPort, 'fake real backend');
  await listen(thirdParty, thirdPort, 'third-party server');
  if (mode === 'prod') {
    await startProductionServer();
  }
  send = await connectCdp();

  async function evaluate(expression) {
    const { result, exceptionDetails } = await send('Runtime.evaluate', {
      expression,
      awaitPromise: true,
      returnByValue: true
    });
    if (exceptionDetails) {
      throw new Error(exceptionDetails.exception?.description || exceptionDetails.text);
    }
    return result.value;
  }

  async function waitFor(expression, timeoutMs = 20000, label = expression) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      try {
        if (await evaluate(expression)) return;
      } catch {
        // The page may still be navigating; retry until the deadline.
      }
      await new Promise((resolve) => setTimeout(resolve, 150));
    }
    throw new Error(`timeout waiting for ${label}`);
  }

  const fetchExpr = (url, init) => `window.__appFetch(${JSON.stringify(url)}, ${JSON.stringify(init)})`;

  await send('Page.navigate', { url: `${appUrl}/` });
  await waitFor("document.readyState === 'complete'", 15000, 'page load');
  await waitFor('window.__appBooted === true', 25000, 'app boot (window.__appBooted)');
  await new Promise((resolve) => setTimeout(resolve, 150));

  const appErrors = await evaluate('window.__appErrors.slice()');
  check('app booted without errors', Array.isArray(appErrors) && appErrors.length === 0, appErrors);

  if (mode === 'dev') {
    const status = await evaluate('window.__mockHandle.getStatus()');
    const activePaths = [...(status.paths || []), ...(status.patterns || [])];
    check('dev: explicit enabled=true + platform config enables interception', status.enabled === true
      && status.requestedEnabled === true && status.source === 'platform'
      && status.blockedReason === null && status.platformDisabled === false,
    { enabled: status.enabled, requestedEnabled: status.requestedEnabled, source: status.source, blockedReason: status.blockedReason });
    check('dev: platform config delivered the seeded path /api/pay/orders',
      activePaths.includes('/api/pay/orders'), activePaths);
    const debugShape = await evaluate("typeof window.__mock === 'object' && typeof window.__mock.case === 'function' && window.__mock.case().file.global === 'declined' && window.__mock.case().source === 'config'");
    check('dev: self-check entry points exist (window.__mock.case + getStatus)', debugShape === true, debugShape);

    const hit = await evaluate(fetchExpr('/api/pay/orders?probe=dev-hit'));
    const hitPair = browserResponseForProbe('probe=dev-hit');
    check('dev: mocked fetch answers with the selected Case (declined)', hit.status === 200
      && hit.body && hit.body.source === 'mock' && hit.body.case === 'declined',
    { status: hit.status, body: hit.body });
    check('dev: browser rewrote the request to /mock/<project>/... with X-Mock-Env + X-Mock-Case',
      Boolean(hitPair)
      && pathnameOf(hitPair.request.url) === `/mock/${projectCode}/api/pay/orders`
      && hitPair.request.url.includes('probe=dev-hit')
      && headerValue(hitPair.request.headers, 'x-mock-env') === 'dev'
      && headerValue(hitPair.request.headers, 'x-mock-case') === 'declined',
    hitPair && { url: hitPair.request.url, headers: hitPair.request.headers });
    check('dev: mock response carries X-Mock-Result: HIT',
      Boolean(hitPair) && headerValue(hitPair.response.headers, 'x-mock-result') === 'HIT',
    hitPair && { status: hitPair.response.status, xMockResult: headerValue(hitPair.response.headers, 'x-mock-result') });
    check('dev: real backend was not reached for the mocked path',
      readJsonl(logs.realBackend).filter((entry) => entry.url.includes('probe=dev-hit')).length === 0,
      readJsonl(logs.realBackend).map((entry) => `${entry.method} ${entry.url}`));

    const realOnly = await evaluate(fetchExpr('/api/real-only?probe=dev-real'));
    const realPair = browserResponseForProbe('probe=dev-real');
    const realBackendEntries = readJsonl(logs.realBackend);
    check('dev: non-mock same-origin path passes through to the real backend unchanged',
      realOnly.status === 200 && realOnly.body && realOnly.body.source === 'real-backend'
      && realOnly.body.url === '/api/real-only?probe=dev-real'
      && realOnly.body.sawMockEnv === false && realOnly.body.sawMockCase === false,
    { status: realOnly.status, body: realOnly.body });
    check('dev: pass-through request keeps its URL and gets no mock headers in the browser',
      Boolean(realPair)
      && new URL(realPair.request.url).pathname === '/api/real-only'
      && realPair.request.url.endsWith('/api/real-only?probe=dev-real')
      && !hasMockHeaders(realPair.request.headers),
    realPair && { url: realPair.request.url, headers: realPair.request.headers });
    check('dev: real backend received the pass-through call without mock headers',
      realBackendEntries.some((entry) => entry.url === '/api/real-only?probe=dev-real'
        && !hasMockHeaders(entry.headers)), realBackendEntries);

    const crossUrl = `http://127.0.0.1:${thirdPort}/api/pay/orders?probe=dev-cross`;
    const cross = await evaluate(fetchExpr(crossUrl));
    const crossPair = browserResponseForProbe('probe=dev-cross');
    const thirdEntries = readJsonl(logs.thirdParty);
    const statusAfterCross = await evaluate('window.__mockHandle.getStatus()');
    check('dev: cross-origin / non-mock domain request is a no-op pass-through',
      cross.status === 200 && cross.body && cross.body.source === 'third-party'
      && cross.body.sawMockEnv === false && cross.body.sawMockCase === false,
    { status: cross.status, body: cross.body });
    check('dev: cross-origin request keeps the original absolute URL and has no mock headers',
      Boolean(crossPair) && crossPair.request.url === crossUrl && !hasMockHeaders(crossPair.request.headers),
    crossPair && { url: crossPair.request.url, headers: crossPair.request.headers });
    check('dev: third-party server received the request unchanged (no mock headers)',
      thirdEntries.some((entry) => entry.method === 'GET' && entry.url === '/api/pay/orders?probe=dev-cross'
        && !hasMockHeaders(entry.headers)), thirdEntries.map((entry) => `${entry.method} ${entry.url}`));
    check('dev: cross-origin skip is counted (stats.crossOriginSkipped >= 1)',
      statusAfterCross.stats.crossOriginSkipped >= 1, statusAfterCross.stats);

    const offStatus = await evaluate('window.__appUpdate({ enabled: false })');
    check('dev: updateConfig({enabled:false}) detaches the wrappers',
      offStatus.requestedEnabled === false && offStatus.enabled === false
      && offStatus.installed === false && offStatus.blockedReason === null,
    { requestedEnabled: offStatus.requestedEnabled, enabled: offStatus.enabled, installed: offStatus.installed });
    const disabledCall = await evaluate(fetchExpr('/api/pay/orders?probe=dev-disabled'));
    const disabledPair = browserResponseForProbe('probe=dev-disabled');
    check('dev: with enabled=false the mock path goes to the real backend unchanged',
      disabledCall.status === 200 && disabledCall.body && disabledCall.body.source === 'real-backend'
      && disabledCall.body.url === '/api/pay/orders?probe=dev-disabled'
      && disabledCall.body.sawMockEnv === false && disabledCall.body.sawMockCase === false,
    { status: disabledCall.status, body: disabledCall.body });
    check('dev: disabled request keeps its original browser URL and has no mock headers',
      Boolean(disabledPair)
      && new URL(disabledPair.request.url).pathname === '/api/pay/orders'
      && disabledPair.request.url.endsWith('/api/pay/orders?probe=dev-disabled')
      && !hasMockHeaders(disabledPair.request.headers),
    disabledPair && { url: disabledPair.request.url, headers: disabledPair.request.headers });

    const onStatus = await evaluate('window.__appUpdate({ enabled: true })');
    const reenabled = await evaluate(fetchExpr('/api/pay/orders?probe=dev-reenabled'));
    const reenabledPair = browserResponseForProbe('probe=dev-reenabled');
    check('dev: only explicit enabled=true turns interception back on',
      onStatus.enabled === true && onStatus.installed === true && onStatus.requestedEnabled === true
      && reenabled.body && reenabled.body.source === 'mock' && reenabled.body.case === 'declined'
      && Boolean(reenabledPair) && pathnameOf(reenabledPair.request.url) === `/mock/${projectCode}/api/pay/orders`,
    { status: { enabled: onStatus.enabled, installed: onStatus.installed, requestedEnabled: onStatus.requestedEnabled }, body: reenabled.body });
  } else {
    const status = await evaluate('window.__mockHandle.getStatus()');
    check('prod: stripped no-op SDK reports enabled=false / stripped=true / installed=false',
      status.stripped === true && status.enabled === false && status.installed === false,
      { stripped: status.stripped, enabled: status.enabled, installed: status.installed, version: status.version });
    check('prod: no mock debug entry points are exposed',
      await evaluate("typeof window.__mock === 'undefined' && typeof window.__mockPlatform === 'undefined' && document.querySelector('.mock-panel-root') === null") === true);

    const getCall = await evaluate(fetchExpr('/api/pay/orders?probe=prod-get', { headers: { 'X-Business': 'prod-get' } }));
    const getPair = browserResponseForProbe('probe=prod-get');
    check('prod: GET /api/pay/orders reaches the real backend unchanged',
      getCall.status === 200 && getCall.body && getCall.body.source === 'real-backend'
      && getCall.body.method === 'GET' && getCall.body.url === '/api/pay/orders?probe=prod-get'
      && getCall.body.receivedHeader === 'prod-get'
      && getCall.body.sawMockEnv === false && getCall.body.sawMockCase === false,
    { status: getCall.status, body: getCall.body });
    check('prod: browser kept the original URL (no /mock rewrite) and injected no mock headers',
      Boolean(getPair)
      && new URL(getPair.request.url).pathname === '/api/pay/orders'
      && new URL(getPair.request.url).origin === new URL(appUrl).origin
      && !hasMockHeaders(getPair.request.headers)
      && headerValue(getPair.request.headers, 'x-business') === 'prod-get',
    getPair && { url: getPair.request.url, headers: getPair.request.headers });

    const postBody = JSON.stringify({ amount: 100, from: 'prod' });
    const postCall = await evaluate(fetchExpr('/api/pay/orders?probe=prod-post', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Business': 'prod-post' },
      body: postBody
    }));
    const postPair = browserResponseForProbe('probe=prod-post');
    check('prod: POST method/body/headers reach the real backend unchanged',
      postCall.status === 200 && postCall.body && postCall.body.source === 'real-backend'
      && postCall.body.method === 'POST' && postCall.body.url === '/api/pay/orders?probe=prod-post'
      && postCall.body.receivedHeader === 'prod-post' && postCall.body.body === postBody
      && postCall.body.sawMockEnv === false && postCall.body.sawMockCase === false,
    { status: postCall.status, body: postCall.body });
    check('prod: browser POST keeps original URL/postData and has no mock headers',
      Boolean(postPair) && postPair.request.method === 'POST'
      && new URL(postPair.request.url).pathname === '/api/pay/orders'
      && postPair.request.postData === postBody && !hasMockHeaders(postPair.request.headers),
    postPair && { url: postPair.request.url, method: postPair.request.method, headers: postPair.request.headers, postData: postPair.request.postData });

    const crossUrl = `http://127.0.0.1:${thirdPort}/api/pay/orders?probe=prod-cross`;
    const crossCall = await evaluate(fetchExpr(crossUrl));
    const crossPair = browserResponseForProbe('probe=prod-cross');
    check('prod: cross-origin request is untouched by the stripped build',
      crossCall.status === 200 && crossCall.body && crossCall.body.source === 'third-party'
      && crossCall.body.sawMockEnv === false && crossCall.body.sawMockCase === false
      && Boolean(crossPair) && crossPair.request.url === crossUrl && !hasMockHeaders(crossPair.request.headers),
    { status: crossCall.status, body: crossCall.body, url: crossPair?.request.url });

    const mockRequests = network.filter((entry) => pathnameOf(entry.url).startsWith('/mock'));
    check('prod: zero browser requests were rewritten to /mock', mockRequests.length === 0,
      mockRequests.map((entry) => entry.url));
    const headerInjections = network.filter((entry) => hasMockHeaders(entry.headers));
    check('prod: zero browser requests carried X-Mock-Env / X-Mock-Case', headerInjections.length === 0,
      headerInjections.map((entry) => ({ url: entry.url, headers: entry.headers })));
    const configFetches = network.filter((entry) => entry.url.includes('/api/mock-client/config'));
    check('prod: the stripped bundle never fetches the platform config endpoint', configFetches.length === 0,
      configFetches.map((entry) => entry.url));

    const staticEntries = readJsonl(logs.staticServer);
    const staticMockPaths = staticEntries.filter((entry) => pathnameOf(`http://x${entry.url}`).startsWith('/mock'));
    const staticMockHeaders = staticEntries.filter((entry) => hasMockHeaders(entry.headers));
    check('prod: static server saw zero /mock paths and zero mock headers',
      staticMockPaths.length === 0 && staticMockHeaders.length === 0,
      { mockPaths: staticMockPaths.map((entry) => entry.url), mockHeaders: staticMockHeaders.map((entry) => entry.url) });
    const staticGet = staticEntries.find((entry) => entry.kind === 'api-proxy' && entry.method === 'GET'
      && entry.url === '/api/pay/orders?probe=prod-get');
    const staticPost = staticEntries.find((entry) => entry.kind === 'api-proxy' && entry.method === 'POST'
      && entry.url === '/api/pay/orders?probe=prod-post');
    check('prod: static server logged the original GET/POST requests without mock headers',
      Boolean(staticGet) && Boolean(staticPost) && !hasMockHeaders(staticGet.headers)
      && !hasMockHeaders(staticPost.headers) && staticPost.postData === postBody
      && headerValue(staticGet.headers, 'x-business') === 'prod-get',
    { get: staticGet && { url: staticGet.url, headers: staticGet.headers }, post: staticPost && { url: staticPost.url, headers: staticPost.headers } });

    const backendEntries = readJsonl(logs.realBackend);
    const backendGet = backendEntries.find((entry) => entry.url === '/api/pay/orders?probe=prod-get');
    const backendPost = backendEntries.find((entry) => entry.url === '/api/pay/orders?probe=prod-post');
    check('prod: real backend log has original GET/POST with no mock headers and unchanged body',
      Boolean(backendGet) && Boolean(backendPost) && !hasMockHeaders(backendGet.headers)
      && !hasMockHeaders(backendPost.headers) && backendPost.body === postBody
      && headerValue(backendGet.headers, 'x-business') === 'prod-get',
    backendEntries);
    const thirdEntries = readJsonl(logs.thirdParty);
    check('prod: third-party server log has the cross-origin request with no mock headers',
      thirdEntries.some((entry) => entry.method === 'GET' && entry.url === '/api/pay/orders?probe=prod-cross'
        && !hasMockHeaders(entry.headers)), thirdEntries);

    const scan = distScan();
    check('prod: dist bundle contains no mock SDK/config markers', scan.found.length === 0, scan);
    check('prod: dist bundle contains the no-op stub (SDK import was stripped)', scan.stubMarker === true,
      { files: scan.files, stubMarker: scan.stubMarker });
  }

  console.log(JSON.stringify({
    mode,
    checks,
    evidence: Object.fromEntries(Object.entries(logs).map(([key, file]) => [key, file]))
  }, null, 2));
} catch (error) {
  console.error(error && error.stack ? error.stack : String(error));
  process.exitCode = 1;
} finally {
  if (ws && ws.readyState === 1) {
    ws.onclose = () => {};
    ws.close();
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  await closeServers().catch(() => {});
}
