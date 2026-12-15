import {
  CONFIG_FILE_NAME,
  DEFAULT_CONFIG,
  validateConfig
} from './config.js';
import { loadConfigFile } from './config-file.js';
import { matchesAny, normalizeRulePath } from './matcher.js';

function escapeRegex(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function isWildcardSegment(segment) {
  return segment === '**'
    || segment === '*'
    || (segment.startsWith('{') && segment.endsWith('}'));
}

/**
 * Converts a platform path/pattern into a Vite proxy regex context. Vite matches contexts
 * against req.url (path + query), so the regex accepts an optional query suffix.
 */
export function pathPatternToProxyContext(pattern) {
  const normalized = normalizeRulePath(pattern);
  const segments = normalized.split('/');
  let source = '^';
  for (let index = 0; index < segments.length; index += 1) {
    const segment = segments[index];
    if (segment === '**') {
      source += '(?:/[^/]*)*';
    } else if (segment === '*' || (segment.startsWith('{') && segment.endsWith('}'))) {
      source += index === 0 ? '[^/]+' : '/[^/]+';
    } else {
      source += (index === 0 ? '' : '/') + escapeRegex(segment);
    }
  }
  return `${source}(?:\\?.*)?$`;
}

function literalPrefix(path) {
  const segments = normalizeRulePath(path).split('/');
  const prefix = [];
  for (const segment of segments) {
    if (isWildcardSegment(segment)) {
      break;
    }
    prefix.push(segment);
  }
  return prefix.join('/');
}

function specificity(path) {
  const normalized = normalizeRulePath(path);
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

function exclusionBypass(excludePaths) {
  if (!excludePaths || excludePaths.length === 0) {
    return undefined;
  }
  return (req) => {
    const requestUrl = req && typeof req.url === 'string' ? req.url : '';
    if (!requestUrl) {
      return undefined;
    }
    let pathname;
    try {
      pathname = new URL(requestUrl, 'http://mock.local').pathname;
    } catch {
      pathname = requestUrl.split('?')[0];
    }
    return matchesAny(pathname, excludePaths) ? requestUrl : undefined;
  };
}

/**
 * Builds the proxy object entries for a normalized mock config. Specific rule paths come before
 * broader patterns; bootstrap/support proxies are placed before broad user proxies such as
 * `'/api': realBackend`.
 */
export function resolveProxyEntries(rawConfig, options = {}) {
  const config = validateConfig(rawConfig);
  if (!config.enabled) {
    return {};
  }
  const target = options.target || config.platformBase || DEFAULT_CONFIG.platformBase;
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

  const bypass = exclusionBypass(config.excludePaths);
  const ordered = config.paths
    .map((path, index) => ({
      path,
      index,
      context: pathPatternToProxyContext(path),
      score: specificity(path)
    }))
    .sort(compareSpecificity);

  for (const entry of ordered) {
    if (Object.prototype.hasOwnProperty.call(proxy, entry.context)) {
      continue;
    }
    const rule = {
      target,
      changeOrigin: true,
      rewrite: rewriteToMock(config.projectCode),
      headers: { 'X-Mock-Env': config.envCode }
    };
    if (bypass) {
      rule.bypass = bypass;
    }
    proxy[entry.context] = rule;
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

/**
 * Vite dev-server plugin: reads mock.config.json and injects ordered server.proxy entries.
 * Business code changes are not required. Specific mock paths are prepended before existing
 * broad proxies (for example `/api` -> real backend).
 */
export function mockPlatformPlugin(options = {}) {
  return {
    name: 'mock-frontend-sdk',
    apply: 'serve',
    config(userConfig) {
      const root = options.root || (userConfig && userConfig.root) || process.cwd();
      const rawConfig = options.config !== undefined
        ? options.config
        : loadConfigFile(options.configFile || CONFIG_FILE_NAME, root).config;
      const config = validateConfig(rawConfig);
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
      return { server: { proxy: merged } };
    }
  };
}

export const viteMockPlugin = mockPlatformPlugin;
export default mockPlatformPlugin;
