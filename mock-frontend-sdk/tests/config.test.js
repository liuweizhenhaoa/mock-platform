import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  buildConfigUrl,
  buildMockPath,
  normalizeConfig,
  validateConfig
} from '../src/config.js';
import { loadConfigFile } from '../src/config-file.js';

test('normalizeConfig applies defaults and normalizes paths', () => {
  const config = normalizeConfig({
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
  assert.equal(config.fallbackOn404, false);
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
  assert.throws(() => validateConfig({ enabled: true, projectCode: 'PAY' }),
    /projectCode 和 envCode/);
  assert.throws(() => validateConfig({ enabled: true, envCode: 'dev' }),
    /projectCode 和 envCode/);
  assert.doesNotThrow(() => validateConfig({ enabled: false }));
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
