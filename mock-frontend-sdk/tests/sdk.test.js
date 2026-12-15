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

test('fetch handles absolute URLs, Request input and unmatched pass-through', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push({ url, input, init });
      return new Response('real', { status: 200 });
    }
  });
  installMockClient({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/pay/orders'],
    refreshIntervalMs: 0
  }, { target });

  await target.fetch('https://real.example.com/api/pay/orders?from=abs');
  assert.equal(calls[0].url, '/mock/PAY/api/pay/orders?from=abs');

  await target.fetch(new Request('https://real.example.com/api/pay/orders?from=request', {
    method: 'POST',
    headers: { 'X-Test': 'request' },
    body: 'body'
  }));
  assert.equal(calls[1].url, 'http://localhost:5173/mock/PAY/api/pay/orders?from=request');
  assert.equal(calls[1].input.headers.get('X-Mock-Env'), 'dev');
  assert.equal(calls[1].input.headers.get('X-Test'), 'request');
  assert.equal(calls[1].input.method, 'POST');

  await target.fetch('/api/other?keep=1', { headers: { 'X-Test': 'unmatched' } });
  assert.equal(calls[2].url, '/api/other?keep=1');
  assert.equal(calls[2].init.headers['X-Test'], 'unmatched');
  assert.equal(headerValue([['X-Test', calls[2].init.headers['X-Test']]], 'X-Mock-Env'), undefined);

  await target.fetch('/mock/PAY/api/pay/orders?already=1');
  assert.equal(calls[3].url, '/mock/PAY/api/pay/orders?already=1');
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

test('fetch fallbackOn404 defaults false and only falls back when enabled', async () => {
  const calls = [];
  let mockStatus = 404;
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      const url = typeof input === 'string' ? input : input.url;
      calls.push({ url, init });
      if (url.startsWith('/mock/')) {
        return new Response('mock-404', { status: mockStatus });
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
  const first = await target.fetch('/api/pay/orders?x=1');
  assert.equal(first.status, 404);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, '/mock/PAY/api/pay/orders?x=1');
  target[Symbol.for('mock-platform.frontend-sdk.state')].handle.uninstall();

  const calls2 = [];
  const target2 = createFakeTarget({
    fetchImpl: async (input, init) => {
      const url = typeof input === 'string' ? input : input.url;
      calls2.push({ url, init });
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
    fallbackOn404: true,
    refreshIntervalMs: 0
  }, { target: target2 });
  const fallback = await target2.fetch('/api/pay/orders?x=1', {
    method: 'POST',
    headers: { 'X-Test': '1' },
    body: 'payload'
  });
  assert.equal(fallback.status, 200);
  assert.equal(await fallback.text(), 'real-ok');
  assert.equal(calls2.length, 2);
  assert.equal(calls2[0].url, '/mock/PAY/api/pay/orders?x=1');
  assert.equal(calls2[0].init.headers.get('X-Mock-Env'), 'dev');
  assert.equal(calls2[1].url, '/api/pay/orders?x=1');
  assert.equal(calls2[1].init.headers['X-Test'], '1');
  assert.equal(calls2[1].init.method, 'POST');
  assert.equal(calls2[1].init.body, 'payload');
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

  const response = await target.fetch(new Request('https://real.example.com/api/pay/123?a=1', {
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
  assert.equal(calls[1].url, 'https://real.example.com/api/pay/123?a=1');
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
