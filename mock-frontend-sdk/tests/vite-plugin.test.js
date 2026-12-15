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
  const result = plugin.config(userConfig);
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
  assert.equal(plugin.apply, 'serve');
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
