import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  DEFAULT_CONFIG,
  DEFAULT_PLATFORM_BASE,
  buildConfigUrl,
  buildMockPath,
  findCatchAllPaths,
  isCatchAllPath,
  isRewritableOrigin,
  isSensitiveHeader,
  normalizeConfig,
  resolveDevPermission,
  validateConfig
} from '../src/config.js';
import { loadConfigFile } from '../src/config-file.js';

test('unsafe defaults: disabled, no localhost base, MISS fallback on, guards on', () => {
  const config = normalizeConfig({});
  assert.equal(config.enabled, false);
  assert.equal(config.platformBase, '');
  assert.equal(config.fallbackOn404, true);
  assert.equal(config.devGuards, true);
  assert.equal(config.forwardSensitiveHeaders, false);
  assert.deepEqual(config.allowedHosts, []);
  assert.deepEqual(config.allowedOrigins, []);
  assert.equal(DEFAULT_CONFIG.enabled, false);
  // The loopback address belongs to the dev plugin only, never to a shipped bundle default.
  assert.equal(DEFAULT_PLATFORM_BASE, 'http://127.0.0.1:8081');
});

test('isCatchAllPath rejects root-level wildcards and accepts real prefixes', () => {
  assert.equal(isCatchAllPath('/**'), true);
  assert.equal(isCatchAllPath('/*'), true);
  assert.equal(isCatchAllPath('/'), true);
  assert.equal(isCatchAllPath('{env}/**'), true);
  assert.equal(isCatchAllPath('/api/**'), false);
  assert.equal(isCatchAllPath('/api/pay/*'), false);
  assert.deepEqual(findCatchAllPaths(['/**', '/api/pay/**', '/']), ['/**', '/']);
});

test('normalizeConfig applies defaults and normalizes paths', () => {
  const config = normalizeConfig({
    enabled: true,
    projectCode: ' PAY ',
    envCode: ' dev ',
    paths: ['api/pay', '/api/pay', ' /api/coupon/** '],
    exclude: ['/api/pay/health'],
    platformBase: 'http://127.0.0.1:8081///',
    refreshIntervalMs: 5000.9
  });
  assert.equal(config.enabled, true);
  assert.equal(config.projectCode, 'PAY');
  assert.equal(config.envCode, 'dev');
  assert.deepEqual(config.paths, ['/api/pay', '/api/coupon/**']);
  assert.deepEqual(config.excludePaths, ['/api/pay/health']);
  assert.equal(config.platformBase, 'http://127.0.0.1:8081');
  assert.equal(config.refreshIntervalMs, 5000);
  assert.equal(config.fallbackOn404, true);
});

test('normalizeConfig reads the guard fields and normalizes origins', () => {
  const config = normalizeConfig({
    devGuards: false,
    allowedHosts: [' mock.dev.corp ', 'mock.dev.corp', ''],
    allowedOrigins: ['http://192.168.1.20:5173/', 'https://share.test'],
    forwardSensitiveHeaders: true,
    configToken: ' read-only-token ',
    waitForPlatform: false,
    readyTimeoutMs: 999999
  });
  assert.equal(config.devGuards, false);
  assert.deepEqual(config.allowedHosts, ['mock.dev.corp']);
  assert.deepEqual(config.allowedOrigins, ['http://192.168.1.20:5173', 'https://share.test']);
  assert.equal(config.forwardSensitiveHeaders, true);
  assert.equal(config.configToken, 'read-only-token');
  assert.equal(config.waitForPlatform, false);
  assert.equal(config.readyTimeoutMs, 10000, 'ready timeout is capped');
});

test('normalizeConfig preserves explicit disable, empty platformBase and zero refresh', () => {
  const config = normalizeConfig({
    enabled: false,
    platformBase: '',
    refreshIntervalMs: 0,
    fallbackOn404: true
  });
  assert.equal(config.enabled, false);
  assert.equal(config.platformBase, '');
  assert.equal(config.refreshIntervalMs, 0);
  assert.equal(config.fallbackOn404, true);
  validateConfig(config);
});

test('validateConfig requires projectCode and envCode only when enabled', () => {
  assert.throws(() => validateConfig({ enabled: true, projectCode: 'PAY', paths: ['/api/pay'] }),
    /projectCode 和 envCode/);
  assert.throws(() => validateConfig({ enabled: true, envCode: 'dev', paths: ['/api/pay'] }),
    /projectCode 和 envCode/);
  assert.doesNotThrow(() => validateConfig({ enabled: false }));
  assert.doesNotThrow(() => validateConfig({ enabled: false, paths: ['/**'] }),
    'a disabled config never gets validated for routing');
});

test('validateConfig refuses root-level wildcards and empty routing', () => {
  assert.throws(() => validateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: ['/**', '/api/pay/**']
  }), /不支持根级通配/);
  assert.throws(() => validateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: [],
    refreshIntervalMs: 0
  }), /要么填 paths/);
  assert.doesNotThrow(() => validateConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    paths: [],
    refreshIntervalMs: 30000
  }));
});

test('buildConfigUrl supports absolute and same-origin platformBase', () => {
  assert.equal(
    buildConfigUrl({
      projectCode: 'PAY',
      envCode: 'dev',
      platformBase: 'http://127.0.0.1:8081/'
    }),
    'http://127.0.0.1:8081/api/mock-client/config?projectCode=PAY&envCode=dev'
  );
  assert.equal(
    buildConfigUrl({
      projectCode: 'PAY',
      envCode: 'dev',
      platformBase: ''
    }),
    '/api/mock-client/config?projectCode=PAY&envCode=dev'
  );
});

test('buildMockPath keeps path and query', () => {
  assert.equal(buildMockPath('PAY', '/api/pay/orders', '?x=1&y=2'),
    '/mock/PAY/api/pay/orders?x=1&y=2');
  assert.equal(buildMockPath('PAY', 'api/pay', ''), '/mock/PAY/api/pay');
});

test('loadConfigFile reads mock.config.json relative to root', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-cfg-'));
  try {
    writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
      enabled: true,
      projectCode: 'PAY',
      envCode: 'dev',
      paths: ['/api/pay']
    }));
    const loaded = loadConfigFile('mock.config.json', dir);
    assert.equal(loaded.config.projectCode, 'PAY');
    assert.deepEqual(loaded.config.paths, ['/api/pay']);
    assert.equal(loaded.path, path.join(dir, 'mock.config.json'));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('loadConfigFile reports missing and invalid files clearly', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-cfg-'));
  try {
    assert.throws(() => loadConfigFile('missing.json', dir), /无法读取配置文件/);
    writeFileSync(path.join(dir, 'bad.json'), '{not-json');
    assert.throws(() => loadConfigFile('bad.json', dir), /不是合法 JSON/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('resolveDevPermission blocks a mistaken production build', () => {
  const config = normalizeConfig({ enabled: true, projectCode: 'PAY', envCode: 'dev' });
  const prod = resolveDevPermission(config, {
    devBuildFlag: false,
    location: { href: 'https://shop.example.com/checkout' }
  });
  assert.equal(prod.allowed, false);
  assert.match(prod.reason, /生产构建/);

  // The build-time flag wins over the host so an accidentally public host cannot re-enable it.
  const prodLoopback = resolveDevPermission(config, { devBuildFlag: false, location: null });
  assert.equal(prodLoopback.allowed, false);

  const devFlag = resolveDevPermission(config, {
    devBuildFlag: true,
    location: { href: 'https://team-share.example/pay' }
  });
  assert.equal(devFlag.allowed, true);
  assert.match(devFlag.reason, /__MOCK_FE_SDK_DEV__=true/);
});

test('resolveDevPermission allows loopback hosts and whitelisted hosts only', () => {
  const config = normalizeConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    allowedHosts: ['mock.corp.test']
  });
  const cases = [
    ['http://localhost:5199/pay', true],
    ['http://127.0.0.1:5199/pay', true],
    ['http://[::1]:5199/pay', true],
    ['http://dev.localhost:5199/pay', true],
    ['http://mock.corp.test:5173/pay', true],
    ['http://evil-mock.corp.test:5173/pay', false],
    ['http://sub.mock.corp.test:5173/pay', false],
    ['http://192.168.1.20:5173/pay', false],
    ['https://shop.example.com/pay', false]
  ];
  for (const [href, allowed] of cases) {
    const result = resolveDevPermission(config, { devBuildFlag: undefined, location: { href } });
    assert.equal(result.allowed, allowed, href);
    assert.equal(typeof result.reason, 'string');
    assert.ok(result.reason.length > 0, href);
  }
  const blocked = resolveDevPermission(config, {
    devBuildFlag: undefined,
    location: { href: 'http://192.168.1.20:5173/pay' }
  });
  assert.match(blocked.reason, /allowedHosts/);

  // No page origin at all (Node harness / worker) means the caller opted in deliberately.
  assert.equal(resolveDevPermission(config, { devBuildFlag: undefined }).allowed, true);

  const guardsOff = normalizeConfig({
    enabled: true,
    projectCode: 'PAY',
    envCode: 'dev',
    devGuards: false
  });
  assert.equal(resolveDevPermission(guardsOff, {
    devBuildFlag: false,
    location: { href: 'https://shop.example.com/pay' }
  }).allowed, true);
});

test('isRewritableOrigin keeps cross-origin traffic untouched unless whitelisted', () => {
  const config = normalizeConfig({ allowedOrigins: ['https://share.test'] });
  assert.equal(isRewritableOrigin(config, 'https://shop.test', 'https://shop.test'), true);
  assert.equal(isRewritableOrigin(config, 'https://shop.test', 'https://thirdparty.example'), false);
  assert.equal(isRewritableOrigin(config, 'https://shop.test', 'https://share.test'), true);
  assert.equal(isRewritableOrigin(config, 'https://shop.test', ''), false);
  assert.equal(isRewritableOrigin(config, 'https://shop.test', 'null'), false);
  assert.equal(isRewritableOrigin(config, '', 'https://anywhere.test'), true);
});

test('isSensitiveHeader covers credentials and ignores unrelated names', () => {
  assert.equal(isSensitiveHeader('Authorization'), true);
  assert.equal(isSensitiveHeader(' cookie '), true);
  assert.equal(isSensitiveHeader('X-Api-Key'), true);
  assert.equal(isSensitiveHeader('X-Mock-Env'), false);
  assert.equal(isSensitiveHeader('content-type'), false);
});
