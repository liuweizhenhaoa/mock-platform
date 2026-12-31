#!/usr/bin/env node
// 隔离门禁用的小型平台替身：只实现 /api/mock-client/config 与 /api/mock-client/sdk，
// 用于验证 npx 脚手架在线取路径、只读 token 透传、401 提示与 SDK 升级提示，不依赖真实后端。
// 用法：node sdk-platform-fixture.mjs --port-file <path> --latest 9.9.9 --minimum 1.0.0
import http from 'node:http';
import { writeFileSync } from 'node:fs';

function argOf(name, fallback) {
  const index = process.argv.indexOf(`--${name}`);
  return index >= 0 && process.argv[index + 1] !== undefined ? process.argv[index + 1] : fallback;
}

const portFile = argOf('port-file', '');
const latestVersion = argOf('latest', '1.2.0');
const minimumVersion = argOf('minimum', '1.0.0');
const requireToken = argOf('token', '');

if (!portFile) {
  console.error('usage: sdk-platform-fixture.mjs --port-file <path> [--latest x.y.z] [--minimum x.y.z] [--token t]');
  process.exit(2);
}

const sdkBody = {
  packageName: 'mock-frontend-sdk',
  latestVersion,
  minimumVersion,
  cliCommand: 'npx mock-frontend-sdk init --project <projectCode> --env <envCode>',
  installCommand: `npm i -D mock-frontend-sdk@${latestVersion}`,
  upgradeCommand: `npm i -D mock-frontend-sdk@${latestVersion}`,
  generatedFiles: ['mock.config.json', 'mock.vite.config.mjs', 'mock.proxy.mjs', 'mock.next.config.mjs', 'mock.webpack.proxy.cjs'],
  features: [
    { version: latestVersion, title: 'npx 一键接入脚手架 + 框架代理模板', detail: 'init 生成配置与代理模板，check 校验并提示升级' }
  ]
};

function send(response, status, payload) {
  response.writeHead(status, { 'Content-Type': 'application/json;charset=UTF-8', 'Cache-Control': 'no-store' });
  response.end(JSON.stringify(payload));
}

const server = http.createServer((request, response) => {
  const url = new URL(request.url, 'http://127.0.0.1');
  if (url.pathname === '/api/mock-client/sdk') {
    send(response, 200, sdkBody);
    return;
  }
  if (url.pathname !== '/api/mock-client/config') {
    send(response, 404, { code: 'NOT_FOUND', message: 'not found' });
    return;
  }
  const envCode = url.searchParams.get('envCode') || '';
  const projectCode = url.searchParams.get('projectCode') || '';
  if (requireToken && request.headers['x-mock-client-token'] !== requireToken) {
    send(response, 401, {
      code: 'MOCK_CLIENT_TOKEN_INVALID',
      message: '前端配置接口的只读 token 缺失或不匹配',
      hint: '在 mock.config.json 填 configToken（Vite 插件会在服务端代理时带上 X-Mock-Client-Token）'
    });
    return;
  }
  if (envCode === 'locked') {
    send(response, 401, {
      code: 'MOCK_CLIENT_TOKEN_INVALID',
      message: '前端配置接口的只读 token 缺失或不匹配',
      hint: '在 mock.config.json 填 configToken'
    });
    return;
  }
  if (envCode === 'prod') {
    send(response, 200, { enabled: false, projectCode, envCode, message: '该环境标记为生产环境，平台不会下发 mock 路径' });
    return;
  }
  if (projectCode !== 'PAY') {
    send(response, 200, { enabled: false, projectCode, envCode, message: '项目或环境不存在：请核对 projectCode 与 envCode（两者任一不存在都是这个答案）' });
    return;
  }
  send(response, 200, {
    enabled: true,
    projectCode: 'PAY',
    envCode,
    paths: ['/api/pay', '/api/refund'],
    patterns: ['/api/order/*', '/**'],
    interfaces: []
  });
});

server.listen(0, '127.0.0.1', () => {
  const address = server.address();
  writeFileSync(portFile, String(address.port), 'utf8');
});

const shutdown = () => server.close(() => process.exit(0));
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
