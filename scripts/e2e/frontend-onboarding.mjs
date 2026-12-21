// Real-chain onboarding E2E for mock-frontend-sdk.
//
// Starts (in this process): a business backend, a third-party server, and a genuine Vite dev server
// running mockPlatformPlugin against the isolated platform. Then it installs the browser SDK in a
// browser-shaped target and asserts the behaviour a first-time integrator depends on:
//
//   platform config pull -> interception -> condition MISS falls back to the real backend ->
//   cross-origin absolute URLs stay untouched -> credential headers never reach the platform ->
//   a platform enabled=false latches the SDK off even when the platform then disappears.
//
// Env: PLATFORM_BASE (required), PROJECT_CODE (required), VITE_PORT, BACKEND_PORT, THIRD_PORT.
import http from 'node:http';
import { once } from 'node:events';

const PLATFORM = process.env.PLATFORM_BASE;
const PROJECT = process.env.PROJECT_CODE;
if (!PLATFORM || !PROJECT) {
  console.error('PLATFORM_BASE and PROJECT_CODE are required');
  process.exit(2);
}
const BACKEND_PORT = Number(process.env.BACKEND_PORT || 18098);
const THIRD_PORT = Number(process.env.THIRD_PORT || 18097);
const VITE_PORT = Number(process.env.VITE_PORT || 5199);
const APP_ORIGIN = `http://127.0.0.1:${VITE_PORT}`;
const THIRD_ORIGIN = `http://127.0.0.1:${THIRD_PORT}`;

let pass = 0;
let fail = 0;
const check = (name, ok, extra = '') => {
  if (ok) {
    pass += 1;
    console.log(`  [PASS] ${name}`);
  } else {
    fail += 1;
    console.log(`  [FAIL] ${name}${extra ? ` (${extra})` : ''}`);
  }
};

const json = (res, status, payload) => {
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(payload));
};

// The business backend: only answers for real. A mock leak here would show up as a wrong body.
const backend = http.createServer((req, res) => {
  const path = (req.url || '').split('?')[0];
  if (path === '/api/pay/orders') return json(res, 200, { source: 'backend', orders: true });
  if (path === '/api/search') return json(res, 200, { source: 'backend', search: req.headers['x-channel'] || null });
  if (path === '/api/echo-auth') return json(res, 200, { source: 'backend', sawAuth: req.headers.authorization || null });
  return json(res, 404, { source: 'backend', path });
});

// A third-party origin whose path collides with a mocked one — the classic false-hijack trap.
const third = http.createServer((req, res) => json(res, 200, {
  source: 'third-party',
  path: (req.url || '').split('?')[0]
}));

const listen = async (server, port) => {
  server.listen(port, '127.0.0.1');
  await once(server, 'listening');
};

await listen(backend, BACKEND_PORT);
await listen(third, THIRD_PORT);

const { createServer } = await import('vite');
const vite = await createServer({
  configFile: process.env.VITE_CONFIG || `${process.cwd()}/vite.config.js`,
  logLevel: 'silent',
  server: { port: VITE_PORT, strictPort: true, host: '127.0.0.1' }
});
await vite.listen();

// A browser-shaped target: location drives the dev-permission decision, and relative URLs resolve
// against the page origin exactly like fetch() does in a page.
const createTarget = () => {
  const target = {
    location: {
      protocol: 'http:',
      hostname: '127.0.0.1',
      port: String(VITE_PORT),
      origin: APP_ORIGIN,
      href: `${APP_ORIGIN}/`
    }
  };
  const native = globalThis.fetch;
  target.fetch = (input, init) => {
    const url = typeof input === 'string' || input instanceof URL
      ? new String(input).toString()
      : String(input?.url || input);
    const resolved = /^https?:/i.test(url) ? url : APP_ORIGIN + (url.startsWith('/') ? '' : '/') + url;
    return native(resolved, init);
  };
  target.setTimeout = setTimeout;
  target.clearTimeout = clearTimeout;
  target.setInterval = setInterval;
  target.clearInterval = clearInterval;
  target.Headers = Headers;
  target.Request = Request;
  target.Response = Response;
  return target;
};

const { installMockClient } = await import('mock-frontend-sdk');

const run = async () => {
  const target = createTarget();
  const handle = installMockClient({
    enabled: true,
    projectCode: PROJECT,
    envCode: 'dev',
    platformBase: PLATFORM,
    // Deliberately incomplete: the platform must be the one that knows about /api/search.
    paths: ['/api/local-only'],
    excludePaths: ['/api/pay/health'],
    refreshIntervalMs: 30000
  }, { target });

  await handle.ready;
  const afterReady = handle.getStatus();
  check('platform config reaches the SDK (source=platform)', afterReady.source === 'platform', afterReady.source);
  check('interception is on for a loopback page', afterReady.enabled === true, JSON.stringify(afterReady.blockedReason));
  check('platform paths override the local stub',
    afterReady.paths.includes('/api/pay/orders') && !afterReady.paths.includes('/api/local-only'),
    JSON.stringify({ paths: afterReady.paths, patterns: afterReady.patterns }));

  // 1) Plain mocked call.
  const orders = await target.fetch('/api/pay/orders');
  const ordersBody = await orders.json();
  check('mocked path answers the platform body', ordersBody.source === 'mock', JSON.stringify(ordersBody));

  // 2) Same path as a conditional rule, without the condition: must NOT become a 404.
  const search = await target.fetch('/api/search');
  const searchBody = await search.json();
  check('condition MISS falls back to the real backend', searchBody.source === 'backend', JSON.stringify(searchBody));

  // 3) With the condition the platform rule answers.
  const scoped = await target.fetch('/api/search', { headers: { 'X-Channel': 'blue' } });
  const scopedBody = await scoped.json();
  check('condition HIT still mocks', scopedBody.source === 'mock', JSON.stringify(scopedBody));

  // 4) Credential headers stay out of mock traffic.
  const echo = await target.fetch('/api/echo-auth', { headers: { Authorization: 'Bearer super-secret' } });
  const echoBody = await echo.json();
  check('Authorization never reaches the platform',
    echoBody.source === 'mock' && !/super-secret/.test(JSON.stringify(echoBody)),
    JSON.stringify(echoBody));
  check('stripping is observable in stats', handle.getStatus().stats.sensitiveHeadersStripped > 0,
    JSON.stringify(handle.getStatus().stats));

  // 5) Cross-origin absolute URL whose path collides with a mocked one.
  const thirdParty = await target.fetch(`${THIRD_ORIGIN}/api/pay/orders`);
  const thirdBody = await thirdParty.json();
  check('cross-origin absolute URL is not hijacked', thirdBody.source === 'third-party', JSON.stringify(thirdBody));
  check('skip is counted', handle.getStatus().stats.crossOriginSkipped > 0, JSON.stringify(handle.getStatus().stats));

  // 6) excludePaths wins over the platform whitelist.
  const excluded = await target.fetch('/api/pay/health');
  const excludedBody = await excluded.json().catch(() => ({}));
  check('excludePaths bypasses mock', excludedBody.source === 'backend', JSON.stringify(excludedBody));

  // 7) Unknown environment -> platform says enabled:false -> latch, survives the platform dying.
  handle.updateConfig({
    ...handle.config(),
    envCode: 'no-such-env'
  });
  await handle.refresh().catch(() => null);
  const latched = handle.getStatus();
  check('enabled=false from the platform latches the SDK off',
    latched.enabled === false && latched.platformDisabled === true,
    JSON.stringify({ enabled: latched.enabled, platformDisabled: latched.platformDisabled, source: latched.source }));
  const afterLatch = await target.fetch('/api/pay/orders');
  const afterLatchBody = await afterLatch.json();
  check('after the latch, traffic goes to the real backend', afterLatchBody.source === 'backend',
    JSON.stringify(afterLatchBody));

  // 8) The latch must survive the platform becoming unreachable: a failed refresh may never
  //    resurrect the local whitelist.
  if (process.env.PLATFORM_PID) {
    process.kill(Number(process.env.PLATFORM_PID), 'SIGTERM');
    const gone = Date.now();
    while (Date.now() - gone < 20000) {
      try {
        await globalThis.fetch(`${PLATFORM}/api/health`, { signal: AbortSignal.timeout(500) });
        await new Promise((resolve) => setTimeout(resolve, 500));
      } catch {
        break;
      }
    }
    handle.updateConfig({ ...handle.config(), envCode: 'dev', paths: ['/api/pay/orders'] });
    await handle.refresh().catch(() => null);
    const offline = handle.getStatus();
    check('a failed refresh does not resurrect the local whitelist',
      offline.enabled === false && offline.platformDisabled === true && Boolean(offline.lastError),
      JSON.stringify({ enabled: offline.enabled, platformDisabled: offline.platformDisabled,
        lastError: offline.lastError, source: offline.source }));
    const stillReal = await target.fetch('/api/pay/orders');
    const stillRealBody = await stillReal.json();
    check('traffic stays on the real backend while the platform is down',
      stillRealBody.source === 'backend', JSON.stringify(stillRealBody));
  }

  handle.uninstall();
};

let errored = null;
try {
  await run();
} catch (error) {
  errored = error;
  console.log(`  [FAIL] harness threw: ${error && error.stack ? error.stack.split('\n')[0] : error}`);
  fail += 1;
}

await vite.close().catch(() => null);
backend.close();
third.close();

console.log(`\nRESULT: PASS=${pass} FAIL=${fail}`);
if (errored) console.error(errored);
process.exit(fail === 0 ? 0 : 1);
