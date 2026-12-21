import { fileURLToPath } from 'node:url';
import path from 'node:path';
import {
  CONFIG_FILE_NAME,
  DEFAULT_PLATFORM_BASE,
  findCatchAllPaths,
  MOCK_CASE_HEADER,
  MOCK_ENV_HEADER,
  pickCaseForRequest,
  validateConfig
} from './config.js';
import { loadConfigFile } from './config-file.js';
import { normalizeRulePath } from './matcher.js';

const moduleDir = path.dirname(fileURLToPath(import.meta.url));
const NO_OP_ENTRY = path.join(moduleDir, 'no-op.js');

/**
 * `import mockConfig from 'virtual:mock-platform/config'` hands the browser the *same* object the
 * proxy was built from, so mock.config.json stays the only file anyone edits. On a production build
 * the module answers `{enabled: false}` instead: a shipped bundle must not disclose the project code,
 * the environment or the mock path whitelist, and it must not be able to switch interception on.
 */
export const VIRTUAL_CONFIG_ID = 'virtual:mock-platform/config';
const RESOLVED_VIRTUAL_CONFIG_ID = `\0${VIRTUAL_CONFIG_ID}`;
const DISABLED_MODULE = 'export default { enabled: false };';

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
  if (options.proxyRulePaths === false) {
    // SDK route: the browser rewrites matched requests to /mock itself. Proxying the business paths
    // as well would send a MISS fallback straight back to the platform, so the real backend must
    // keep owning those paths.
    return proxy;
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
      headers: config.caseName
        ? { [MOCK_ENV_HEADER]: config.envCode, [MOCK_CASE_HEADER]: config.caseName }
        : { [MOCK_ENV_HEADER]: config.envCode }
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
 * - `allow`: keep the code and the real config in the bundle; no dev-build flag is injected, so the
 *   runtime dev permission (loopback / allowedHosts) still decides whether interception may run.
 */
function productionOverrides(config, strategy) {
  if (strategy === 'allow') {
    // Deliberately does NOT define __MOCK_FE_SDK_DEV__=true: allowing the SDK into the bundle is not
    // the same as certifying every host it may be served from as a dev machine. Without the flag the
    // runtime guard still only permits loopback / allowedHosts; a public host stays blocked.
    return {};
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
 * Vite plugin: reads mock.config.json and injects ordered server.proxy entries in dev, hands the
 * browser the same config through `virtual:mock-platform/config`, and removes (or guards) the SDK in
 * production builds so a mistaken deploy cannot hijack live traffic.
 */
export function mockPlatformPlugin(options = {}) {
  const productionStrategy = options.productionStrategy || 'strip';
  const configFile = options.configFile || CONFIG_FILE_NAME;
  let summary = null;
  let command = 'serve';
  let root = options.root || process.cwd();
  /**
   * Environment the proxies actually send. Kept live so editing envCode (or calling
   * handle.setEnv) does not need a dev-server restart: the proxy entries themselves are computed
   * once at startup, but the header is applied per request from this value.
   */
  let liveEnvCode = '';
  /**
   * Case selection the proxies send. Same reason as liveEnvCode: editing `caseName` in
   * mock.config.json should take effect on the next request, not after a dev-server restart.
   * Per-interface `cases` win over the global one, exactly like in the browser SDK.
   */
  let liveCaseName = '';
  let liveCases = {};

  function currentConfig() {
    return readConfig(options, { root });
  }

  /**
   * The browser must never carry a second copy of the config. On a production build the module
   * answers a disabled object so a shipped bundle cannot expose the project code, the environment or
   * the mock path whitelist, and cannot switch interception on even if the SDK were still imported.
   */
  function configModule() {
    if (command === 'build' && productionStrategy !== 'allow') {
      return DISABLED_MODULE;
    }
    return `export default ${JSON.stringify(currentConfig(), null, 2)};`;
  }

  /**
   * Watches mock.config.json in dev: an invalid edit is reported and ignored (the dev server keeps
   * running with the last known-good config), a valid one refreshes the virtual module and reloads
   * the page, and a changed envCode takes effect on the next request without a restart.
   */
  function watchConfig(server) {
    if (options.config !== undefined || options.watchConfig === false) {
      return;
    }
    const resolved = path.isAbsolute(configFile) ? configFile : path.resolve(root, configFile);
    const log = (server && server.config && server.config.logger) || console;
    let timer = null;
    const onChange = (file) => {
      if (!file || path.resolve(file) !== resolved) {
        return;
      }
      if (timer) {
        clearTimeout(timer);
      }
      timer = setTimeout(() => {
        timer = null;
        let next;
        try {
          next = validateConfig(loadConfigFile(configFile, root).config);
        } catch (error) {
          log.warn(`[mock-frontend-sdk] ${configFile} 修改未生效，仍用原配置：${error.message}`);
          return;
        }
        const changedEnv = Boolean(liveEnvCode) && liveEnvCode !== next.envCode;
        const changedCase = liveCaseName !== (next.caseName || '')
          || JSON.stringify(liveCases) !== JSON.stringify(next.cases || {});
        liveEnvCode = next.envCode;
        liveCaseName = next.caseName || '';
        liveCases = next.cases || {};
        const module = server.moduleGraph && server.moduleGraph.getModuleById
          ? server.moduleGraph.getModuleById(RESOLVED_VIRTUAL_CONFIG_ID)
          : null;
        if (module && server.moduleGraph.invalidateModule) {
          server.moduleGraph.invalidateModule(module);
        }
        if (server.ws && server.ws.send) {
          server.ws.send({ type: 'full-reload' });
        }
        const liveNote = changedEnv || changedCase ? '（已生效，无需重启）' : '';
        log.info(`[mock-frontend-sdk] ${configFile} 已更新：project=${next.projectCode} `
          + `env=${next.envCode} case=${next.caseName || '(未选)'}${liveNote}`);
      }, 60);
    };
    if (server.watcher && server.watcher.on) {
      server.watcher.on('change', onChange);
      server.watcher.on('add', onChange);
    }
  }

  /**
   * Per-request env + Case headers. The proxy entries are computed once at startup, but these values
   * are read from the live config on every request, so editing mock.config.json takes effect without
   * a restart. Only entries we built for business paths get the headers: the `/mock/**` bootstrap
   * entry is left alone so a header the browser SDK already chose is never overwritten here.
   */
  function attachLiveMockHeaders(entries) {
    for (const rule of Object.values(entries)) {
      if (!rule || !rule.headers || !Object.prototype.hasOwnProperty.call(rule.headers, MOCK_ENV_HEADER)) {
        continue;
      }
      rule.configure = (proxyServer) => {
        proxyServer.on('proxyReq', (proxyRequest, clientRequest) => {
          if (liveEnvCode) {
            proxyRequest.setHeader(MOCK_ENV_HEADER, liveEnvCode);
          }
          const pathname = String((clientRequest && clientRequest.url) || '').split('?')[0] || '/';
          const method = (clientRequest && clientRequest.method) || 'GET';
          const caseName = pickCaseForRequest(liveCases, method, pathname) || liveCaseName;
          if (caseName) {
            proxyRequest.setHeader(MOCK_CASE_HEADER, caseName);
          }
        });
      };
    }
    return entries;
  }

  return {
    name: 'mock-frontend-sdk',
    apply() {
      return true;
    },
    resolveId(id) {
      return id === VIRTUAL_CONFIG_ID ? RESOLVED_VIRTUAL_CONFIG_ID : null;
    },
    load(id) {
      return id === RESOLVED_VIRTUAL_CONFIG_ID ? configModule() : undefined;
    },
    config(userConfig, env = { command: 'serve' }) {
      command = env.command || 'serve';
      root = options.root || (userConfig && userConfig.root) || process.cwd();
      const config = readConfig(options, userConfig);
      liveEnvCode = config.envCode;
      liveCaseName = config.caseName || '';
      liveCases = config.cases || {};
      if (env.command === 'build') {
        return productionOverrides(config, productionStrategy);
      }
      if (!config.enabled) {
        return undefined;
      }
      const ourProxy = attachLiveMockHeaders(resolveProxyEntries(config, options));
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
        caseName: config.caseName || '',
        caseEndpoints: Object.keys(config.cases || {}).length,
        paths: config.paths.length,
        rulePathsProxied: options.proxyRulePaths !== false,
        target: options.target || config.platformBase || DEFAULT_PLATFORM_BASE
      };
      return {
        server: { proxy: merged },
        define: { __MOCK_FE_SDK_DEV__: 'true' }
      };
    },
    configureServer(server) {
      watchConfig(server);
    },
    configResolved(resolvedConfig) {
      if (resolvedConfig.command !== 'serve' || !summary) {
        return;
      }
      const log = resolvedConfig.logger || console;
      log.info(`[mock-frontend-sdk] dev mock 生效: project=${summary.projectCode} `
        + `env=${summary.envCode} case=${summary.caseName || '(默认兜底)'} paths=${summary.paths} -> ${summary.target}`);
      if (summary.caseEndpoints > 0) {
        log.info(`[mock-frontend-sdk] 另有 ${summary.caseEndpoints} 条按接口指定的 Case，`
          + '优先于全局 caseName；浏览器里 window.__mock.case("POST /api/pay", "slow") 可临时覆盖');
      }
      if (summary.rulePathsProxied) {
        log.info('[mock-frontend-sdk] 插件路线：业务路径由代理转发到平台（覆盖 SSE/beacon/worker），'
          + '但 mock MISS 不会再回到真实后端代理；同时安装 SDK 时请设 proxyRulePaths: false');
      } else {
        log.info('[mock-frontend-sdk] SDK 路线：仅代理 /mock 与配置接口，业务路径留给真实后端代理，'
          + '这样 mock MISS 才能回退（拦截由浏览器里的 installMockClient 完成）');
      }
      log.info('[mock-frontend-sdk] 入口用 import cfg from "virtual:mock-platform/config" 读同一份配置；'
        + '改 mock.config.json 会自动重载，生产构建默认移除 SDK（productionStrategy: strip）');
    }
  };
}

export const viteMockPlugin = mockPlatformPlugin;
export default mockPlatformPlugin;
