import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  mockPlatformPlugin,
  pathPatternToProxyContext,
  resolveProxyEntries
} from '../src/vite-plugin.js';

function matches(context, url) {
  return new RegExp(context).test(url);
}

test('pathPatternToProxyContext mirrors platform matching and keeps query support', () => {
  const exact = pathPatternToProxyContext('/api/pay/orders');
  assert.equal(matches(exact, '/api/pay/orders'), true);
  assert.equal(matches(exact, '/api/pay/orders?x=1'), true);
  assert.equal(matches(exact, '/api/pay/orders/1'), false);
  assert.equal(matches(exact, '/api/pay/orders2'), false);

  const single = pathPatternToProxyContext('/api/pay/*');
  assert.equal(matches(single, '/api/pay/orders'), true);
  assert.equal(matches(single, '/api/pay/orders?x=1'), true);
  assert.equal(matches(single, '/api/pay/orders/1'), false);

  const variable = pathPatternToProxyContext('/api/pay/orders/{id}');
  assert.equal(matches(variable, '/api/pay/orders/123'), true);
  assert.equal(matches(variable, '/api/pay/orders/123/items'), false);

  const deep = pathPatternToProxyContext('/api/pay/**');
  assert.equal(matches(deep, '/api/pay'), true);
  assert.equal(matches(deep, '/api/pay/orders'), true);
  assert.equal(matches(deep, '/api/pay/orders/123/items'), true);
  assert.equal(matches(deep, '/api/pay/orders?x=1'), true);
  assert.equal(matches(deep, '/api/payroll'), false);

  const excluded = pathPatternToProxyContext('/api/pay/**', ['/api/pay/health', '/api/pay/*/internal']);
  assert.equal(matches(excluded, '/api/pay/orders'), true);
  assert.equal(matches(excluded, '/api/pay/health'), false);
  assert.equal(matches(excluded, '/api/pay/health?x=1'), false);
  assert.equal(matches(excluded, '/api/pay/orders/internal'), false);
  assert.equal(matches(excluded, '/api/pay/orders/health'), true);
});

test('resolveProxyEntries orders support and specific proxies before broad ones', () => {
  const proxy = resolveProxyEntries({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/**', '/api/pay/**', '/api/pay/orders'],
    excludePaths: ['/api/pay/health']
  });
  const keys = Object.keys(proxy);
  assert.equal(keys[0], '^/api/mock-client/config(?:\\?.*)?$');
  assert.equal(keys[1], '^/mock(?:/|\\?|$)');
  const order = keys.slice(2);
  assert.equal(matches(order[0], '/api/pay/orders?x=1'), true);
  assert.equal(matches(order[0], '/api/pay/orders/1'), false);
  assert.equal(matches(order[1], '/api/pay/orders'), true);
  assert.equal(matches(order[1], '/api/pay/orders/123/items'), true);
  assert.equal(matches(order[1], '/api/pay/health?x=1'), false);
  assert.equal(matches(order[2], '/api/real/profile'), true);

  const support = proxy[keys[0]];
  assert.equal(support.target, 'http://127.0.0.1:8081');
  assert.equal(support.changeOrigin, true);
  assert.equal(support.rewrite, undefined);

  const rule = proxy[order[0]];
  assert.equal(rule.target, 'http://127.0.0.1:8081');
  assert.equal(rule.rewrite('/api/pay/orders?x=1&y=2'), '/mock/PAY/api/pay/orders?x=1&y=2');
  assert.equal(rule.headers['X-Mock-Env'], 'dev');
  assert.equal(rule.bypass, undefined);
  assert.equal(matches(order[1], '/api/pay/health?x=1'), false);
});

test('resolveProxyEntries respects platformBase, target override and disabled config', () => {
  const custom = resolveProxyEntries({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'test',
    platformBase: 'http://platform.test/',
    paths: ['/api/pay/orders']
  });
  assert.ok(Object.values(custom).every((entry) => entry.target === 'http://platform.test'));

  const configured = resolveProxyEntries({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'test',
    platformBase: 'http://platform.test/',
    paths: ['/api/pay/orders']
  }, { target: 'http://override.test' });
  assert.ok(Object.values(configured).every((entry) => entry.target === 'http://override.test'));

  assert.deepEqual(resolveProxyEntries({ enabled: false, projectCode: '', envCode: '' }), {});

  const explicitBase = resolveProxyEntries({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'test',
    platformBase: 'http://platform.test',
    paths: []
  });
  const configRule = explicitBase['^/api/mock-client/config(?:\\?.*)?$'];
  assert.equal(configRule.target, 'http://platform.test');
  assert.equal(Object.keys(explicitBase).length, 2);
});

test('mockPlatformPlugin prepends proxies before existing broad proxies and mutates config', () => {
  const plugin = mockPlatformPlugin({
    config: {
      enabled: true,
      projectCode: 'PAY',
      envCode: 'dev',
      platformBase: 'http://127.0.0.1:8081',
      paths: ['/api/pay/**', '/api/pay/orders']
    }
  });
  const userConfig = {
    root: '/tmp/project',
    server: {
      proxy: {
        '/api': 'http://real-backend:9000',
        '/auth': 'http://auth:9001'
      }
    }
  };
  const result = plugin.config(userConfig, { command: 'serve' });
  const merged = result.server.proxy;
  const keys = Object.keys(merged);
  assert.equal(keys[0], '^/api/mock-client/config(?:\\?.*)?$');
  assert.equal(keys[1], '^/mock(?:/|\\?|$)');
  assert.equal(keys[2], pathPatternToProxyContext('/api/pay/orders'));
  assert.equal(keys[3], pathPatternToProxyContext('/api/pay/**'));
  assert.equal(keys[4], '/api');
  assert.equal(keys[5], '/auth');
  assert.equal(merged['/api'], 'http://real-backend:9000');
  assert.equal(merged['/auth'], 'http://auth:9001');
  assert.deepEqual(keys, Object.keys(userConfig.server.proxy));
  assert.equal(plugin.name, 'mock-frontend-sdk');
  assert.equal(plugin.apply({ command: 'serve' }), true);
  assert.equal(plugin.apply({ command: 'build' }), true);
  assert.equal(result.define.__MOCK_FE_SDK_DEV__, 'true');
});

test('plugin proxies never capture Vite/HMR internal traffic', () => {
  const proxy = resolveProxyEntries({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/api/**', '/test/**']
  });
  const ruleKeys = Object.keys(proxy).slice(2);
  const api = pathPatternToProxyContext('/api/**');
  const test = pathPatternToProxyContext('/test/**');
  assert.ok(ruleKeys.includes(api) && ruleKeys.includes(test));
  assert.equal(matches(api, '/api/orders'), true);
  assert.equal(matches(api, '/api/orders?x=1'), true);
  assert.equal(matches(api, '/@vite/client'), false);
  assert.equal(matches(api, '/@fs/Users/evans/app/src/main.tsx'), false);
  assert.equal(matches(api, '/@id/__x00__react'), false);
  assert.equal(matches(api, '/@react-refresh'), false);
  assert.equal(matches(api, '/src/App.tsx'), false);
  assert.equal(matches(api, '/node_modules/vite/dist/client/env.mjs'), false);
  assert.equal(matches(api, '/__vite_ping'), false);
  assert.equal(matches(test, '/test/a'), true);
  assert.equal(matches(test, '/assets/logo.svg'), false);
  assert.equal(matches(test, '/favicon.ico'), false);
  assert.equal(matches(test, '/public/logo.png'), false);
});

test('plugin rejects root-level wildcards instead of proxying the dev server away', () => {
  assert.throws(() => resolveProxyEntries({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/**']
  }), /不支持根级通配/);
  assert.throws(() => mockPlatformPlugin({
    config: { enabled: true, projectCode: 'PAY', envCode: 'dev', paths: ['/'] }
  }).config({ root: '/tmp/project', server: {} }, { command: 'serve' }), /不支持根级通配/);
});

test('production build strips or guards the SDK by default', () => {
  const config = {
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://127.0.0.1:8081',
    paths: ['/api/pay/**']
  };

  const strip = mockPlatformPlugin({ config });
  const stripped = strip.config({ root: '/tmp/project' }, { command: 'build' });
  assert.equal(stripped.define.__MOCK_FE_SDK_DEV__, 'false');
  assert.equal(stripped.server, undefined);
  const alias = stripped.resolve.alias;
  assert.equal(alias[0].find.test('mock-frontend-sdk'), true);
  assert.equal(alias[1].find.test('mock-frontend-sdk/vite'), true);
  assert.match(alias[0].replacement, /no-op\.js$/);

  const guard = mockPlatformPlugin({ config, productionStrategy: 'guard' })
    .config({ root: '/tmp/project' }, { command: 'build' });
  assert.equal(guard.define.__MOCK_FE_SDK_DEV__, 'false');
  assert.equal(guard.resolve, undefined);

  const allow = mockPlatformPlugin({ config, productionStrategy: 'allow' })
    .config({ root: '/tmp/project' }, { command: 'build' });
  // `allow` keeps the SDK, but must not mark the build as a dev build: the runtime guard still
  // blocks a public host unless it is loopback or listed in allowedHosts.
  assert.equal(allow.define && allow.define.__MOCK_FE_SDK_DEV__, undefined);
  assert.equal(allow.resolve, undefined);

  // Even a disabled config keeps the build-time guard: an SDK import must never go live.
  const disabled = mockPlatformPlugin({ config: { enabled: false } })
    .config({ root: '/tmp/project' }, { command: 'build' });
  assert.equal(disabled.define.__MOCK_FE_SDK_DEV__, 'false');
  assert.equal(disabled.server, undefined);
});

test('the stripped SDK import is inert and keeps the dev call sites working', async () => {
  const stub = await import('../src/no-op.js');
  const handle = stub.installMockClient({ enabled: true, projectCode: 'PAY', envCode: 'dev' });
  assert.equal(handle.getStatus().enabled, false);
  assert.equal(handle.getStatus().stripped, true);
  assert.equal(handle.uninstall(), false);
  await handle.ready;
  await handle.refresh();
});

test('mockPlatformPlugin reads mock.config.json from root and supports disabled config', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-vite-'));
  try {
    writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: true,
      projectCode: 'PAY',
      envCode: 'dev',
      platformBase: 'http://platform.test',
      paths: ['/api/pay/orders'],
      excludePaths: ['/api/pay/orders/health']
    }));
    const plugin = mockPlatformPlugin();
    const result = plugin.config({ root: dir, server: { proxy: { '/api': 'http://real' } } });
    const proxy = result.server.proxy;
    const keys = Object.keys(proxy);
    assert.equal(keys[2], pathPatternToProxyContext('/api/pay/orders', ['/api/pay/orders/health']));
    const rule = proxy[keys[2]];
    assert.equal(rule.target, 'http://platform.test');
    assert.equal(rule.rewrite('/api/pay/orders?x=1'), '/mock/PAY/api/pay/orders?x=1');
    assert.equal(rule.headers['X-Mock-Env'], 'dev');
    assert.equal(matches(keys[2], '/api/pay/orders'), true);
    assert.equal(matches(keys[2], '/api/pay/orders?x=1'), true);
    assert.equal(matches(keys[2], '/api/pay/orders/health'), false);
    assert.equal(rule.bypass, undefined);

    writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: false,
      projectCode: 'PAY',
      envCode: 'dev'
    }));
    const disabledConfig = { root: dir, server: { proxy: { '/api': 'http://real' } } };
    assert.equal(plugin.config(disabledConfig), undefined);
    assert.deepEqual(disabledConfig.server.proxy, { '/api': 'http://real' });

    assert.throws(() => plugin.config({ root: path.join(dir, 'missing-root'), server: {} }),
      /无法读取配置文件/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('the virtual config module hands the browser the file the proxies were built from', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-virtual-'));
  try {
    writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: true,
      projectCode: 'PAY',
      envCode: 'dev',
      paths: ['/api/pay/orders']
    }));
    const plugin = mockPlatformPlugin({ root: dir });
    plugin.config({ root: dir, server: {} }, { command: 'serve' });
    const resolved = plugin.resolveId('virtual:mock-platform/config');
    assert.equal(resolved, '\0virtual:mock-platform/config');
    assert.equal(plugin.resolveId('./mock.config.json'), null);
    assert.equal(plugin.load('something-else'), undefined);
    const module = plugin.load(resolved);
    assert.match(module, /^export default /);
    const exported = JSON.parse(module.replace(/^export default /, '').replace(/;$/, ''));
    assert.equal(exported.projectCode, 'PAY');
    assert.equal(exported.envCode, 'dev');
    assert.deepEqual(exported.paths, ['/api/pay/orders']);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('a production build hands the virtual module a disabled object instead of the whitelist', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-virtual-build-'));
  try {
    writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: true,
      projectCode: 'PAY',
      envCode: 'dev',
      configToken: 'secret-token',
      paths: ['/api/pay/orders']
    }));
    const plugin = mockPlatformPlugin({ root: dir });
    plugin.config({ root: dir, server: {} }, { command: 'build' });
    const stripped = plugin.load(plugin.resolveId('virtual:mock-platform/config'));
    assert.equal(stripped, 'export default { enabled: false };');
    assert.doesNotMatch(stripped, /PAY|api\/pay\/orders|secret-token/);

    const allowed = mockPlatformPlugin({ root: dir, productionStrategy: 'allow' });
    allowed.config({ root: dir, server: {} }, { command: 'build' });
    assert.match(allowed.load(allowed.resolveId('virtual:mock-platform/config')), /"projectCode": "PAY"/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('proxy entries send the live env so an envCode edit needs no restart', async () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-liveenv-'));
  try {
    const write = (envCode) => writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: true, projectCode: 'PAY', envCode, paths: ['/api/pay/orders']
    }));
    write('dev');
    const plugin = mockPlatformPlugin({ root: dir });
    const proxy = plugin.config({ root: dir, server: {} }, { command: 'serve' }).server.proxy;
    const rule = Object.values(proxy).find((entry) => entry.rewrite);
    assert.equal(typeof rule.configure, 'function');

    const sent = [];
    rule.configure({ on: (event, handler) => { if (event === 'proxyReq') sent.push(handler); } });
    const headers = {};
    for (const handler of sent) {
      handler({ setHeader: (name, value) => { headers[name] = value; } });
    }
    assert.equal(headers['X-Mock-Env'], 'dev');

    // Simulate the file watcher firing after the developer switches environment.
    const events = new Map();
    const reloaded = [];
    const invalidated = [];
    plugin.configureServer({
      watcher: { on: (name, handler) => events.set(name, handler) },
      ws: { send: (message) => reloaded.push(message) },
      moduleGraph: { getModuleById: () => ({}), invalidateModule: (mod) => invalidated.push(mod) },
      config: { logger: { info() {}, warn() {} } }
    });
    write('stage');
    (events.get('change'))(path.join(dir, 'mock.config.json'));
    await new Promise((resolve) => setTimeout(resolve, 120));
    assert.equal(reloaded[0].type, 'full-reload');
    assert.equal(invalidated.length, 1);
    assert.equal(plugin.load(plugin.resolveId('virtual:mock-platform/config')).includes('stage'), true);
    const after = {};
    for (const handler of sent) {
      handler({ setHeader: (name, value) => { after[name] = value; } });
    }
    assert.equal(after['X-Mock-Env'], 'stage');

    // An invalid edit must not take the dev server down.
    writeFileSync(path.join(dir, 'mock.config.json'), '{ not json');
    const warns = [];
    plugin.configureServer({
      watcher: { on: (name, handler) => events.set(name, handler) },
      ws: { send: () => { throw new Error('should not reload'); } },
      moduleGraph: { getModuleById: () => ({}) },
      config: { logger: { info() {}, warn: (text) => warns.push(text) } }
    });
    (events.get('change'))(path.join(dir, 'mock.config.json'));
    await new Promise((resolve) => setTimeout(resolve, 120));
    assert.equal(warns.length, 1);
    assert.match(warns[0], /修改未生效/);
    assert.equal((events.get('change'))(path.join(dir, 'other.json')), undefined);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('proxyRulePaths:false leaves the business paths to the SDK and the real backend', () => {
  const config = {
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    platformBase: 'http://platform.test',
    paths: ['/api/pay/orders']
  };
  const full = resolveProxyEntries(config);
  const sdkRoute = resolveProxyEntries(config, { proxyRulePaths: false });
  assert.equal(Object.keys(sdkRoute).length, 2);
  assert.deepEqual(Object.keys(sdkRoute).sort(), [
    '^/api/mock-client/config(?:\\?.*)?$',
    '^/mock(?:/|\\?|$)'
  ].sort());
  assert.ok(Object.keys(full).length > Object.keys(sdkRoute).length);

  const plugin = mockPlatformPlugin({ config, proxyRulePaths: false });
  const logs = [];
  const out = plugin.config({ server: { proxy: { '/api': { target: 'http://real' } } } }, { command: 'serve' });
  plugin.configResolved({ command: 'serve', logger: { info: (line) => logs.push(line) } });
  assert.equal(Object.keys(out.server.proxy).length, 3);   // two support proxies + the user's /api
  assert.equal(out.define.__MOCK_FE_SDK_DEV__, 'true');
  assert.ok(logs.some((line) => line.includes('SDK 路线')), logs.join('\n'));

  const pluginRouteLogs = [];
  const strict = mockPlatformPlugin({ config });
  strict.config({ server: {} }, { command: 'serve' });
  strict.configResolved({ command: 'serve', logger: { info: (line) => pluginRouteLogs.push(line) } });
  assert.ok(pluginRouteLogs.some((line) => line.includes('插件路线')), pluginRouteLogs.join('\n'));
});
