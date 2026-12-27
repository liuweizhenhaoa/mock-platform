import test from 'node:test';
import assert from 'node:assert/strict';
import {
  MOCK_CASE_HEADER,
  MOCK_ENV_HEADER,
  isSafeCaseName,
  normalizeInterfaces
} from '../src/config.js';
import { installMockClient } from '../src/index.js';
import { installMockClient as installStripped } from '../src/no-op.js';
import { mountPanel } from '../src/panel.js';
import {
  createFakeTarget,
  createFakeXhrClass,
  flush,
  jsonResponse
} from './support/fake-xhr.js';
import { collect, selectNodes, walkNodes, withFakeDom } from './support/fake-dom.js';

const BASE_CONFIG = {
  enabled: true,
  projectCode: 'PAY',
  envCode: 'dev',
  paths: ['/api/pay/**'],
  refreshIntervalMs: 30000
};

const PLATFORM_INTERFACES = [
  {
    method: 'POST',
    path: '/api/pay',
    displayName: 'POST /api/pay',
    cases: [
      {
        name: 'timeout', ruleId: 31, priority: 30, enabled: true, fallback: false,
        switchable: true, statusCode: 504, delayMs: 5000, conditions: [], sequence: null
      },
      {
        name: 'declined', ruleId: 30, priority: 20, enabled: true, fallback: false,
        switchable: true, statusCode: 200, delayMs: 0,
        conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'equals', value: 'declined' }],
        sequence: null
      },
      {
        name: '', ruleId: 12, priority: 10, enabled: true, fallback: true, switchable: false,
        statusCode: 200, delayMs: 0, conditions: [], sequence: null
      }
    ]
  },
  {
    method: 'GET',
    path: '/api/pay/orders',
    displayName: 'GET /api/pay/orders',
    cases: [
      {
        name: 'vip', ruleId: 44, priority: 5, enabled: true, fallback: false, switchable: false,
        statusCode: 200, delayMs: 120, conditions: [{ kind: 'query', field: 'tier', operator: 'equals', value: 'vip' }]
      }
    ]
  }
];

/** A target whose fetch serves the platform config plus canned business responses. */
function platformTarget({ config, business } = {}) {
  const calls = [];
  const fetchImpl = async (input, init) => {
    const url = typeof input === 'string' ? input : (input && input.url) || String(input);
    const headers = new Headers((init && init.headers)
      || (input && input.headers) || undefined);
    calls.push({ url, headers });
    if (url.includes('/api/mock-client/config')) {
      return jsonResponse(config === undefined ? {
        enabled: true, projectCode: 'PAY', envCode: 'dev',
        paths: ['/api/pay/**'], patterns: [], interfaces: PLATFORM_INTERFACES
      } : config);
    }
    // Business answers are keyed by the *original* path: /mock/PAY/api/pay is still /api/pay.
    const rewritten = new URL(url, 'http://localhost:5173').pathname
      .replace(/^\/mock\/[^/]+/, '');
    const answer = (business && business(rewritten))
      || { status: 200, body: '{}', headers: {} };
    return new Response(answer.body === undefined ? '{}' : answer.body, {
      status: answer.status === undefined ? 200 : answer.status,
      headers: answer.headers || {}
    });
  };
  return {
    target: createFakeTarget({
      fetchImpl,
      timers: true,
      storage: true,
      locationHref: 'http://localhost:5173/app/'
    }),
    calls
  };
}

const settle = async (times = 3) => {
  for (let i = 0; i < times; i += 1) {
    await flush();
  }
};

/* ------------------------------------------------------------------ *
 * The platform's Case catalogue, parsed defensively
 * ------------------------------------------------------------------ */

test('normalizeInterfaces keeps the shape the panel renders and repairs the rest', () => {
  const interfaces = normalizeInterfaces(PLATFORM_INTERFACES);
  assert.equal(interfaces.length, 2);
  assert.deepEqual(interfaces[0].cases.map((entry) => entry.name), ['timeout', 'declined', '']);
  assert.equal(interfaces[0].cases[0].switchable, true);
  // A Case without a legal header value is listed for reading only.
  assert.equal(interfaces[0].cases[2].fallback, true);
  assert.equal(interfaces[0].cases[2].switchable, false);
  assert.deepEqual(interfaces[1].cases[0].conditions, [
    { kind: 'query', field: 'tier', operator: 'equals', value: 'vip' }
  ]);
  assert.equal(interfaces[1].cases[0].delayMs, 120);
  assert.equal(interfaces[1].cases[0].sequence, null);
});

test('超时 / 断连 原样带出，未知模式和旧数据都降级为正常返回', () => {
  const [iface] = normalizeInterfaces([{
    method: 'POST',
    path: '/api/pay',
    displayName: 'POST /api/pay',
    cases: [
      { name: 'reset-case', fault: 'reset' },
      { name: 'timeout-case', fault: 'timeout' },
      { name: 'weird-case', fault: 'drop-connection' },
      { name: 'legacy-case' }
    ]
  }]);
  assert.deepEqual(iface.cases.map((entry) => entry.fault), ['reset', 'timeout', null, null]);
});

test('platform catalogue data is never trusted: bad entries drop, nothing throws', () => {
  assert.deepEqual(normalizeInterfaces(undefined), []);
  assert.deepEqual(normalizeInterfaces('nope'), []);
  assert.deepEqual(normalizeInterfaces([null, 'x', {}, { path: '  ' }, 42]), []);
  const [only] = normalizeInterfaces([
    { path: '/api/pay', cases: 'nope' },
    { path: 'bad/no-slash' }
  ]);
  assert.equal(only.method, 'GET');
  assert.equal(only.path, '/api/pay');
  assert.equal(only.displayName, 'GET /api/pay');
  assert.deepEqual(only.cases, []);
  // A switchable flag without a legal name cannot be clicked — including the "*" an older platform
  // used to advertise for a rule that merely requires the marker header.
  const [weird] = normalizeInterfaces([
    {
      path: '/api/x',
      cases: [{ name: '超时', switchable: true }, { name: 'ok', switchable: true },
        { name: '*', switchable: true, conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'exists', value: '*' }] }]
    }
  ]);
  assert.deepEqual(weird.cases.map((entry) => entry.switchable), [false, true, false]);
  assert.equal(weird.cases[2].name, '');
  // Oversized payloads are truncated rather than rendered forever.
  assert.equal(normalizeInterfaces([{ path: '/a' }].concat(Array(300).fill({ path: '/b' }))).length, 200);
  assert.equal(normalizeInterfaces([{ path: '/a', cases: Array(40).fill({ name: 'c' }) }])[0].cases.length, 20);
  assert.equal(isSafeCaseName('timeout-500'), true);
  assert.equal(isSafeCaseName('超时'), false);
  assert.equal(isSafeCaseName(''), false);
  assert.equal(isSafeCaseName('*'), false);
});

test('handle.getInterfaces waits for the platform and forgets it when mock is disabled', async () => {
  const first = platformTarget();
  const handle = installMockClient(BASE_CONFIG, { target: first.target });
  await handle.ready;
  assert.equal(handle.getInterfaces().length, 2);
  // The handle hands out copies: clicking around must not mutate the cached catalogue.
  handle.getInterfaces()[0].cases.pop();
  assert.equal(handle.getInterfaces()[0].cases.length, 3);

  const off = platformTarget({
    config: { enabled: false, paths: ['/api/pay/**'], patterns: [], interfaces: PLATFORM_INTERFACES }
  });
  const offHandle = installMockClient(BASE_CONFIG, { target: off.target });
  await offHandle.ready;
  assert.deepEqual(offHandle.getInterfaces(), []);

  // No platform answer yet (offline on the first request) means no list, not a crash.
  const broken = platformTarget({ config: null });
  broken.target.fetch = async () => new Response('boom', { status: 500 });
  const brokenHandle = installMockClient(BASE_CONFIG, { target: broken.target });
  await brokenHandle.ready;
  assert.deepEqual(brokenHandle.getInterfaces(), []);
});

/* ------------------------------------------------------------------ *
 * Hit evidence, read back from the response headers
 * ------------------------------------------------------------------ */

test('recentHits records what the platform actually answered, newest first', async () => {
  const { target } = platformTarget({
    business: () => ({
      status: 200,
      body: '{"ok":1}',
      headers: {
        'X-Mock-Result': 'HIT',
        'X-Mock-Rule-Id': '30',
        'X-Mock-Case': 'declined',
        'X-Mock-Match-Mode': 'PRIORITY',
        'X-Mock-Trace-Id': 'trace-30'
      }
    })
  });
  const handle = installMockClient({ ...BASE_CONFIG, caseName: 'declined' }, { target });
  await handle.ready;
  await target.fetch('/api/pay', { method: 'POST' });
  const hits = handle.recentHits();
  assert.equal(hits.length, 1);
  assert.deepEqual({
    method: hits[0].method, path: hits[0].path, status: hits[0].status, result: hits[0].result,
    ruleId: hits[0].ruleId, mockCase: hits[0].mockCase, selectedCase: hits[0].selectedCase,
    matchMode: hits[0].matchMode, traceId: hits[0].traceId
  }, {
    method: 'POST', path: '/api/pay', status: 200, result: 'HIT', ruleId: '30',
    mockCase: 'declined', selectedCase: 'declined', matchMode: 'PRIORITY', traceId: 'trace-30'
  });
  assert.match(hits[0].at, /^\d{4}-\d{2}-\d{2}T/);
  assert.equal(handle.getStatus().stats.rewritten, 1);

  await target.fetch('/api/pay/orders', { method: 'GET' });
  assert.equal(handle.recentHits()[0].path, '/api/pay/orders');
  assert.equal(handle.recentHits().length, 2);
});

/** The panel has to distinguish "you asked for X" from "the platform used X". */
test('a MISS and an ignored Case stay visible instead of being rewritten as success', async () => {
  const { target } = platformTarget({
    business: (pathname) => (pathname === '/api/pay'
      ? { status: 404, body: '{"error":"NO_RULE"}', headers: { 'X-Mock-Result': 'MISS' } }
      : { status: 200, body: '{}', headers: { 'X-Mock-Result': 'HIT', 'X-Mock-Rule-Id': '12' } })
  });
  const handle = installMockClient({ ...BASE_CONFIG, caseName: 'no-such-case' }, { target });
  await handle.ready;
  await target.fetch('/api/pay', { method: 'POST' });
  const miss = handle.recentHits()[0];
  assert.equal(miss.result, 'MISS');
  assert.equal(miss.mockCase, '');
  assert.equal(miss.selectedCase, 'no-such-case');

  // Fallback re-sends to the real backend; the mock attempt is still the logged evidence.
  await target.fetch('/api/pay/orders', { method: 'GET' });
  const fellBack = handle.recentHits().find((hit) => hit.path === '/api/pay/orders');
  assert.equal(fellBack.result, 'HIT');
  assert.equal(fellBack.mockCase, '');
  assert.equal(fellBack.selectedCase, 'no-such-case');
  assert.equal(handle.getStatus().stats.fallbacks, 1);
});

test('the hit log is capped so a chatty page cannot grow it forever', async () => {
  const { target } = platformTarget();
  const handle = installMockClient(BASE_CONFIG, { target });
  await handle.ready;
  for (let i = 0; i < 12; i += 1) {
    await target.fetch('/api/pay', { method: 'POST' });
  }
  assert.equal(handle.recentHits().length, 8);
  // The handle hands out copies, so a stray push cannot corrupt the rolling window.
  handle.recentHits().push({ path: '/tampered' });
  assert.equal(handle.recentHits()[0].path, '/api/pay');
});

test('XHR hits are recorded too, from the same evidence headers', async () => {
  const XHRClass = createFakeXhrClass(() => ({
    status: 200,
    body: '{"ok":1}',
    headers: { 'X-Mock-Result': 'HIT', 'X-Mock-Rule-Id': '31', 'X-Mock-Case': 'timeout' }
  }));
  const target = createFakeTarget({
    XHRClass,
    fetchImpl: async () => jsonResponse({
      enabled: true, paths: ['/api/pay/**'], patterns: [], interfaces: []
    }),
    timers: true,
    storage: true
  });
  const handle = installMockClient({ ...BASE_CONFIG, caseName: 'timeout' }, { target });
  await handle.ready;
  const xhr = new target.XMLHttpRequest();
  xhr.open('POST', '/api/pay');
  xhr.send('{}');
  await settle();
  assert.equal(handle.recentHits().length, 1);
  assert.deepEqual({
    path: handle.recentHits()[0].path,
    ruleId: handle.recentHits()[0].ruleId,
    mockCase: handle.recentHits()[0].mockCase,
    result: handle.recentHits()[0].result
  }, { path: '/api/pay', ruleId: '31', mockCase: 'timeout', result: 'HIT' });
  handle.uninstall();
});

/* ------------------------------------------------------------------ *
 * The floating panel
 * ------------------------------------------------------------------ */

function fakeHandle({ interfaces = PLATFORM_INTERFACES, selection = {} } = {}) {
  const calls = [];
  const handle = {
    calls,
    getStatus: () => ({
      enabled: true,
      projectCode: 'PAY',
      envCode: 'dev',
      blockedReason: null,
      lastError: null,
      caseSelection: selection
    }),
    getInterfaces: () => normalizeInterfaces(interfaces),
    recentHits: () => [
      {
        at: 'now', method: 'POST', path: '/api/pay', status: 200, result: 'HIT',
        ruleId: '12', mockCase: '', selectedCase: 'declined', matchMode: 'PRIORITY', traceId: 't1'
      }
    ],
    caseFor: () => selection.global || '',
    setCase: (...args) => calls.push(['setCase', ...args]),
    clearCases: () => calls.push(['clearCases']),
    setEnv: (env) => calls.push(['setEnv', env])
  };
  return handle;
}

test('the panel renders the catalogue and routes clicks to the SDK handle only', async () => {
  await withFakeDom(async (document) => {
    const handle = fakeHandle({ selection: { global: 'declined' } });
    const panel = mountPanel(handle, { config: { projectCode: 'PAY' } });
    const root = document.body.children[0];
    assert.equal(root.className, 'mock-panel-root');
    assert.equal(root.children.length, 2);
    const fab = root.children[1];
    assert.equal(fab.className, 'fab');
    assert.match(fab.textContent, /Mock 开/);
    assert.match(fab.textContent, /declined/);
    // Styles are injected once, into the head, and re-mounting reuses them.
    assert.match(document.head.children[0].textContent, /mock-panel-root/);
    assert.equal(handle.calls.length, 0);

    const flat = collect(root);
    const selects = selectNodes(root);
    // Order is the DOM order: the env row is rendered above the interface list.
    assert.equal(selects.length, 3);
    assert.equal(flat.filter((node) => node.className === 'item').length, 2);
    const payOptions = selects[1].children;
    assert.deepEqual(payOptions.map((option) => option.value), ['', 'timeout', 'declined', '']);
    assert.equal(payOptions[1].disabled, false);
    assert.match(payOptions[3].textContent, /默认兜底/);
    // A Case keyed on business fields is listed but explicitly not clickable.
    assert.equal(selects[2].children[1].disabled, true);
    assert.match(selects[2].children[1].textContent, /点不了/);
    // The current selection is preselected, so the panel never lies about state.
    assert.equal(selects[1].value, 'declined');
    // The hit row tells the truth: the platform answered with rule 12, not the Case we asked for.
    assert.equal(flat.some((node) => /你选了 declined（没生效）/.test(node.text)), true);

    selects[1].value = 'timeout';
    selects[1].dispatch('change');
    assert.deepEqual(handle.calls, [['setCase', 'POST /api/pay', 'timeout']]);

    selects[0].value = 'test';
    selects[0].dispatch('change');
    assert.deepEqual(handle.calls[1], ['setEnv', 'test']);

    const clear = walkNodes(root).find((node) => node.textContent === '清 Case');
    clear.dispatch('click');
    assert.deepEqual(handle.calls[2], ['clearCases']);

    panel.unmount();
    assert.equal(document.body.children.length, 0);
  });
});

test('a rule that reads the marker without naming a Case is described instead of offered', async () => {
  const markerOnly = [{
    method: 'POST',
    path: '/api/any',
    displayName: 'POST /api/any',
    cases: [
      {
        name: 'legacy-wild', ruleId: 51, priority: 5, enabled: true, fallback: false, switchable: false,
        statusCode: 200, delayMs: 0,
        conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'exists', value: '*' }]
      },
      {
        name: 'cond-exists', ruleId: 52, priority: 4, enabled: true, fallback: false, switchable: false,
        statusCode: 201, delayMs: 0,
        conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'exists', value: '' }]
      },
      {
        name: 'cond-contains', ruleId: 53, priority: 3, enabled: true, fallback: false, switchable: false,
        statusCode: 202, delayMs: 0,
        conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'contains', value: 'del' }]
      },
      {
        name: 'cond-equals-star', ruleId: 54, priority: 2, enabled: true, fallback: false, switchable: false,
        statusCode: 204, delayMs: 0,
        conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'equals', value: '*' }]
      },
      {
        name: 'cond-regex', ruleId: 55, priority: 1, enabled: true, fallback: false, switchable: false,
        statusCode: 200, delayMs: 0,
        conditions: [{ kind: 'header', field: 'X-Mock-Case', operator: 'regex', value: '^del' }]
      }
    ]
  }];
  await withFakeDom(async (document) => {
    const handle = fakeHandle({ interfaces: markerOnly });
    const panel = mountPanel(handle, { config: { projectCode: 'PAY' } });
    const root = document.body.children[0];
    const options = selectNodes(root)[1].children;
    // No row is clickable, and none is presented as the default answer.
    assert.deepEqual(options.map((option) => option.disabled), [false, true, true, true, true, true]);
    assert.equal(options.filter((option) => /默认兜底/.test(option.textContent)).length, 0);
    // The wildcard is named as what it is, not silently reduced to "按业务字段命中".
    assert.match(options[1].textContent, /legacy-wild（按 X-Mock-Case 任意值 命中，点不了）/);
    assert.match(options[2].textContent, /cond-exists（按 X-Mock-Case 只要头存在 命中，点不了）/);
    // The operator is spelled the way the hit path reads it: contains is not equals, and a stored "*"
    // reads as "任意值" whichever operator carried it.
    assert.match(options[3].textContent, /cond-contains（按 X-Mock-Case 包含 del 命中，点不了）/);
    assert.match(options[4].textContent, /cond-equals-star（按 X-Mock-Case 任意值 命中，点不了）/);
    assert.match(options[5].textContent, /cond-regex（按 X-Mock-Case 正则匹配 \^del 命中，点不了）/);
    const flat = collect(root);
    assert.equal(flat.some((node) => /它按 X-Mock-Case 任意值 命中，本身不是一个 Case · 回 200/.test(node.text)), true);
    assert.equal(flat.some((node) => /它按 X-Mock-Case 包含 del 命中，本身不是一个 Case · 回 202/.test(node.text)), true);
    assert.equal(handle.calls.length, 0);
    panel.unmount();
  });
});

/**
 * A legacy header rule answers a marker that merely contains its value, so the echoed Case name and the one
 * the developer picked differ without anything going wrong. The row has to read as the hit it is.
 */
test('a hit whose Case answered under a contains read is not reported as a failed switch', async () => {
  const handle = fakeHandle();
  handle.recentHits = () => [
    {
      at: 'c', method: 'POST', path: '/api/pay', status: 200, result: 'HIT', ruleId: '12',
      mockCase: 'declined', selectedCase: 'my-declined-2', matchMode: 'exact', traceId: 't3'
    },
    {
      at: 'b', method: 'POST', path: '/api/pay', status: 200, result: 'HIT', ruleId: '12',
      mockCase: 'Declined', selectedCase: 'declined', matchMode: 'exact', traceId: 't2'
    },
    {
      at: 'a', method: 'POST', path: '/api/pay', status: 200, result: 'HIT', ruleId: '12',
      mockCase: 'risk-hold', selectedCase: 'declined', matchMode: 'exact', traceId: 't1'
    }
  ];
  await withFakeDom(async (document) => {
    const panel = mountPanel(handle, { config: { projectCode: 'PAY' } });
    const hits = collect(document.body.children[0]).filter((node) => /HIT POST \/api\/pay → 200/.test(node.text));
    const text = hits.map((node) => node.text).join('\n');
    assert.equal(hits.length, 3);
    assert.match(text, /case declined · 你选的 my-declined-2 按包含命中/);
    // Same Case, only the casing differs: no need to explain anything.
    assert.match(text, /case Declined/);
    assert.equal(/case Declined[^\n]*按包含/.test(text), false);
    // Another Case answered: the picked one is not mentioned as if it had.
    assert.match(text, /case risk-hold/);
    assert.equal(/risk-hold[^\n]*你选/.test(text), false);
    panel.unmount();
  });
});

test('the SDK mounts the panel while intercepting and takes it away with interception', async () => {
  const { target } = platformTarget();
  const handle = installMockClient(BASE_CONFIG, { target });
  // Node has no document at all: mounting must be skipped, not attempted and failed.
  await settle();
  assert.equal(target.__mock.panel(), false);

  await withFakeDom(async (document) => {
    const dev = platformTarget();
    const devHandle = installMockClient(BASE_CONFIG, { target: dev.target });
    await devHandle.ready;
    await settle();
    assert.equal(dev.target.__mock.panel(), true);
    assert.equal(document.body.children.length, 1);
    assert.match(document.body.children[0].children[1].textContent, /Mock 开/);

    // Hiding is a per-tab preference, and uninstall cleans the DOM up entirely.
    assert.equal(dev.target.__mock.panel(false), false);
    assert.equal(document.body.children.length, 0);
    devHandle.uninstall();
    assert.equal(document.body.children.length, 0);
  });
});

test('a page that may not intercept also gets no mock dial', async () => {
  await withFakeDom(async (document) => {
    const { target } = platformTarget();
    target.location.href = 'https://pay.example.com/checkout';
    const handle = installMockClient(BASE_CONFIG, { target });
    await handle.ready;
    await settle();
    assert.equal(handle.getStatus().enabled, false);
    assert.match(handle.getStatus().blockedReason, /不是本机开发地址/);
    assert.equal(target.__mock.panel(), false);
    assert.equal(document.body.children.length, 0);

    // Production/stripped builds have no panel to mount and no handle to mount it with.
    const stripped = installStripped();
    assert.equal(stripped.getInterfaces().length, 0);
    assert.deepEqual(stripped.recentHits(), []);
    assert.equal(stripped.caseFor('/api/pay'), '');
    assert.equal(stripped.getStatus().caseSelection.source, 'none');
  });
});

test('a Case that breaks the connection says so before anyone clicks it', async () => {
  const interfaces = [{
    method: 'POST',
    path: '/api/pay/charge',
    displayName: 'POST /api/pay/charge',
    cases: [
      {
        name: 'cut', ruleId: 71, priority: 10, enabled: true, fallback: false, switchable: true,
        statusCode: 200, delayMs: 0, conditions: [], sequence: null, fault: 'reset'
      },
      {
        name: 'hang', ruleId: 72, priority: 9, enabled: true, fallback: false, switchable: true,
        statusCode: 200, delayMs: 0, conditions: [], sequence: null, fault: 'timeout'
      },
      {
        name: 'plain', ruleId: 73, priority: 8, enabled: true, fallback: true, switchable: false,
        statusCode: 200, delayMs: 0, conditions: [], sequence: null, fault: null
      }
    ]
  }];
  await withFakeDom(async (document) => {
    const handle = fakeHandle({ interfaces });
    const panel = mountPanel(handle, { config: { projectCode: 'PAY' } });
    const text = collect(document.body.children[0]).map((node) => node.text).join('\n');
    assert.match(text, /会断连/);
    assert.match(text, /会超时/);
    // 只有两个坏 Case 会被标记，「正常」的那个不该凭空长出告警。
    const faultChips = collect(document.body.children[0])
      .filter((node) => node.text === '会断连' || node.text === '会超时');
    assert.equal(faultChips.length, 2);
    panel.unmount();
  });
});

test('the panel sends the env marker itself and never writes business headers', async () => {
  const { target, calls } = platformTarget({
    business: () => ({ status: 200, body: '{}', headers: { 'X-Mock-Result': 'HIT' } })
  });
  const handle = installMockClient(BASE_CONFIG, { target });
  await handle.ready;
  // Clicking a Case in the panel is equivalent to the file: a header on the wire and nothing else.
  handle.setCase('POST /api/pay', 'timeout');
  await target.fetch('/api/pay', { method: 'POST', headers: { Cookie: 'session=1' } });
  const last = calls[calls.length - 1];
  assert.equal(last.headers.get(MOCK_CASE_HEADER), 'timeout');
  assert.equal(last.headers.get(MOCK_ENV_HEADER), 'dev');
  assert.equal(last.headers.get('cookie'), null);
  assert.equal(handle.recentHits()[0].result, 'HIT');
});

test('a weighted-random sequence is labelled as random rather than as an ordered counter', async () => {
  const interfaces = [{
    method: 'POST',
    path: '/api/pay/charge',
    displayName: 'POST /api/pay/charge',
    cases: [
      {
        name: 'flaky', ruleId: 61, priority: 10, enabled: true, fallback: false, switchable: true,
        statusCode: 200, delayMs: 0, conditions: [], sequence: { steps: 3, mode: 'random' }
      },
      {
        name: 'staged', ruleId: 62, priority: 9, enabled: true, fallback: false, switchable: true,
        statusCode: 200, delayMs: 0, conditions: [], sequence: { steps: 2, mode: 'loop' }
      }
    ]
  }];
  await withFakeDom(async (document) => {
    const handle = fakeHandle({ interfaces });
    const panel = mountPanel(handle, { config: { projectCode: 'PAY' } });
    const text = collect(document.body.children[0]).map((node) => node.text).join('\n');
    assert.match(text, /随机 3 步/);
    assert.match(text, /顺序 2·loop/);
    panel.unmount();
  });
});
