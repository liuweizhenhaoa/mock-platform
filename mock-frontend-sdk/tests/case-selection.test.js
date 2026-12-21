import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  caseKeyMatches,
  normalizeCaseKey,
  normalizeCaseName,
  normalizeConfig,
  pickCaseForRequest,
  validateConfig,
  MOCK_CASE_HEADER,
  MOCK_ENV_HEADER
} from '../src/config.js';
import { installMockClient } from '../src/index.js';
import { mockPlatformPlugin } from '../src/vite-plugin.js';
import { installMockClient as installStripped } from '../src/no-op.js';
import { createFakeTarget, createFakeXhrClass, flush, headerValue } from './support/fake-xhr.js';

/* ------------------------------------------------------------------ *
 * Config layer: one line in mock.config.json picks the Case
 * ------------------------------------------------------------------ */

test('caseName is normalized, tolerates the `case` alias and stays out of the way when empty', () => {
  assert.equal(normalizeConfig({}).caseName, '');
  assert.deepEqual(normalizeConfig({}).cases, {});
  assert.equal(normalizeConfig({ caseName: '  timeout-500  ' }).caseName, 'timeout-500');
  assert.equal(normalizeConfig({ case: 'user-not_found:v2' }).caseName, 'user-not_found:v2');
  assert.equal(normalizeConfig({ caseName: null }).caseName, '');
});

test('an illegal Case name fails early with an actionable message instead of breaking fetch()', () => {
  // Header injection: a CRLF would turn one header into two.
  assert.throws(() => normalizeCaseName('ok\r\nX-Evil: 1'), /换行或控制字符/);
  assert.throws(() => normalizeConfig({ caseName: 'a\nb' }), /换行或控制字符/);
  // Non-ASCII cannot be a header value in any browser.
  assert.throws(() => normalizeCaseName('超时'), /ASCII/);
  assert.throws(() => normalizeConfig({ case: 'bad name' }), /不是合法的 Case 名/);
  assert.throws(() => normalizeCaseName('x'.repeat(65)), /最长 64/);
  assert.throws(() => normalizeConfig({ cases: { 'POST /api/pay': 'bad name' } }), /cases\["POST \/api\/pay"\]/);
  // Legal names used by the platform docs stay accepted.
  assert.equal(normalizeCaseName('pay-timeout.v2-1'), 'pay-timeout.v2-1');
});

test('case keys normalize to `METHOD PATH` and match with the platform wildcard syntax', () => {
  assert.equal(normalizeCaseKey('post /api/pay'), 'POST /api/pay');
  assert.equal(normalizeCaseKey('api/pay'), '/api/pay');
  assert.equal(normalizeCaseKey('  /api/pay/  x  '), '/api/pay/ x');
  assert.equal(caseKeyMatches('POST /api/pay', 'POST', '/api/pay'), true);
  assert.equal(caseKeyMatches('POST /api/pay', 'GET', '/api/pay'), false);
  assert.equal(caseKeyMatches('ANY /api/pay', 'GET', '/api/pay'), true);
  assert.equal(caseKeyMatches('/api/pay/**', 'POST', '/api/pay/orders'), true);
  assert.equal(caseKeyMatches('/api/pay', 'POST', '/api/pay/orders'), false);
});

test('the most specific Case wins: pinned method first, then the longer path', () => {
  const cases = {
    '/api/**': 'coarse',
    'ANY /api/pay/**': 'any-method',
    'POST /api/pay/orders': 'exact',
    'POST /api/pay/**': 'wildcard'
  };
  assert.equal(pickCaseForRequest(cases, 'POST', '/api/pay/orders'), 'exact');
  assert.equal(pickCaseForRequest(cases, 'DELETE', '/api/pay/orders'), 'any-method');
  assert.equal(pickCaseForRequest(cases, 'POST', '/api/pay/refunds'), 'wildcard');
  assert.equal(pickCaseForRequest(cases, 'POST', '/other/thing'), '');
  assert.equal(pickCaseForRequest({ '/api/search': 'search' }, 'GET', '/api/search'), 'search');
});

test('validateConfig keeps working with Case fields and does not invent a default', () => {
  const config = validateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    caseName: 'timeout-500',
    cases: { 'POST /api/pay/orders': 'declined' },
    paths: ['/api/pay/**']
  });
  assert.equal(config.caseName, 'timeout-500');
  assert.deepEqual(Object.keys(config.cases), ['POST /api/pay/orders']);
});

/* ------------------------------------------------------------------ *
 * Browser SDK: business code stays header-free
 * ------------------------------------------------------------------ */

function capturingTarget() {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      calls.push({ input, init, headers: init && init.headers });
      return new Response('mocked', { status: 200 });
    }
  });
  return { target, calls };
}

const BASE_CONFIG = {
  enabled: true,
  projectCode: 'PAY',
  envCode: 'dev',
  paths: ['/api/pay/**', '/api/search'],
  refreshIntervalMs: 0
};

test('config caseName rides along on every mocked request, next to X-Mock-Env', async () => {
  const { target, calls } = capturingTarget();
  installMockClient({ ...BASE_CONFIG, caseName: 'timeout-500' }, { target });

  await target.fetch('/api/pay/orders', { method: 'POST', body: '{}' });
  assert.equal(calls[0].headers.get(MOCK_CASE_HEADER), 'timeout-500');
  assert.equal(calls[0].headers.get(MOCK_ENV_HEADER), 'dev');

  // A Request input goes through the other branch and must behave identically.
  await target.fetch(new Request('http://localhost:5173/api/search?q=1', { method: 'PUT' }));
  assert.equal(calls[1].input.headers.get(MOCK_CASE_HEADER), 'timeout-500');
});

test('per-interface cases beat the global caseName and stay scoped to their method+path', async () => {
  const { target, calls } = capturingTarget();
  installMockClient({
    ...BASE_CONFIG,
    caseName: 'global-default',
    cases: { 'POST /api/pay/orders': 'card-declined', '/api/search': 'empty-result' }
  }, { target });

  await target.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].headers.get(MOCK_CASE_HEADER), 'card-declined');
  await target.fetch('/api/pay/orders', { method: 'GET' });
  assert.equal(calls[1].headers.get(MOCK_CASE_HEADER), 'global-default');
  await target.fetch('/api/search');
  assert.equal(calls[2].headers.get(MOCK_CASE_HEADER), 'empty-result');
});

test('no Case selected means no X-Mock-Case header, so the platform fallback answers', async () => {
  const { target, calls } = capturingTarget();
  installMockClient(BASE_CONFIG, { target });
  await target.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].headers.has(MOCK_CASE_HEADER), false);
  assert.equal(calls[0].headers.has(MOCK_ENV_HEADER), true);
});

test('XHR gets the Case header too, including the per-interface pick', async () => {
  const sent = [];
  const XHRClass = createFakeXhrClass((request) => {
    sent.push(request);
    return { status: 200, body: 'ok' };
  });
  const target = createFakeTarget({
    XHRClass,
    fetchImpl: async () => new Response('ok', { status: 200 })
  });
  installMockClient({
    ...BASE_CONFIG,
    cases: { 'POST /api/pay/orders': 'risk-hold' },
    caseName: 'fallback-case'
  }, { target });

  const xhr = new target.XMLHttpRequest();
  xhr.open('POST', '/api/pay/orders');
  xhr.send('{}');
  await flush();
  assert.equal(sent.length, 1);
  assert.equal(sent[0].url, '/mock/PAY/api/pay/orders');
  assert.equal(headerValue(sent[0].headers, MOCK_CASE_HEADER), 'risk-hold');

  const other = new target.XMLHttpRequest();
  other.open('GET', '/api/search');
  other.send();
  await flush();
  assert.equal(headerValue(sent[1].headers, MOCK_CASE_HEADER), 'fallback-case');
});

/* ------------------------------------------------------------------ *
 * Runtime switching, per-tab isolation, persistence across reload
 * ------------------------------------------------------------------ */

test('handle.setCase switches this page only, globally or per interface, and clears back to the file', async () => {
  const calls = [];
  const live = createFakeTarget({
    storage: true,
    fetchImpl: async (input, init) => {
      calls.push(init && init.headers);
      return new Response('mocked', { status: 200 });
    }
  });
  const handle = installMockClient({ ...BASE_CONFIG, caseName: 'file-case' }, { target: live });

  assert.deepEqual(handle.getCase(), {
    global: '',
    byEndpoint: {},
    file: { global: 'file-case', byEndpoint: {} },
    source: 'config'
  });

  assert.equal(handle.setCase('clicked-case').global, 'clicked-case');
  await live.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].get(MOCK_CASE_HEADER), 'clicked-case');

  assert.equal(handle.setCase('POST /api/search', 'search-slow').byEndpoint['POST /api/search'], 'search-slow');
  assert.equal(handle.caseFor('/api/search', 'POST'), 'search-slow');
  assert.equal(handle.caseFor('/api/search', 'GET'), 'clicked-case');
  await live.fetch('/api/search', { method: 'POST' });
  assert.equal(calls[1].get(MOCK_CASE_HEADER), 'search-slow');

  // Clearing one entry falls back to the tab's global override, clearing the global to the file.
  handle.setCase('POST /api/search', null);
  assert.equal(handle.caseFor('/api/search', 'POST'), 'clicked-case');
  handle.setCase(null);
  assert.equal(handle.caseFor('/api/search', 'POST'), 'file-case');
  assert.equal(handle.getCase().global, '');
  assert.equal(handle.getCase().source, 'config');

  // ...and another page (its own storage) is completely unaffected by this tab's clicks.
  const otherCalls = [];
  const other = createFakeTarget({
    storage: true,
    fetchImpl: async (input, init) => {
      otherCalls.push(init && init.headers);
      return new Response('mocked', { status: 200 });
    }
  });
  const untouched = installMockClient({ ...BASE_CONFIG, caseName: 'file-case' }, { target: other });
  assert.equal(untouched.getCase().global, '');
  assert.equal(untouched.getCase().source, 'config');
  await other.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(otherCalls[0].get(MOCK_CASE_HEADER), 'file-case');
});

test('a reload keeps the tab selection, another tab keeps mock.config.json', async () => {
  const shared = createFakeTarget({ storage: true });
  const first = installMockClient({ ...BASE_CONFIG, caseName: 'file-case' }, {
    target: createFakeTarget({
      storage: true,
      sessionStorage: shared.sessionStorage,
      fetchImpl: async () => new Response('ok', { status: 200 })
    })
  });
  first.setCase('POST /api/pay/orders', 'declined');
  const stored = shared.sessionStorage.getItem('mock-frontend-sdk:case');
  assert.match(stored, /declined/);

  // Same sessionStorage, fresh JS context: exactly what a page reload looks like.
  const calls = [];
  const reloaded = createFakeTarget({
    storage: true,
    sessionStorage: shared.sessionStorage,
    fetchImpl: async (input, init) => {
      calls.push(init && init.headers);
      return new Response('ok', { status: 200 });
    }
  });
  const second = installMockClient(BASE_CONFIG, { target: reloaded });
  assert.equal(second.getCase().byEndpoint['POST /api/pay/orders'], 'declined');
  assert.equal(second.getCase().source, 'session');
  assert.equal(second.getStatus().caseSelection.global, '');
  await reloaded.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].get(MOCK_CASE_HEADER), 'declined');

  // A different tab (its own storage) and a file that names no Case sends nothing at all.
  const isolatedCalls = [];
  const other = createFakeTarget({
    storage: true,
    fetchImpl: async (input, init) => {
      isolatedCalls.push(init && init.headers);
      return new Response('ok', { status: 200 });
    }
  });
  installMockClient(BASE_CONFIG, { target: other });
  await other.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(isolatedCalls[0].has(MOCK_CASE_HEADER), false);
});

test('broken stored JSON degrades to the config file instead of throwing at startup', async () => {
  const calls = [];
  const target = createFakeTarget({
    storage: true,
    sessionStorage: {
      getItem: () => '{oops',
      setItem: () => {
        throw new Error('quota');
      }
    },
    fetchImpl: async (input, init) => {
      calls.push(init && init.headers);
      return new Response('ok', { status: 200 });
    }
  });
  const warnings = [];
  target.console = { warn: (text) => warnings.push(text), log() {}, info() {}, error() {} };
  const handle = installMockClient({ ...BASE_CONFIG, caseName: 'file-case' }, { target });

  assert.equal(handle.getCase().source, 'config');
  handle.setCase('runtime-case');
  await target.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].get(MOCK_CASE_HEADER), 'runtime-case');
  assert.ok(warnings.some((text) => text.includes('无法持久化')));
});

/* ------------------------------------------------------------------ *
 * Guards must not regress: a blocked or production page gets nothing
 * ------------------------------------------------------------------ */

test('a non-loopback page gets no rewrite and no Case header while the guards stay on', async () => {
  const calls = [];
  const target = createFakeTarget({
    storage: true,
    locationHref: 'https://pay.example.com/checkout',
    fetchImpl: async (input, init) => {
      calls.push({
        url: typeof input === 'string' ? input : input.url,
        headers: (init && init.headers) || null
      });
      return new Response('real', { status: 200 });
    }
  });
  const handle = installMockClient({
    ...BASE_CONFIG,
    caseName: 'timeout-500',
    cases: { 'POST /api/pay/orders': 'declined' }
  }, { target });

  assert.equal(handle.getStatus().enabled, false);
  await target.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].url, '/api/pay/orders');
  assert.equal(calls[0].headers, null);

  // ...and the debug switch cannot smuggle interception back in.
  handle.setCase('declined');
  await target.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[1].url, '/api/pay/orders');
  assert.equal(calls[1].headers, null);
});

test('devGuards:false is the explicit override and the Case header then follows it', async () => {
  const calls = [];
  const target = createFakeTarget({
    locationHref: 'https://teammate.example:5173/app/',
    fetchImpl: async (input, init) => {
      calls.push(init && init.headers);
      return new Response('mocked', { status: 200 });
    }
  });
  installMockClient({
    ...BASE_CONFIG,
    devGuards: false,
    allowedHosts: [],
    caseName: 'shared-debug'
  }, { target });
  await target.fetch('/api/pay/orders', { method: 'POST' });
  assert.equal(calls[0].get(MOCK_CASE_HEADER), 'shared-debug');
});

test('unmocked paths never receive the Case header either', async () => {
  const calls = [];
  const target = createFakeTarget({
    fetchImpl: async (input, init) => {
      calls.push({ url: typeof input === 'string' ? input : input.url, headers: init && init.headers });
      return new Response('real', { status: 200 });
    }
  });
  installMockClient({ ...BASE_CONFIG, caseName: 'timeout-500' }, { target });
  await target.fetch('/api/other/thing', { method: 'POST' });
  assert.equal(calls[0].url, '/api/other/thing');
  assert.equal(calls[0].headers === undefined || !calls[0].headers.has(MOCK_CASE_HEADER), true);
});

/* ------------------------------------------------------------------ *
 * window.__mock — the one-click switch, and the stripped build
 * ------------------------------------------------------------------ */

test('window.__mock reads and switches Cases without any business-code header', async () => {
  const calls = [];
  const target = createFakeTarget({
    storage: true,
    fetchImpl: async (input, init) => {
      calls.push(init && init.headers);
      return new Response('mocked', { status: 200 });
    }
  });
  const handle = installMockClient({ ...BASE_CONFIG, caseName: 'file-case' }, { target });
  assert.equal(target.__mock.handle, handle);
  assert.equal(target.__mock.case().global, '');
  assert.equal(target.__mock.case('clicked').global, 'clicked');
  assert.equal(target.__mock.case('POST /api/search', 'slow-search').byEndpoint['POST /api/search'], 'slow-search');
  await target.fetch('/api/search', { method: 'POST' });
  assert.equal(calls[0].get(MOCK_CASE_HEADER), 'slow-search');
  target.__mock.clear();
  await target.fetch('/api/search', { method: 'POST' });
  assert.equal(calls[1].get(MOCK_CASE_HEADER), 'file-case');
  assert.equal(typeof target.__mock.status().enabled, 'boolean');

  handle.uninstall();
  assert.equal(target.__mock, undefined);
});

test('an app that already owns window.__mock keeps it; the SDK uses window.__mockPlatform', () => {
  const appGlobal = { mine: true };
  const target = createFakeTarget({ storage: true });
  target.__mock = appGlobal;
  installMockClient({ ...BASE_CONFIG, caseName: 'file-case' }, { target });
  assert.equal(target.__mock, appGlobal);
  assert.equal(typeof target.__mockPlatform.case, 'function');
});

test('the stripped production stub is inert and creates no debug global', () => {
  const target = createFakeTarget({ storage: true });
  const handle = installStripped();
  assert.equal(handle.getCase().source, 'none');
  assert.equal(handle.setCase('nope').global, '');
  assert.equal(handle.caseFor('/api/pay/orders', 'POST'), '');
  assert.equal(handle.getStatus().caseSelection.source, 'none');
  assert.equal(target.__mock, undefined);
  assert.equal(target.__mockPlatform, undefined);
});

/* ------------------------------------------------------------------ *
 * Vite plugin: the proxy route carries the same selection, live
 * ------------------------------------------------------------------ */

test('plugin proxy entries send X-Mock-Case and keep the browser header on /mock', () => {
  const proxy = mockPlatformPlugin({
    config: { ...BASE_CONFIG, caseName: 'timeout-500' }
  }).config({ server: {} }, { command: 'serve' }).server.proxy;
  const rule = Object.values(proxy).find((entry) => entry.rewrite);
  assert.equal(rule.headers[MOCK_ENV_HEADER], 'dev');
  assert.equal(rule.headers[MOCK_CASE_HEADER], 'timeout-500');
  // The bootstrap /mock entry must stay header-free so an SDK override is never stomped.
  assert.equal(proxy['^/mock(?:/|\\?|$)'].headers, undefined);
});

test('editing caseName or cases takes effect on the next proxy request without a restart', async () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-livecase-'));
  try {
    const write = (extra) => writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: true, projectCode: 'PAY', envCode: 'dev', paths: ['/api/pay/**'], ...extra
    }));
    write({ caseName: 'file-case' });
    const plugin = mockPlatformPlugin({ root: dir });
    const proxy = plugin.config({ root: dir, server: {} }, { command: 'serve' }).server.proxy;
    const rule = Object.values(proxy).find((entry) => entry.rewrite);
    const handlers = [];
    rule.configure({ on: (event, handler) => { if (event === 'proxyReq') handlers.push(handler); } });

    const send = (request) => {
      const headers = {};
      for (const handler of handlers) {
        handler({ setHeader: (name, value) => { headers[name] = value; } }, request);
      }
      return headers;
    };
    assert.equal(send({ url: '/api/pay/orders', method: 'POST' })[MOCK_CASE_HEADER], 'file-case');

    const events = new Map();
    plugin.configureServer({
      watcher: { on: (name, handler) => events.set(name, handler) },
      ws: { send() {} },
      moduleGraph: { getModuleById: () => ({}), invalidateModule() {} },
      config: { logger: { info() {}, warn() {} } }
    });
    write({ caseName: 'edited-case', cases: { 'POST /api/pay/orders': 'declined' } });
    events.get('change')(path.join(dir, 'mock.config.json'));
    await new Promise((resolve) => setTimeout(resolve, 120));

    assert.equal(send({ url: '/api/pay/orders', method: 'POST' })[MOCK_CASE_HEADER], 'declined');
    assert.equal(send({ url: '/api/pay/list', method: 'POST' })[MOCK_CASE_HEADER], 'edited-case');
    assert.equal(send({ url: '/api/pay/orders', method: 'GET' })[MOCK_CASE_HEADER], 'edited-case');
    assert.equal(plugin.load(plugin.resolveId('virtual:mock-platform/config')).includes('declined'), true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
