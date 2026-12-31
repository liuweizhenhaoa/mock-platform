/**
 * npx 一键接入脚手架的核心生成逻辑（纯函数，无网络、无文件写入）。
 *
 * 生成物只做两件事：一份 mock.config.json + 一份对应框架的代理模板。
 * 字段顺序与默认值必须与前端接入页（frontend/src/utils/frontendOnboard.js）一致；
 * 统一测试 mock-frontend-sdk/tests/scaffold.test.js 与 scripts/verify-sdk-scaffold.sh 校验。
 */
import { DEFAULT_PLATFORM_BASE, isCatchAllPath } from './config.js';

export const SCAFFOLD_FRAMEWORKS = Object.freeze(['vite', 'next', 'webpack']);
export const SCAFFOLD_ROUTES = Object.freeze(['sdk', 'plugin']);
export const DEFAULT_FALLBACK_PATHS = Object.freeze(['/api/**']);

export const TEMPLATE_FILES = Object.freeze({
  vite: 'mock.vite.config.mjs',
  next: 'mock.next.config.mjs',
  webpack: 'mock.webpack.proxy.cjs'
});

function clean(value) {
  return typeof value === 'string' ? value.trim() : '';
}

export function normalizeFramework(value) {
  const text = clean(value).toLowerCase();
  return SCAFFOLD_FRAMEWORKS.includes(text) ? text : '';
}

export function normalizeRoute(value) {
  const text = clean(value).toLowerCase();
  return SCAFFOLD_ROUTES.includes(text) ? text : '';
}

function normalizePathEntry(entry) {
  const text = clean(entry);
  if (!text) {
    return '';
  }
  return text.startsWith('/') ? text : `/${text}`;
}

/**
 * 平台 /api/mock-client/config 的 paths + patterns 合并成一份本地兜底白名单；
 * 根级通配（/**、/*、/{var}/**）会被剔除并记录，避免拦截开发服务器自身请求。
 */
export function mergePlatformPaths(answer = {}) {
  const seen = new Set();
  const paths = [];
  const rejected = [];
  for (const raw of [...(answer?.paths || []), ...(answer?.patterns || [])]) {
    const path = normalizePathEntry(raw);
    if (!path) {
      continue;
    }
    if (isCatchAllPath(path)) {
      if (!rejected.includes(path)) {
        rejected.push(path);
      }
    } else if (!seen.has(path)) {
      seen.add(path);
      paths.push(path);
    }
  }
  return { paths, rejected };
}

export function parsePathsOption(value) {
  if (Array.isArray(value)) {
    return value.map((entry) => normalizePathEntry(entry)).filter(Boolean);
  }
  const text = clean(value);
  if (!text) {
    return [];
  }
  return text.split(',').map((entry) => normalizePathEntry(entry)).filter(Boolean);
}

/**
 * 生成 mock.config.json 对象。字段顺序与前端接入页一致，默认值全取安全一侧。
 * platformBase 留空表示同源（模板里由 dev server 代理），需要直连时再显式填写。
 */
export function buildScaffoldConfig({
  projectCode,
  envCode,
  platformBase = '',
  paths = [],
  configToken = '',
  refreshIntervalMs = 30000,
  readyTimeoutMs = 1500
} = {}) {
  const config = {
    enabled: true,
    projectCode: clean(projectCode),
    envCode: clean(envCode),
    caseName: '',
    platformBase: clean(platformBase),
    paths: Array.isArray(paths) ? paths.map((entry) => normalizePathEntry(entry)).filter(Boolean) : [],
    excludePaths: [],
    refreshIntervalMs,
    fallbackOn404: true,
    devGuards: true,
    waitForPlatform: true,
    readyTimeoutMs
  };
  const token = clean(configToken);
  if (token) {
    config.configToken = token;
  }
  return config;
}

function trimBase(platformBase) {
  return clean(platformBase || DEFAULT_PLATFORM_BASE).replace(/\/+$/, '') || DEFAULT_PLATFORM_BASE;
}

export function viteTemplate({ route = 'sdk', platformBase = DEFAULT_PLATFORM_BASE } = {}) {
  const sdkRoute = route !== 'plugin';
  const pluginLine = sdkRoute
    ? '    // SDK 路线：插件只代理 /mock 与 /api/mock-client/config，业务路径由 SDK 按平台答案改写\n    mockPlatformPlugin({ proxyRulePaths: false })'
    : '    // 插件路线：按 mock.config.json 的 paths 建 dev 代理，业务代码一行都不用改\n    mockPlatformPlugin()';
  return `// 由 mock-frontend-sdk 脚手架生成 —— 可把 plugins 合并进 vite.config.js，或直接：vite --config mock.vite.config.mjs
// 平台地址（插件代理目标）：${trimBase(platformBase)}
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';

export default defineConfig({
  plugins: [
${pluginLine}
  ],
  server: {
    // 未被 mock 命中的请求继续打到真实后端（按项目实际地址修改端口）
    proxy: { '/api': { target: 'http://127.0.0.1:8080', changeOrigin: true } }
  }
});
`;
}

export function nextProxyModule({ platformBase = DEFAULT_PLATFORM_BASE } = {}) {
  return `// 由 mock-frontend-sdk 脚手架生成：Next.js 只需代理 /mock 与 /api/mock-client，业务路径由 SDK 在浏览器改写。
export const MOCK_PLATFORM_BASE = '${trimBase(platformBase)}';

export function mockNextRewrites(base = MOCK_PLATFORM_BASE) {
  const target = String(base).replace(/\\/+$/, '');
  return [
    { source: '/mock/:path*', destination: \`\${target}/mock/:path*\` },
    { source: '/api/mock-client/:path*', destination: \`\${target}/api/mock-client/:path*\` }
  ];
}
`;
}

export function nextTemplate() {
  return `// 由 mock-frontend-sdk 脚手架生成 —— 合并进 next.config.mjs 的 rewrites（已带上 /mock 与 /api/mock-client 的平台代理）
import { mockNextRewrites } from './mock.proxy.mjs';

/** @type {import('next').NextConfig} */
const nextConfig = {
  async rewrites() {
    return [
      // 你原有的 rewrites 放这里
      ...mockNextRewrites()
    ];
  }
};

export default nextConfig;
`;
}

export function webpackTemplate({ platformBase = DEFAULT_PLATFORM_BASE } = {}) {
  return `// 由 mock-frontend-sdk 脚手架生成：合并进 webpack.config.js 的 devServer.proxy（webpack-dev-server >= 4）
// 用法：const mockProxy = require('./mock.webpack.proxy.cjs'); devServer: { proxy: mockProxy() }
const DEFAULT_BASE = '${trimBase(platformBase)}';

module.exports = function mockProxy(base = DEFAULT_BASE) {
  const target = String(base).replace(/\\/+$/, '');
  return {
    '/mock': { target, changeOrigin: true },
    '/api/mock-client': { target, changeOrigin: true }
  };
};
module.exports.DEFAULT_BASE = DEFAULT_BASE;
`;
}

/**
 * 返回要写入的文件列表：[{ name, content }]。
 * config 先落盘；代理模板只做框架相关的最小代理（/mock、/api/mock-client），
 * 真实后端代理仍由业务项目自己的配置决定，脚手架不擅自覆盖。
 */
export function scaffoldFiles({ framework = 'vite', route = 'sdk', platformBase, config } = {}) {
  const normalizedFramework = normalizeFramework(framework) || 'vite';
  const normalizedRoute = normalizeRoute(route) || 'sdk';
  const base = platformBase || DEFAULT_PLATFORM_BASE;
  const files = [
    { name: 'mock.config.json', content: `${JSON.stringify(config, null, 2)}\n` }
  ];
  if (normalizedFramework === 'vite') {
    files.push({
      name: TEMPLATE_FILES.vite,
      content: viteTemplate({ route: normalizedRoute, platformBase: base })
    });
  } else if (normalizedFramework === 'next') {
    files.push({ name: 'mock.proxy.mjs', content: nextProxyModule({ platformBase: base }) });
    files.push({ name: TEMPLATE_FILES.next, content: nextTemplate() });
  } else {
    files.push({ name: TEMPLATE_FILES.webpack, content: webpackTemplate({ platformBase: base }) });
  }
  return files;
}

export function nextSteps({ framework = 'vite', route = 'sdk', platformBase } = {}) {
  const normalizedFramework = normalizeFramework(framework) || 'vite';
  const sdkRoute = normalizeRoute(route) !== 'plugin';
  const base = trimBase(platformBase);
  const steps = [];
  if (normalizedFramework === 'vite') {
    steps.push(sdkRoute
      ? `把 ${TEMPLATE_FILES.vite} 里的 plugins 合并进 vite.config.js，或直接运行：npx vite --config ${TEMPLATE_FILES.vite}`
      : `把 ${TEMPLATE_FILES.vite} 里的 plugins 合并进 vite.config.js（插件路线，业务代码零改动）`);
  } else if (normalizedFramework === 'next') {
    steps.push(`把 ${TEMPLATE_FILES.next} 的 rewrites 合并进 next.config.mjs（依赖同目录的 mock.proxy.mjs），平台地址 ${base}`);
  } else {
    steps.push(`把 ${TEMPLATE_FILES.webpack} 挂到 webpack devServer.proxy：devServer: { proxy: require('./${TEMPLATE_FILES.webpack}')() }`);
  }
  if (sdkRoute) {
    steps.push('入口最早处安装 SDK（早于首个业务请求）：import { installMockClient } from \'mock-frontend-sdk\'; import mockConfig from \'virtual:mock-platform/config\'; const handle = installMockClient(mockConfig); await handle.ready');
  } else {
    steps.push('业务代码不用改：dev 代理按 mock.config.json 的 paths 转发，未命中的请求落回真实后端');
  }
  steps.push('自检：npx mock-frontend-sdk check（校验配置 + 对比平台最新 SDK 版本，提示升级）');
  steps.push('mock.config.json 可能带 configToken：只留本地，不要提交仓库');
  return steps;
}
