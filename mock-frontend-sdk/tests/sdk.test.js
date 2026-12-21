import test from 'node:test';
import assert from 'node:assert/strict';
import { installMockClient } from '../src/index.js';
import {
  createFakeTarget,
  createFakeXhrClass,
  flush,
  headerValue,
  jsonResponse
} from './support/fake-xhr.js';

test('fetch rewrites matched relative URLs, preserves query/headers and adds X-Mock-Env', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      calls.push({ input, init });
      return new Response('mocked', { status: 200 });
    }
  });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/orders', '/api/pay/**'],
    refreshIntervalMs: 0
  }, { target });

  const response = await target.fetch('/api/pay/orders?x=1&y=2', {
    method: 'POST',
    headers: { 'X-Test': 'yes' },
    body: 'payload'
  });
  assert.equal(response.status, 200);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].input, '/mock/PAY/api/pay/orders?x=1&y=2');
  assert.equal(calls[0].init.method, 'POST');
  assert.equal(calls[0].init.body, 'payload');
  assert.equal(calls[0].init.headers.get('X-Mock-Env'), 'dev');
  assert.equal(calls[0].init.headers.get('X-Test'), 'yes');
});

test('fetch only rewrites same-origin URLs unless allowedOrigins says otherwise', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push({ url, input, init });
      return new Response('real', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/orders'],
    refreshIntervalMs: 0
  }, { target });

  // Same-origin absolute address: rewritten.
  await target.fetch('http://localhost:5173/api/pay/orders?from=abs');
  assert.equal(calls[0].url, '/mock/PAY/api/pay/orders?from=abs');

  // Cross-origin absolute address that merely shares the path: left completely untouched.
  await target.fetch('https://thirdparty.example/api/pay/orders?steal=1');
  assert.equal(calls[1].url, 'https://thirdparty.example/api/pay/orders?steal=1');
  assert.equal(handle.getStatus().stats.crossOriginSkipped, 1);

  await target.fetch(new Request('http://localhost:5173/api/pay/orders?from=request', {
    method: 'POST',
    headers: { 'X-Test': 'request' },
    body: 'body'
  }));
  assert.equal(calls[2].url, 'http://localhost:5173/mock/PAY/api/pay/orders?from=request');
  assert.equal(calls[2].input.headers.get('X-Mock-Env'), 'dev');
  assert.equal(calls[2].input.headers.get('X-Test'), 'request');
  assert.equal(calls[2].input.method, 'POST');

  await target.fetch('/api/other?keep=1', { headers: { 'X-Test': 'unmatched' } });
  assert.equal(calls[3].url, '/api/other?keep=1');
  assert.equal(calls[3].init.headers['X-Test'], 'unmatched');
  assert.equal(headerValue([['X-Test', calls[3].init.headers['X-Test']]], 'X-Mock-Env'), undefined);

  await target.fetch('/mock/PAY/api/pay/orders?already=1');
  assert.equal(calls[4].url, '/mock/PAY/api/pay/orders?already=1');

  // An explicitly whitelisted origin is rewritten like a same-origin request.
  handle.updateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/orders'],
    allowedOrigins: ['https://share.test'],
    refreshIntervalMs: 0
  });
  await target.fetch('https://share.test/api/pay/orders?allowed=1');
  assert.equal(calls[5].url, '/mock/PAY/api/pay/orders?allowed=1');
  assert.equal(handle.getStatus().stats.crossOriginSkipped, 1, 'whitelisted origin is not a skip');
});

test('interception is opt-in: no explicit enabled=true means no wrapper and no mock headers', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      calls.push({ input, init });
      return new Response('real', { status: 200 });
    }
  });
  const originalFetch = target.fetch;
  const handle = installMockClient({
    projectCode: 'PAY',
    envCode: 'dev',
    caseName: 'declined',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  }, { target });

  assert.equal(handle.getStatus().requestedEnabled, false);
  assert.equal(handle.getStatus().enabled, false);
  assert.equal(handle.getStatus().installed, false);
  assert.equal(target.fetch, originalFetch, 'fetch must stay native without explicit enabled:true');

  await target.fetch('/api/pay/orders', { headers: { 'X-Test': 'keep' } });
  assert.equal(calls[0].input, '/api/pay/orders');
  assert.deepEqual(calls[0].init, { headers: { 'X-Test': 'keep' } });

  // Explicitly opting in wraps fetch, but cross-origin traffic is still a no-op pass-through...
  handle.updateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    caseName: 'declined',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  });
  assert.notEqual(target.fetch, originalFetch);
  const crossInit = { headers: { 'X-Test': 'cross' } };
  await target.fetch('https://thirdparty.example/api/pay/orders', crossInit);
  assert.equal(calls[1].input, 'https://thirdparty.example/api/pay/orders');
  assert.equal(calls[1].init, crossInit);
  assert.equal(calls[1].init.headers['X-Mock-Env'], undefined);
  assert.equal(calls[1].init.headers['X-Mock-Case'], undefined);

  // ...and turning enabled off again restores the native fetch with the same pass-through result.
  handle.updateConfig({
    enabled: false,
    projectCode: 'PAY',
    envCode: 'dev',
    caseName: 'declined',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  });
  assert.equal(target.fetch, originalFetch);
  await target.fetch('/api/pay/orders');
  assert.equal(calls[2].input, '/api/pay/orders');
  assert.equal(calls[2].init, undefined);
  assert.equal(handle.getStatus().enabled, false);
});

test('fetch strips credential headers on mock traffic unless opted in', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      calls.push({ input, init });
      return new Response('mocked', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  }, { target });

  await target.fetch('/api/pay/orders', {
    headers: { Authorization: 'Bearer real', Cookie: 'session=1', 'X-Trace': 'keep' }
  });
  const headers = calls[0].init.headers;
  assert.equal(headers.get('Authorization'), null);
  assert.equal(headers.get('Cookie'), null);
  assert.equal(headers.get('X-Trace'), 'keep');
  assert.equal(headers.get('X-Mock-Env'), 'dev');
  assert.equal(handle.getStatus().stats.sensitiveHeadersStripped, 2);

  // Unmatched traffic must keep its credentials: the SDK does not touch it at all.
  await target.fetch('/api/real/profile', { headers: { Authorization: 'Bearer real' } });
  assert.equal(calls[1].init.headers.Authorization, 'Bearer real');

  handle.updateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    forwardSensitiveHeaders: true,
    refreshIntervalMs: 0
  });
  await target.fetch('/api/pay/orders', { headers: { Authorization: 'Bearer real' } });
  assert.equal(calls[2].init.headers.get('Authorization'), 'Bearer real');
});

test('fetch honors excludePaths and exclusions override whitelist', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input) => {
      calls.push(typeof input === 'string' ? input : input.url);
      return new Response('ok', { status: 200 });
    }
  });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    excludePaths: ['/api/pay/health'],
    refreshIntervalMs: 0
  }, { target });

  await target.fetch('/api/pay/orders');
  await target.fetch('/api/pay/health');
  assert.deepEqual(calls, ['/mock/PAY/api/pay/orders', '/api/pay/health']);
});

test('fetch falls back on a mock 404 by default and can be switched off', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push({ url, init });
      if (url.startsWith('/mock/')) {
        return new Response('mock-404', { status: 404 });
      }
      return new Response('real-ok', { status: 200 });
    }
  });

  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/orders'],
    refreshIntervalMs: 0
  }, { target });
  const fallback = await target.fetch('/api/pay/orders?x=1', {
    method: 'POST',
    headers: { 'X-Test': '1' },
    body: 'payload'
  });
  assert.equal(fallback.status, 200);
  assert.equal(await fallback.text(), 'real-ok');
  assert.equal(calls.length, 2);
  assert.equal(calls[0].url, '/mock/PAY/api/pay/orders?x=1');
  assert.equal(calls[0].init.headers.get('X-Mock-Env'), 'dev');
  assert.equal(calls[1].url, '/api/pay/orders?x=1');
  assert.equal(calls[1].init.headers['X-Test'], '1');
  assert.equal(calls[1].init.method, 'POST');
  assert.equal(calls[1].init.body, 'payload');
  target[Symbol.for('mock-platform.frontend-sdk.state')].handle.uninstall();

  const calls2 = [];
  const target2 = createFakeTarget({
    fetchImpl: async (input) => {
      calls2.push(typeof input === 'string' ? input : input.url);
      return new Response('mock-404', {
        status: 404,
        headers: { 'X-Mock-Result': 'MISS' }
      });
    }
  });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/orders'],
    fallbackOn404: false,
    refreshIntervalMs: 0
  }, { target: target2 });
  const strict = await target2.fetch('/api/pay/orders?x=1');
  assert.equal(strict.status, 404);
  assert.deepEqual(calls2, ['/mock/PAY/api/pay/orders?x=1']);
});

test('fetch falls back when the platform answers 200 with X-Mock-Result: MISS', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push(url);
      if (url.startsWith('/mock/')) {
        // Conditional rule did not match: a 200-shaped MISS must not leak as a fake success.
        return new Response(JSON.stringify({ matched: false, missReason: 'QUERY_MISMATCH' }), {
          status: 200,
          headers: { 'Content-Type': 'application/json', 'X-Mock-Result': 'MISS' }
        });
      }
      return new Response('real-ok', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/search'],
    refreshIntervalMs: 0
  }, { target });

  const response = await target.fetch('/api/search?q=shoes');
  assert.equal(response.status, 200);
  assert.equal(await response.text(), 'real-ok');
  assert.deepEqual(calls, ['/mock/PAY/api/search?q=shoes', '/api/search?q=shoes']);
  assert.equal(handle.getStatus().stats.fallbacks, 1);
});

test('fetch Request input falls back to the original real request on 404', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input) => {
      const url = typeof input === 'string' ? input : input.url;
      const headers = input instanceof Request ? input.headers : new Headers();
      calls.push({ url, headers });
      if (url.includes('/mock/PAY/')) {
        return new Response('mock-404', { status: 404 });
      }
      return new Response('real-ok', { status: 200 });
    }
  });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    fallbackOn404: true,
    refreshIntervalMs: 0
  }, { target });

  const response = await target.fetch(new Request('http://localhost:5173/api/pay/123?a=1', {
    method: 'PUT',
    headers: { 'X-Test': 'keep' },
    body: 'put-body'
  }));
  assert.equal(response.status, 200);
  assert.equal(await response.text(), 'real-ok');
  assert.equal(calls.length, 2);
  assert.equal(new URL(calls[0].url).pathname, '/mock/PAY/api/pay/123');
  assert.equal(new URL(calls[0].url).search, '?a=1');
  assert.equal(calls[0].headers.get('X-Mock-Env'), 'dev');
  assert.equal(calls[1].url, 'http://localhost:5173/api/pay/123?a=1');
  assert.equal(calls[1].headers.get('X-Mock-Env'), null);
  assert.equal(calls[1].headers.get('X-Test'), 'keep');
});

test('install is idempotent and does not double-wrap fetch', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      calls.push({ input, init });
      return new Response('ok', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  }, { target });
  const wrappedFetch = target.fetch;
  const again = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/other/**'],
    refreshIntervalMs: 0
  }, { target });
  assert.equal(again, handle);
  assert.equal(target.fetch, wrappedFetch);

  await target.fetch('/api/pay/orders');
  await target.fetch('/api/other/1');
  assert.equal(calls[0].input, '/api/pay/orders');
  assert.equal(calls[1].input, '/mock/PAY/api/other/1');
  assert.equal(calls[1].init.headers.get('X-Mock-Env'), 'dev');
});

test('platform config drives paths and refresh failure falls back to local whitelist', async () => {
  const nativeCalls = [];
  let platformOnline = true;
  const target = createFakeTarget({
    timers: true,
    fetchImpl: async (input, init) => {
      const url = typeof input === 'string' ? input : input.url;
      nativeCalls.push({ url, init });
      if (url.includes('/api/mock-client/config')) {
        if (!platformOnline) {
          throw new Error('platform offline');
        }
        return jsonResponse({
          enabled: true,
          projectCode: 'PAY',
          envCode: 'dev',
          paths: ['/api/remote/orders'],
          patterns: ['/api/remote/**']
        });
      }
      return new Response(url.startsWith('/mock/') ? 'mock' : 'real', { status: 200 });
    }
  });

  const originalFetch = target.fetch;
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: ['/api/local/**'],
    refreshIntervalMs: 2000
  }, { target });
  await handle.ready;

  const configCall = nativeCalls.find((call) => call.url.includes('/api/mock-client/config'));
  assert.equal(configCall.url,
    'http://platform.test/api/mock-client/config?projectCode=PAY&envCode=dev');
  assert.equal(configCall.init.headers['X-Mock-Env'], undefined);
  assert.equal(target.timerState.intervalMs, 2000);
  assert.equal(typeof target.timerState.callback, 'function');

  await target.fetch('/api/remote/orders?x=1');
  await target.fetch('/api/local/1');
  const afterRemote = nativeCalls.slice(-2);
  assert.equal(afterRemote[0].url, '/mock/PAY/api/remote/orders?x=1');
  assert.equal(afterRemote[0].init.headers.get('X-Mock-Env'), 'dev');
  assert.equal(afterRemote[1].url, '/api/local/1');

  platformOnline = false;
  await handle.refresh();
  await target.fetch('/api/local/1');
  await target.fetch('/api/remote/orders');
  const afterFallback = nativeCalls.slice(-2);
  assert.equal(afterFallback[0].url, '/mock/PAY/api/local/1');
  assert.equal(afterFallback[1].url, '/api/remote/orders');

  handle.uninstall();
  assert.equal(target.fetch, originalFetch);
  assert.equal(target.timerState.cleared, true);
});

test('platform enabled=false latches the SDK off and failures never resurrect local paths', async () => {
  const calls = [];
  let mode = 'disabled';
  const target = createFakeTarget({
    timers: true,
    fetchImpl: async (input) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push(url);
      if (url.includes('/api/mock-client/config')) {
        if (mode === 'down') {
          throw new Error('platform offline');
        }
        return jsonResponse(mode === 'disabled'
          ? { enabled: false, projectCode: 'PAY', envCode: 'prod', paths: [], patterns: [] }
          : { enabled: true, projectCode: 'PAY', envCode: 'dev', paths: ['/api/remote'] });
      }
      return new Response(url.startsWith('/mock/') ? 'mock' : 'real', { status: 200 });
    }
  });

  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: ['/api/local/**'],
    refreshIntervalMs: 2000
  }, { target });
  await handle.ready;

  const status = handle.getStatus();
  assert.equal(status.enabled, false);
  assert.equal(status.platformDisabled, true);
  assert.equal(status.source, 'platform-disabled');
  assert.deepEqual(status.paths, [], 'platform whitelist is empty when disabled');

  await target.fetch('/api/local/1');
  assert.deepEqual(calls.slice(-1), ['/api/local/1'], 'local paths stay inert while latched off');

  mode = 'down';
  await handle.refresh();
  const afterFailure = handle.getStatus();
  assert.equal(afterFailure.enabled, false);
  assert.equal(afterFailure.source, 'platform-disabled');
  assert.equal(afterFailure.lastError, 'platform offline');
  await target.fetch('/api/local/1');
  assert.deepEqual(calls.slice(-1), ['/api/local/1'],
    'a failed refresh must not fall back to the local whitelist once the platform said false');

  mode = 'enabled';
  handle.setEnv('dev');
  await handle.ready;
  assert.equal(handle.getStatus().enabled, true);
});

test('the platform disabled latch survives config edits and only clears on a real answer', async () => {
  const calls = [];
  let mode = 'disabled';
  const target = createFakeTarget({
    timers: true,
    fetchImpl: async (input) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push(url);
      if (url.includes('/api/mock-client/config')) {
        if (mode === 'down') {
          throw new Error('platform offline');
        }
        return jsonResponse(mode === 'disabled'
          ? { enabled: false, projectCode: 'PAY', envCode: 'staging', paths: [], patterns: [] }
          : { enabled: true, projectCode: 'PAY', envCode: 'staging', paths: ['/api/remote'] });
      }
      return new Response(url.startsWith('/mock/') ? 'mock' : 'real', { status: 200 });
    }
  });

  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'staging',
    platformBase: 'http://platform.test',
    paths: ['/api/local/**'],
    refreshIntervalMs: 2000
  }, { target });
  await handle.ready;
  assert.equal(handle.getStatus().platformDisabled, true);

  // Hot reload / re-install with a different env or paths must not be a way back into interception.
  handle.setEnv('dev');
  assert.equal(handle.getStatus().enabled, false, 'setEnv must not lift the latch by itself');
  handle.updateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: ['/api/local/**'],
    refreshIntervalMs: 2000
  });
  const afterEdit = handle.getStatus();
  assert.equal(afterEdit.enabled, false, 'updateConfig must not resurrect the local whitelist');
  assert.equal(afterEdit.platformDisabled, true);
  assert.equal(afterEdit.source, 'platform-disabled');
  await target.fetch('/api/local/1');
  assert.deepEqual(calls.slice(-1), ['/api/local/1'], 'traffic still reaches the real backend');

  // A reachable platform that says "mocked" is the normal way out.
  mode = 'enabled';
  await handle.refresh();
  assert.equal(handle.getStatus().enabled, true);
  assert.equal(handle.getStatus().platformDisabled, false);
  assert.equal(handle.clearPlatformLock(), false, 'nothing to clear once the platform allows mocking');

  // And the explicit escape hatch only matters while the platform cannot answer.
  mode = 'disabled';
  await handle.refresh();
  assert.equal(handle.getStatus().enabled, false);
  mode = 'down';
  assert.equal(handle.clearPlatformLock(), true);
  await handle.ready;
  const manual = handle.getStatus();
  assert.equal(manual.enabled, true, 'clearPlatformLock hands control back to the local whitelist');
  assert.equal(manual.source, 'local');
  assert.ok(manual.paths.length + manual.patterns.length > 0, 'the local whitelist is what applies');
  await target.fetch('/api/local/1');
  assert.equal(calls.slice(-1)[0], '/mock/PAY/api/local/1');

  // The next platform answer re-latches, so the escape hatch is not a permanent opt-out.
  mode = 'disabled';
  await handle.refresh();
  assert.equal(handle.getStatus().enabled, false);
  assert.equal(handle.getStatus().platformDisabled, true);

  handle.uninstall();
});

test('an offline platform still serves the local whitelist and reports the error', async () => {
  const calls = [];
  const target = createFakeTarget({
    timers: true,
    fetchImpl: async (input) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push(url);
      if (url.includes('/api/mock-client/config')) {
        throw new Error('ECONNREFUSED');
      }
      return new Response(url.startsWith('/mock/') ? 'mock' : 'real', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: ['/api/local/**'],
    refreshIntervalMs: 2000
  }, { target });
  await handle.ready;

  const status = handle.getStatus();
  assert.equal(status.source, 'local');
  assert.equal(status.lastError, 'ECONNREFUSED');
  assert.deepEqual(status.paths, []);
  assert.deepEqual(status.patterns, ['/api/local/**']);
  assert.ok(status.lastRefreshAt);
  await target.fetch('/api/local/1');
  assert.equal(calls[calls.length - 1], '/mock/PAY/api/local/1');
});

test('dev guards block a non-loopback host unless allowedHosts or devGuards say otherwise', async () => {
  const calls = [];
  const target = createFakeTarget({
    locationHref: 'http://192.168.1.20:5173/app/',
    fetchImpl: async (input) => {
      calls.push(typeof input === 'string' ? input : input.url);
      return new Response('real', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  }, { target });

  await target.fetch('/api/pay/orders');
  assert.deepEqual(calls, ['/api/pay/orders'], 'nothing is intercepted on an unknown host');
  let status = handle.getStatus();
  assert.equal(status.installed, false);
  assert.equal(status.enabled, false);
  assert.match(status.blockedReason, /不是本机开发地址/);

  handle.updateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    allowedHosts: ['192.168.1.20'],
    refreshIntervalMs: 0
  });
  await target.fetch('/api/pay/orders');
  assert.deepEqual(calls.slice(-1), ['/mock/PAY/api/pay/orders']);

  handle.updateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    devGuards: false,
    refreshIntervalMs: 0
  });
  assert.equal(handle.getStatus().blockedReason, null);
});

test('a production build flag makes installMockClient inert even on localhost', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input) => {
      calls.push(typeof input === 'string' ? input : input.url);
      return new Response('real', { status: 200 });
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  }, { target, devBuildFlag: false });

  await target.fetch('/api/pay/orders');
  assert.deepEqual(calls, ['/api/pay/orders']);
  const status = handle.getStatus();
  assert.equal(status.installed, false);
  assert.match(status.blockedReason, /生产构建/);
});

test('first-screen traffic waits for the platform whitelist instead of bypassing it', async () => {
  const calls = [];
  let releaseConfig;
  const target = createFakeTarget({
    timers: true,
    fetchImpl: (input) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push(url);
      if (url.includes('/api/mock-client/config')) {
        return new Promise((resolve) => {
          releaseConfig = () => resolve(jsonResponse({
            enabled: true,
            projectCode: 'PAY',
            envCode: 'dev',
            paths: [],
            patterns: ['/api/remote/**']
          }));
        });
      }
      return Promise.resolve(new Response(url.startsWith('/mock/') ? 'mock' : 'real', { status: 200 }));
    }
  });
  const handle = installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: [],
    refreshIntervalMs: 30000,
    waitForPlatform: true,
    readyTimeoutMs: 1000
  }, { target });

  const pending = target.fetch('/api/remote/orders');
  await flush();
  assert.deepEqual(calls, ['http://platform.test/api/mock-client/config?projectCode=PAY&envCode=dev'],
    'the business request is queued until the config settles');

  releaseConfig();
  const response = await pending;
  assert.equal(response.status, 200);
  assert.equal(calls[calls.length - 1], '/mock/PAY/api/remote/orders');
  assert.equal(handle.getStatus().pendingFirstRefresh, false);
  handle.uninstall();
});

test('the first-screen wait is bounded by readyTimeoutMs when the platform hangs', async () => {
  const calls = [];
  const target = createFakeTarget({
    timers: true,
    fetchImpl: (input) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push(url);
      if (url.includes('/api/mock-client/config')) {
        return new Promise(() => {});
      }
      return Promise.resolve(new Response(url.startsWith('/mock/') ? 'mock' : 'real', { status: 200 }));
    }
  });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: ['/api/quick/**'],
    refreshIntervalMs: 30000,
    waitForPlatform: true,
    readyTimeoutMs: 20
  }, { target });

  const response = await target.fetch('/api/quick/orders');
  assert.equal(response.status, 200);
  assert.equal(calls[calls.length - 1], '/mock/PAY/api/quick/orders');
});

test('XHR hit rewrites URL, preserves query/body/headers and dispatches events', async () => {
  const XHR = createFakeXhrClass((request) => ({
    status: 200,
    body: `body:${request.url}`
  }));
  const target = createFakeTarget({ XHRClass: XHR });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    refreshIntervalMs: 0
  }, { target });

  const xhr = new target.XMLHttpRequest();
  const events = [];
  xhr.onreadystatechange = () => events.push(['rs', xhr.readyState]);
  xhr.onload = () => events.push(['load', xhr.status, xhr.responseText]);
  xhr.addEventListener('loadend', () => events.push(['loadend', xhr.responseText]));
  xhr.open('POST', '/api/pay/orders?x=1');
  xhr.setRequestHeader('X-Test', 'yes');
  xhr.send('payload');
  await flush();

  assert.equal(XHR.requests.length, 1);
  assert.equal(XHR.requests[0].url, '/mock/PAY/api/pay/orders?x=1');
  assert.equal(XHR.requests[0].method, 'POST');
  assert.equal(XHR.requests[0].body, 'payload');
  assert.equal(headerValue(XHR.requests[0].headers, 'X-Mock-Env'), 'dev');
  assert.equal(headerValue(XHR.requests[0].headers, 'X-Test'), 'yes');
  assert.equal(xhr.status, 200);
  assert.equal(xhr.responseText, 'body:/mock/PAY/api/pay/orders?x=1');
  assert.ok(events.some((event) => event[0] === 'load' && event[1] === 200));
  assert.ok(events.some((event) => event[0] === 'loadend'));
});

test('XHR passes through unmatched, excluded and already-mocked requests', async () => {
  const XHR = createFakeXhrClass(() => ({ status: 200, body: 'ok' }));
  const target = createFakeTarget({ XHRClass: XHR });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/**'],
    excludePaths: ['/api/pay/health'],
    refreshIntervalMs: 0
  }, { target });

  for (const url of ['/api/other', '/api/pay/health', '/mock/PAY/api/pay/orders']) {
    const xhr = new target.XMLHttpRequest();
    xhr.open('GET', url);
    xhr.send();
  }
  await flush();
  assert.deepEqual(XHR.requests.map((request) => request.url),
    ['/api/other', '/api/pay/health', '/mock/PAY/api/pay/orders']);
  for (const request of XHR.requests) {
    assert.equal(headerValue(request.headers, 'X-Mock-Env'), undefined);
  }
});

test('XHR fallbackOn404 false returns mock 404 without retry', async () => {
  const XHR = createFakeXhrClass((request) => ({
    status: request.url.startsWith('/mock/') ? 404 : 200,
    body: request.url.startsWith('/mock/') ? 'mock-404' : 'real-ok'
  }));
  const target = createFakeTarget({ XHRClass: XHR });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/fallback'],
    fallbackOn404: false,
    refreshIntervalMs: 0
  }, { target });

  const xhr = new target.XMLHttpRequest();
  xhr.open('GET', '/api/fallback');
  xhr.send();
  await flush();
  assert.equal(XHR.requests.length, 1);
  assert.equal(xhr.status, 404);
  assert.equal(xhr.responseText, 'mock-404');
});

test('XHR fallbackOn404 retries the real backend without exposing mock 404 events', async () => {
  const XHR = createFakeXhrClass((request) => {
    if (request.url.startsWith('/mock/PAY/api/fallback')) {
      return { status: 404, body: 'mock-404' };
    }
    if (request.url === '/api/fallback?x=1') {
      return { status: 200, body: 'real-ok' };
    }
    return { status: 500, body: 'unexpected' };
  });
  const target = createFakeTarget({ XHRClass: XHR });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/fallback'],
    fallbackOn404: true,
    refreshIntervalMs: 0
  }, { target });

  const xhr = new target.XMLHttpRequest();
  const observed = [];
  const loads = [];
  xhr.onreadystatechange = () => observed.push([xhr.readyState, xhr.status]);
  xhr.onload = () => loads.push([xhr.status, xhr.responseText]);
  xhr.open('GET', '/api/fallback?x=1');
  xhr.setRequestHeader('X-Test', 'keep');
  xhr.send();
  await flush();

  assert.equal(XHR.requests.length, 2);
  assert.equal(XHR.requests[0].url, '/mock/PAY/api/fallback?x=1');
  assert.equal(headerValue(XHR.requests[0].headers, 'X-Mock-Env'), 'dev');
  assert.equal(XHR.requests[1].url, '/api/fallback?x=1');
  assert.equal(headerValue(XHR.requests[1].headers, 'X-Mock-Env'), undefined);
  assert.equal(headerValue(XHR.requests[1].headers, 'X-Test'), 'keep');
  assert.equal(xhr.status, 200);
  assert.equal(xhr.responseText, 'real-ok');
  assert.deepEqual(loads, [[200, 'real-ok']]);
  assert.ok(observed.every(([, status]) => status !== 404));
});

test('XHR sync fallbackOn404 retries synchronously and ends with the real status', () => {
  const XHR = createFakeXhrClass((request) => {
    if (request.url.startsWith('/mock/')) {
      return { status: 404, body: 'mock-404' };
    }
    return { status: 200, body: 'real-ok' };
  });
  const target = createFakeTarget({ XHRClass: XHR });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/sync-fallback'],
    fallbackOn404: true,
    refreshIntervalMs: 0
  }, { target });

  const xhr = new target.XMLHttpRequest();
  xhr.open('GET', '/api/sync-fallback', false);
  xhr.send();
  assert.equal(XHR.requests.length, 2);
  assert.equal(XHR.requests[0].url, '/mock/PAY/api/sync-fallback');
  assert.equal(XHR.requests[1].url, '/api/sync-fallback');
  assert.equal(xhr.status, 200);
  assert.equal(xhr.responseText, 'real-ok');
});
