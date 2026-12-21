import { fileURLToPath } from 'node:url';
import path from 'node:path';
import {
  CONFIG_FILE_NAME,
  DEFAULT_PLATFORM_BASE,
  findCatchAllPaths,
  validateConfig
} from './config.js';
import { loadConfigFile } from './config-file.js';
import { normalizeRulePath } from './matcher.js';

const moduleDir = path.dirname(fileURLToPath(import.meta.url));
const NO_OP_ENTRY = path.join(moduleDir, 'no-op.js');

/**
 * Vite's own dev-server traffic must never be captured by a mock proxy, otherwise a broad pattern
 * such as `/src/**` breaks HMR, module resolution and static assets.
 */
const INTERNAL_PREFIXES = [
  '@vite', '@fs', '@id', '@mjs', '@react-refresh', '@rolehook', 'node_modules', 'src', 'assets',
  'public', 'favicon.ico', '__vite_ping', '__nwjs', '@vite-plugin'
];
const INTERNAL_GUARD = `(?!(?:${INTERNAL_PREFIXES.map((entry) => entry.replace(/\./g, '\\.')).join('|')})(?:/|\\?|$))`;

function escapeRegex(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function isWildcardSegment(segment) {
  return segment === '**'
    || segment === '*'
    || (segment.startsWith('{') && segment.endsWith('}'));
}

function pathPatternBody(pattern) {
  const normalized = normalizeRulePath(pattern);
  const segments = normalized.split('/');
  let body = '';
  for (let index = 0; index < segments.length; index += 1) {
    const segment = segments[index];
    if (segment === '**') {
      body += '(?:/[^/]*)*';
    } else if (segment === '*' || (segment.startsWith('{') && segment.endsWith('}'))) {
      body += index === 0 ? '[^/]+' : '/[^/]+';
    } else {
      body += (index === 0 ? '' : '/') + escapeRegex(segment);
    }
  }
  return body;
}

/**
 * Converts a platform path/pattern into a Vite proxy regex context. Vite matches contexts
 * against req.url (path + query), so the regex accepts an optional query suffix. Excluded
 * paths are excluded inside the regex instead of via proxy bypass so Vite can continue to
 * the next proxy entry (for example the real backend's `/api` proxy).
 */
export function pathPatternToProxyContext(pattern, excludePaths = []) {
  const guards = (excludePaths || [])
    .map((exclude) => normalizeRulePath(exclude))
    .filter(Boolean)
    .map((exclude) => `(?:${pathPatternBody(exclude)})(?:\\?.*)?$`);
  const guard = guards.length > 0 ? `(?!${guards.join('|')})` : '';
  return `^${guard}${INTERNAL_GUARD}${pathPatternBody(pattern)}(?:\\?.*)?$`;
}

function literalPrefix(pathname) {
  const segments = normalizeRulePath(pathname).split('/');
  const prefix = [];
  for (const segment of segments) {
    if (isWildcardSegment(segment)) {
      break;
    }
    prefix.push(segment);
  }
  return prefix.join('/');
}

function specificity(pattern) {
  const normalized = normalizeRulePath(pattern);
  const segments = normalized.split('/');
  let literalSegments = 0;
  let wildcardSegments = 0;
  for (const segment of segments) {
    if (isWildcardSegment(segment)) {
      wildcardSegments += 1;
    } else if (segment) {
      literalSegments += 1;
    }
  }
  return {
    prefixLength: literalPrefix(normalized).length,
    literalSegments,
    wildcardSegments,
    pathLength: normalized.length
  };
}

function compareSpecificity(a, b) {
  return b.score.prefixLength - a.score.prefixLength
    || b.score.literalSegments - a.score.literalSegments
    || a.score.wildcardSegments - b.score.wildcardSegments
    || b.score.pathLength - a.score.pathLength
    || a.index - b.index;
}

function rewriteToMock(projectCode) {
  return (requestPath) => {
    const queryIndex = requestPath.indexOf('?');
    const pathname = queryIndex >= 0 ? requestPath.slice(0, queryIndex) : requestPath;
    const search = queryIndex >= 0 ? requestPath.slice(queryIndex) : '';
    return `/mock/${encodeURIComponent(projectCode)}${pathname}${search}`;
  };
}

/**
 * Builds the proxy object entries for a normalized mock config. Specific rule paths come before
 * broader patterns; bootstrap/support proxies are placed before broad user proxies such as
 * `'/api': realBackend`. Vite/HMR internal paths are always excluded from mock contexts.
 */
export function resolveProxyEntries(rawConfig, options = {}) {
  const config = validateConfig(rawConfig);
  if (!config.enabled) {
    return {};
  }
  const catchAll = findCatchAllPaths(config.paths);
  if (catchAll.length > 0) {
    throw new Error(
      `mock.config.json: 插件不支持根级通配 ${catchAll.join(', ')}（会代理走 Vite 自身的 HMR 与模块请求）；`
      + '请写具体前缀，例如 /api/pay/**');
  }
  const target = options.target || config.platformBase || DEFAULT_PLATFORM_BASE;
  const proxy = {};
  // The client config fetch must reach the platform even if business paths include `/api/**`.
  proxy['^/api/mock-client/config(?:\\?.*)?$'] = {
    target,
    changeOrigin: true
  };
  // Requests already rewritten by the SDK/plugin must not pass through business path rewrites.
  proxy['^/mock(?:/|\\?|$)'] = {
    target,
    changeOrigin: true
  };
  if (config.configToken) {
    // Token stays server-side: the browser never needs to know it to use the proxy.
    proxy['^/api/mock-client/config(?:\\?.*)?$'].headers = {
      'X-Mock-Client-Token': config.configToken
    };
  }

  const ordered = config.paths
    .map((entry, index) => ({
      path: entry,
      index,
      context: pathPatternToProxyContext(entry, config.excludePaths),
      score: specificity(entry)
    }))
    .sort(compareSpecificity);

  for (const entry of ordered) {
    if (Object.prototype.hasOwnProperty.call(proxy, entry.context)) {
      continue;
    }
    proxy[entry.context] = {
      target,
      changeOrigin: true,
      rewrite: rewriteToMock(config.projectCode),
      headers: { 'X-Mock-Env': config.envCode }
    };
  }
  return proxy;
}

function mergeProxy(existingProxy, ours) {
  const merged = {};
  for (const [context, rule] of Object.entries(ours)) {
    merged[context] = rule;
  }
  if (existingProxy && typeof existingProxy === 'object' && !Array.isArray(existingProxy)) {
    for (const [context, rule] of Object.entries(existingProxy)) {
      if (!Object.prototype.hasOwnProperty.call(merged, context)) {
        merged[context] = rule;
      }
    }
  }
  return merged;
}

function readConfig(options, userConfig) {
  const root = options.root || (userConfig && userConfig.root) || process.cwd();
  const rawConfig = options.config !== undefined
    ? options.config
    : loadConfigFile(options.configFile || CONFIG_FILE_NAME, root).config;
  return validateConfig(rawConfig);
}

/**
 * Production build strategy, applied when `vite build` runs:
 * - `strip` (default): the SDK import is aliased to a no-op module, so nothing intercepts in prod.
 * - `guard`: the SDK stays bundled but `__MOCK_FE_SDK_DEV__=false` makes installMockClient inert.
 * - `allow`: no protection (explicit opt-out; the runtime devGuard still applies).
 */
function productionOverrides(config, strategy) {
  if (strategy === 'allow') {
    return config.enabled
      ? { define: { __MOCK_FE_SDK_DEV__: 'true' } }
      : {};
  }
  const overrides = { define: { __MOCK_FE_SDK_DEV__: 'false' } };
  if (strategy === 'strip') {
    overrides.resolve = {
      alias: [
        { find: /^mock-frontend-sdk$/, replacement: NO_OP_ENTRY },
        { find: /^mock-frontend-sdk\/vite$/, replacement: NO_OP_ENTRY }
      ],
      dedupe: ['mock-frontend-sdk']
    };
  }
  return overrides;
}

/**
 * Vite plugin: reads mock.config.json and injects ordered server.proxy entries in dev, and removes
 * (or guards) the SDK in production builds so a mistaken deploy cannot hijack live traffic.
 */
export function mockPlatformPlugin(options = {}) {
  const productionStrategy = options.productionStrategy || 'strip';
  let summary = null;
  return {
    name: 'mock-frontend-sdk',
    apply() {
      return true;
    },
    config(userConfig, env = { command: 'serve' }) {
      const config = readConfig(options, userConfig);
      if (env.command === 'build') {
        return productionOverrides(config, productionStrategy);
      }
      if (!config.enabled) {
        return undefined;
      }
      const ourProxy = resolveProxyEntries(config, options);
      const existingProxy = userConfig
        && userConfig.server
        && typeof userConfig.server.proxy === 'object'
        && !Array.isArray(userConfig.server.proxy)
        ? userConfig.server.proxy
        : {};
      const merged = mergeProxy(existingProxy, ourProxy);
      if (userConfig) {
        const server = userConfig.server && typeof userConfig.server === 'object'
          ? userConfig.server
          : {};
        server.proxy = merged;
        userConfig.server = server;
      }
      summary = {
        projectCode: config.projectCode,
        envCode: config.envCode,
        paths: config.paths.length,
        target: options.target || config.platformBase || DEFAULT_PLATFORM_BASE
      };
      return {
        server: { proxy: merged },
        define: { __MOCK_FE_SDK_DEV__: 'true' }
      };
    },
    configResolved(resolvedConfig) {
      if (resolvedConfig.command !== 'serve' || !summary) {
        return;
      }
      const log = resolvedConfig.logger || console;
      log.info(`[mock-frontend-sdk] dev mock 生效: project=${summary.projectCode} `
        + `env=${summary.envCode} paths=${summary.paths} -> ${summary.target}`);
      log.info('[mock-frontend-sdk] 生产构建默认会移除 SDK（productionStrategy: strip）；'
        + '跨环境切换可用 handle.setEnv()，无需重启 dev server');
    }
  };
}

export const viteMockPlugin = mockPlatformPlugin;
export default mockPlatformPlugin;
