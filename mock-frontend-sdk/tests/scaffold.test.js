import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync, existsSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn, spawnSync } from 'node:child_process';
import {
  buildScaffoldConfig,
  mergePlatformPaths,
  nextSteps,
  parsePathsOption,
  scaffoldFiles
} from '../src/scaffold.js';
import { classifySdkVersion, compareSemver, parseSemver } from '../src/sdk-version.js';
import { SDK_VERSION } from '../src/version.js';

const CLI = fileURLToPath(new URL('../bin/cli.mjs', import.meta.url));
const PACKAGE_VERSION = JSON.parse(
  readFileSync(fileURLToPath(new URL('../package.json', import.meta.url)), 'utf8')
).version;

function tempDir(t) {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'mock-sdk-scaffold-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  return dir;
}

function runCli(args, options = {}) {
  const result = spawnSync(process.execPath, [CLI, ...args], {
    encoding: 'utf8',
    timeout: 15000,
    ...options
  });
  return { status: result.status, stdout: result.stdout || '', stderr: result.stderr || '' };
}

function runCliAsync(args, options = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [CLI, ...args], { ...options });
    let stdout = '';
    let stderr = '';
    const timer = setTimeout(() => {
      child.kill('SIGKILL');
      reject(new Error(`cli timeout: ${args.join(' ')}`));
    }, 15000);
    child.stdout.on('data', (chunk) => { stdout += chunk; });
    child.stderr.on('data', (chunk) => { stderr += chunk; });
    child.on('error', (error) => { clearTimeout(timer); reject(error); });
    child.on('close', (code) => { clearTimeout(timer); resolve({ status: code, stdout, stderr }); });
  });
}

async function startPlatform(t, handler) {
  const server = http.createServer(handler);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return `http://127.0.0.1:${server.address().port}`;
}

test('version constants stay in sync', () => {
  assert.equal(SDK_VERSION, PACKAGE_VERSION);
  assert.equal(parseSemver('v1.2.3')?.minor, 2);
  assert.equal(parseSemver('latest'), null);
  assert.equal(compareSemver('1.2.0', '1.10.0'), -1);
  assert.equal(compareSemver('1.2.0', '1.2.0'), 0);
  assert.equal(compareSemver('2.0.0', '1.9.9'), 1);
  assert.equal(compareSemver('bad', '1.0.0'), null);
});

test('classifySdkVersion covers up-to-date, outdated, unsupported, missing and unknown', () => {
  const release = { latestVersion: '1.2.0', minimumVersion: '1.1.0' };
  const upToDate = classifySdkVersion('1.2.0', release);
  assert.equal(upToDate.status, 'up-to-date');
  assert.match(upToDate.message, /已是平台最新版本/);

  const outdated = classifySdkVersion('1.1.0', release);
  assert.equal(outdated.status, 'outdated');
  assert.equal(outdated.upgradeCommand, 'npm i -D mock-frontend-sdk@1.2.0');
  assert.match(outdated.message, /当前 SDK 1\.1\.0，平台最新 1\.2\.0/);

  const unsupported = classifySdkVersion('1.0.9', release);
  assert.equal(unsupported.status, 'unsupported');
  assert.match(unsupported.message, /低于平台最低支持版本 1\.1\.0/);

  const missing = classifySdkVersion('', release);
  assert.equal(missing.status, 'missing');
  assert.match(missing.message, /未检测到已安装的 mock-frontend-sdk/);

  const unknown = classifySdkVersion('1.2.0', {});
  assert.equal(unknown.status, 'unknown');
  assert.match(unknown.message, /跳过升级检查/);
});

test('mergePlatformPaths keeps concrete paths, dedupes and rejects root catch-alls', () => {
  const merged = mergePlatformPaths({
    paths: ['/api/pay', 'api/refund', '/api/pay'],
    patterns: ['/api/order/*', '/**', '/*']
  });
  assert.deepEqual(merged.paths, ['/api/pay', '/api/refund', '/api/order/*']);
  assert.deepEqual(merged.rejected, ['/**', '/*']);
  assert.deepEqual(parsePathsOption('/api/a, api/b ,'), ['/api/a', '/api/b']);
});

test('buildScaffoldConfig produces the console field order and safe defaults', () => {
  const config = buildScaffoldConfig({
    projectCode: ' PAY ',
    envCode: ' dev ',
    paths: ['/api/pay/**'],
    configToken: ' secret '
  });
  assert.deepEqual(Object.keys(config), [
    'enabled', 'projectCode', 'envCode', 'caseName', 'platformBase', 'paths', 'excludePaths',
    'refreshIntervalMs', 'fallbackOn404', 'devGuards', 'waitForPlatform', 'readyTimeoutMs',
    'configToken'
  ]);
  assert.equal(config.projectCode, 'PAY');
  assert.equal(config.envCode, 'dev');
  assert.equal(config.platformBase, '');
  assert.equal(config.configToken, 'secret');
  assert.match(JSON.stringify(config), /"enabled":true/);
  const noToken = buildScaffoldConfig({ projectCode: 'A', envCode: 'dev' });
  assert.equal(Object.prototype.hasOwnProperty.call(noToken, 'configToken'), false);
});

test('scaffoldFiles emits the framework proxy template per framework', () => {
  const config = buildScaffoldConfig({ projectCode: 'PAY', envCode: 'dev', paths: ['/api/pay'] });
  const viteSdk = scaffoldFiles({ framework: 'vite', route: 'sdk', platformBase: 'http://127.0.0.1:9001', config });
  assert.deepEqual(viteSdk.map((file) => file.name), ['mock.config.json', 'mock.vite.config.mjs']);
  assert.match(viteSdk[1].content, /proxyRulePaths: false/);
  assert.match(viteSdk[1].content, /127\.0\.0\.1:9001/);

  const vitePlugin = scaffoldFiles({ framework: 'vite', route: 'plugin', config });
  assert.doesNotMatch(vitePlugin[1].content, /proxyRulePaths: false/);
  assert.match(vitePlugin[1].content, /mockPlatformPlugin\(\)/);

  const next = scaffoldFiles({ framework: 'next', config });
  assert.deepEqual(next.map((file) => file.name), ['mock.config.json', 'mock.proxy.mjs', 'mock.next.config.mjs']);
  assert.match(next[1].content, /export function mockNextRewrites/);
  assert.match(next[1].content, /\/mock\/:path\*/);
  assert.match(next[2].content, /mockNextRewrites\(\)/);

  const webpack = scaffoldFiles({ framework: 'webpack', config });
  assert.deepEqual(webpack.map((file) => file.name), ['mock.config.json', 'mock.webpack.proxy.cjs']);
  assert.match(webpack[1].content, /module\.exports = function mockProxy/);
  assert.match(webpack[1].content, /'\/api\/mock-client'/);

  const steps = nextSteps({ framework: 'next' });
  assert.ok(steps.some((step) => step.includes('next.config.mjs')));
  assert.ok(steps.some((step) => step.includes('installMockClient')));
});

test('CLI init offline generates files, is idempotent and respects skip/force', (t) => {
  const dir = tempDir(t);
  const first = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--offline', '--paths', '/api/pay/**,/api/refund']);
  assert.equal(first.status, 0, first.stderr);
  assert.match(first.stdout, /已生成/);
  const configText = readFileSync(path.join(dir, 'mock.config.json'), 'utf8');
  const config = JSON.parse(configText);
  assert.equal(config.projectCode, 'PAY');
  assert.equal(config.envCode, 'dev');
  assert.deepEqual(config.paths, ['/api/pay/**', '/api/refund']);
  assert.ok(existsSync(path.join(dir, 'mock.vite.config.mjs')));

  const again = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--offline', '--paths', '/api/pay/**,/api/refund']);
  assert.equal(again.status, 0, again.stderr);
  assert.match(again.stdout, /已是最新/);

  // 手改过的文件默认不覆盖，加 --force 才覆盖
  writeFileSync(path.join(dir, 'mock.vite.config.mjs'), '// custom\n');
  const skipped = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--offline', '--paths', '/api/pay/**,/api/refund', '--json']);
  assert.equal(skipped.status, 0, skipped.stderr);
  const payload = JSON.parse(skipped.stdout);
  assert.equal(payload.files.find((file) => file.name === 'mock.vite.config.mjs').action, 'skipped');
  assert.equal(readFileSync(path.join(dir, 'mock.vite.config.mjs'), 'utf8'), '// custom\n');

  const forced = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--offline', '--paths', '/api/pay/**,/api/refund', '--force', '--json']);
  assert.equal(forced.status, 0, forced.stderr);
  const forcedPayload = JSON.parse(forced.stdout);
  assert.equal(forcedPayload.files.find((file) => file.name === 'mock.vite.config.mjs').action, 'overwritten');
  assert.match(readFileSync(path.join(dir, 'mock.vite.config.mjs'), 'utf8'), /mockPlatformPlugin/);
});

test('CLI init validates arguments and falls back when the platform is unreachable', (t) => {
  const dir = tempDir(t);
  const missingProject = runCli(['init', dir, '--env', 'dev', '--offline']);
  assert.equal(missingProject.status, 2);
  assert.match(missingProject.stderr, /--project/);

  const badFramework = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--framework', 'angular', '--offline']);
  assert.equal(badFramework.status, 2);
  assert.match(badFramework.stderr, /不支持的 --framework/);

  const badRoute = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--route', 'weird', '--offline']);
  assert.equal(badRoute.status, 2);
  assert.match(badRoute.stderr, /不支持的 --route/);

  const unreachable = runCli([
    'init', dir, '--project', 'PAY', '--env', 'dev', '--platform', 'http://127.0.0.1:1', '--json'
  ]);
  assert.equal(unreachable.status, 0, unreachable.stderr);
  const payload = JSON.parse(unreachable.stdout);
  assert.equal(payload.pathsSource, 'default');
  assert.deepEqual(payload.paths, ['/api/**']);
  assert.ok(payload.warnings.some((warning) => warning.includes('回退到本地路径')));

  const catchAll = runCli([
    'init', dir, '--project', 'PAY', '--env', 'dev', '--offline', '--paths', '/**', '--force', '--json'
  ]);
  const catchAllPayload = JSON.parse(catchAll.stdout);
  assert.deepEqual(catchAllPayload.paths, []);
  assert.ok(catchAllPayload.warnings.some((warning) => warning.includes('根级通配')));
});

test('CLI init uses platform paths, writes the token and prints an upgrade hint', async (t) => {
  const dir = tempDir(t);
  const seen = [];
  const base = await startPlatform(t, (request, response) => {
    seen.push({ url: request.url, token: request.headers['x-mock-client-token'] || '' });
    response.setHeader('Content-Type', 'application/json;charset=UTF-8');
    if (request.url.startsWith('/api/mock-client/config')) {
      response.end(JSON.stringify({
        enabled: true,
        projectCode: 'PAY',
        envCode: 'dev',
        paths: ['/api/pay', '/api/refund'],
        patterns: ['/api/order/*', '/**']
      }));
      return;
    }
    if (request.url === '/api/mock-client/sdk') {
      response.end(JSON.stringify({
        packageName: 'mock-frontend-sdk',
        latestVersion: '9.9.9',
        minimumVersion: '1.0.0'
      }));
      return;
    }
    response.statusCode = 404;
    response.end('{}');
  });

  const result = await runCliAsync([
    'init', dir, '--project', 'PAY', '--env', 'dev', '--platform', base, '--token', 'read-only-token', '--json'
  ]);
  assert.equal(result.status, 0, result.stderr);
  const payload = JSON.parse(result.stdout);
  assert.equal(payload.pathsSource, 'platform');
  assert.deepEqual(payload.paths, ['/api/pay', '/api/refund', '/api/order/*']);
  assert.equal(payload.sdk.status, 'outdated');
  assert.equal(payload.sdk.latestVersion, '9.9.9');
  const config = JSON.parse(readFileSync(path.join(dir, 'mock.config.json'), 'utf8'));
  assert.equal(config.configToken, 'read-only-token');
  assert.ok(seen.some((entry) => entry.url.startsWith('/api/mock-client/config') && entry.token === 'read-only-token'));

  const human = await runCliAsync([
    'init', dir, '--project', 'PAY', '--env', 'dev', '--platform', base, '--token', 'read-only-token', '--force'
  ]);
  assert.equal(human.status, 0, human.stderr);
  assert.match(human.stdout, /\[升级提示\] 当前 SDK 1\.2\.0，平台最新 9\.9\.9/);
});

test('CLI init surfaces platform auth failures and enabled=false answers', async (t) => {
  const dir = tempDir(t);
  const base = await startPlatform(t, (request, response) => {
    response.setHeader('Content-Type', 'application/json;charset=UTF-8');
    if (request.url.includes('envCode=locked')) {
      response.statusCode = 401;
      response.end(JSON.stringify({
        code: 'MOCK_CLIENT_TOKEN_INVALID',
        message: '前端配置接口的只读 token 缺失或不匹配',
        hint: '在 mock.config.json 填 configToken'
      }));
      return;
    }
    if (request.url === '/api/mock-client/sdk') {
      response.end(JSON.stringify({ latestVersion: '1.2.0', minimumVersion: '1.0.0' }));
      return;
    }
    response.end(JSON.stringify({ enabled: false, projectCode: 'PAY', envCode: 'prod', message: '该环境标记为生产环境' }));
  });

  const denied = await runCliAsync(['init', dir, '--project', 'PAY', '--env', 'locked', '--platform', base]);
  assert.equal(denied.status, 2);
  assert.match(denied.stderr, /HTTP 401 MOCK_CLIENT_TOKEN_INVALID/);
  assert.match(denied.stderr, /configToken/);

  const disabled = await runCliAsync(['init', dir, '--project', 'PAY', '--env', 'prod', '--platform', base, '--json']);
  assert.equal(disabled.status, 0, disabled.stderr);
  const payload = JSON.parse(disabled.stdout);
  assert.ok(payload.warnings.some((warning) => warning.includes('enabled=false')));
  assert.equal(payload.pathsSource, 'default');
});

test('CLI init supports next and webpack templates', (t) => {
  const nextDir = tempDir(t);
  const next = runCli(['init', nextDir, '--project', 'PAY', '--env', 'dev', '--offline', '--framework', 'next']);
  assert.equal(next.status, 0, next.stderr);
  assert.ok(existsSync(path.join(nextDir, 'mock.proxy.mjs')));
  assert.ok(existsSync(path.join(nextDir, 'mock.next.config.mjs')));

  const webpackDir = tempDir(t);
  const webpack = runCli(['init', webpackDir, '--project', 'PAY', '--env', 'dev', '--offline', '--framework', 'webpack', '--route', 'plugin']);
  assert.equal(webpack.status, 0, webpack.stderr);
  assert.ok(existsSync(path.join(webpackDir, 'mock.webpack.proxy.cjs')));
  assert.match(webpack.stdout, /--route plugin 只对 vite 生效/);
});

test('CLI check validates config, detects installed SDK and honours --strict', async (t) => {
  const dir = tempDir(t);
  let latestVersion = '1.2.0';
  let minimumVersion = '1.0.0';
  const base = await startPlatform(t, (request, response) => {
    response.setHeader('Content-Type', 'application/json;charset=UTF-8');
    response.end(JSON.stringify({ packageName: 'mock-frontend-sdk', latestVersion, minimumVersion }));
  });

  const missing = await runCliAsync(['check', dir, '--platform', base]);
  assert.equal(missing.status, 1);
  assert.match(missing.stderr, /未找到 .*mock\.config\.json/);

  const init = runCli(['init', dir, '--project', 'PAY', '--env', 'dev', '--offline', '--paths', '/api/pay/**']);
  assert.equal(init.status, 0, init.stderr);

  // 没有 node_modules 且未传 --sdk-version → missing，不属于需要 --strict 拦截的过期
  const noInstall = await runCliAsync(['check', dir, '--platform', base, '--json']);
  assert.equal(noInstall.status, 0, noInstall.stderr);
  const noInstallPayload = JSON.parse(noInstall.stdout);
  assert.equal(noInstallPayload.sdk.status, 'missing');
  assert.equal(noInstallPayload.sdk.upgradeCommand, 'npm i -D mock-frontend-sdk@1.2.0');

  // 1.1.0 < 1.2.0 → outdated，普通模式退出 0，--strict 退出 1
  const outdated = await runCliAsync(['check', dir, '--platform', base, '--sdk-version', '1.1.0', '--json']);
  assert.equal(outdated.status, 0, outdated.stderr);
  const outdatedPayload = JSON.parse(outdated.stdout);
  assert.equal(outdatedPayload.sdk.status, 'outdated');
  assert.equal(outdatedPayload.sdk.upgradeCommand, 'npm i -D mock-frontend-sdk@1.2.0');
  const strict = await runCliAsync(['check', dir, '--platform', base, '--sdk-version', '1.1.0', '--strict']);
  assert.equal(strict.status, 1);
  assert.match(strict.stderr, /\[升级提示\]/);

  // 低于 minimumVersion → unsupported 且 --strict 拦截
  minimumVersion = '1.2.0';
  latestVersion = '1.2.0';
  const unsupported = await runCliAsync(['check', dir, '--platform', base, '--sdk-version', '1.1.0', '--strict']);
  assert.equal(unsupported.status, 1);
  assert.match(unsupported.stdout, /低于平台最低支持版本 1\.2\.0/);

  // 安装到 node_modules 的版本会被自动读取
  mkdirSync(path.join(dir, 'node_modules', 'mock-frontend-sdk'), { recursive: true });
  writeFileSync(path.join(dir, 'node_modules', 'mock-frontend-sdk', 'package.json'), JSON.stringify({ version: '1.2.0' }));
  const installed = await runCliAsync(['check', dir, '--platform', base, '--json']);
  assert.equal(installed.status, 0, installed.stderr);
  const installedPayload = JSON.parse(installed.stdout);
  assert.equal(installedPayload.installedSdkVersion, '1.2.0');
  assert.equal(installedPayload.sdk.status, 'up-to-date');

  // package.json 无 "type": "module" → 提示改名 vite.config.mjs
  writeFileSync(path.join(dir, 'package.json'), JSON.stringify({ name: 'demo', version: '1.0.0' }));
  const cjs = await runCliAsync(['check', dir, '--platform', base, '--json']);
  const cjsPayload = JSON.parse(cjs.stdout);
  assert.ok(cjsPayload.warnings.some((warning) => warning.includes('vite.config.mjs')));

  // 平台不可达时 check 不误报已是最新
  const offline = await runCliAsync(['check', dir, '--platform', 'http://127.0.0.1:1', '--json']);
  assert.equal(offline.status, 0, offline.stderr);
  const offlinePayload = JSON.parse(offline.stdout);
  assert.equal(offlinePayload.sdk.status, 'unknown');
  assert.match(offlinePayload.sdk.message, /未检查升级/);
});

test('CLI check rejects invalid configs with exit code 1', (t) => {
  const dir = tempDir(t);
  writeFileSync(path.join(dir, 'mock.config.json'), '{ not json');
  const invalidJson = runCli(['check', dir, '--offline']);
  assert.equal(invalidJson.status, 1);
  assert.match(invalidJson.stderr, /不是合法 JSON/);

  writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
    enabled: true, projectCode: 'PAY', envCode: 'dev', paths: ['/**']
  }));
  const catchAll = runCli(['check', dir, '--offline']);
  assert.equal(catchAll.status, 1);
  assert.match(catchAll.stderr, /根级通配/);

  writeFileSync(path.join(dir, 'mock.config.json'), JSON.stringify({
    enabled: true, projectCode: '', envCode: 'dev', paths: ['/api/**']
  }));
  const missingCode = runCli(['check', dir, '--offline']);
  assert.equal(missingCode.status, 1);
  assert.match(missingCode.stderr, /projectCode 和 envCode/);

  const help = runCli(['--help']);
  assert.equal(help.status, 0);
  assert.match(help.stdout, /npx mock-frontend-sdk init/);
  const version = runCli(['--version']);
  assert.equal(version.stdout.trim(), `mock-frontend-sdk ${SDK_VERSION}`);
});
