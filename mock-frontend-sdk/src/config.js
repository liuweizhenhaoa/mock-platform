export const CONFIG_FILE_NAME = 'mock.config.json';

/**
 * Headers that must not be forwarded to the mock platform by default. The platform answers with
 * configured bodies, so real credentials have no reason to reach a dev-only service.
 */
export const SENSITIVE_HEADERS = Object.freeze([
  'authorization',
  'cookie',
  'proxy-authorization',
  'x-api-key',
  'apikey',
  'x-auth-token',
  'x-access-token'
]);

const LOOPBACK_HOSTS = new Set(['localhost', '127.0.0.1', '::1', '[::1]', 'localhost.localdomain']);

/**
 * `enabled` defaults to false and `platformBase` defaults to same-origin on purpose: an SDK that
 * accidentally ships inside a production bundle must not start rewriting business traffic to a
 * developer machine. The Vite plugin (dev server only) keeps its own localhost default.
 */
export const DEFAULT_CONFIG = Object.freeze({
  enabled: false,
  projectCode: '',
  envCode: '',
  paths: [],
  excludePaths: [],
  platformBase: '',
  refreshIntervalMs: 30000,
  fallbackOn404: true,
  devGuards: true,
  allowedHosts: [],
  allowedOrigins: [],
  forwardSensitiveHeaders: false,
  configToken: '',
  waitForPlatform: true,
  readyTimeoutMs: 1500
});

/** Dev-server proxy target default, used only by the Vite plugin (never shipped in a bundle). */
export const DEFAULT_PLATFORM_BASE = 'http://127.0.0.1:8081';

function normalizePathEntry(entry) {
  if (typeof entry !== 'string') {
    return '';
  }
  const trimmed = entry.trim();
  if (!trimmed) {
    return '';
  }
  return trimmed.startsWith('/') ? trimmed : `/${trimmed}`;
}

export function normalizePathList(list) {
  if (!Array.isArray(list)) {
    return [];
  }
  const seen = new Set();
  const result = [];
  for (const entry of list) {
    const normalized = normalizePathEntry(entry);
    if (normalized && !seen.has(normalized)) {
      seen.add(normalized);
      result.push(normalized);
    }
  }
  return result;
}

function normalizeStringList(list) {
  if (!Array.isArray(list)) {
    return [];
  }
  const seen = new Set();
  const result = [];
  for (const entry of list) {
    if (typeof entry !== 'string') {
      continue;
    }
    const trimmed = entry.trim();
    if (trimmed && !seen.has(trimmed)) {
      seen.add(trimmed);
      result.push(trimmed);
    }
  }
  return result;
}

/**
 * Root-level catch-all patterns would swallow the dev server itself (HMR, /@vite, /src, static
 * assets) plus every business call, so they are rejected rather than warned about.
 */
export function isCatchAllPath(entry) {
  const normalized = normalizePathEntry(entry);
  if (!normalized) {
    return false;
  }
  const segments = normalized.split('/').filter(Boolean);
  if (segments.length === 0) {
    return true;
  }
  const first = segments[0];
  return first === '*' || first === '**' || /^\{[^{}]*\}$/.test(first);
}

export function findCatchAllPaths(list) {
  return normalizePathList(list).filter(isCatchAllPath);
}

function booleanField(input, key, fallback) {
  return input[key] === undefined ? fallback : Boolean(input[key]);
}

/**
 * Normalizes a mock.config.json object and applies safe defaults. Unknown fields are ignored.
 * `exclude` is accepted as an alias for `excludePaths`, and `fallbackOnMiss` as an alias for
 * `fallbackOn404` (a mock MISS is either 404 or carries `X-Mock-Result: MISS`).
 */
export function normalizeConfig(raw = {}) {
  const input = raw && typeof raw === 'object' ? raw : {};
  const enabled = booleanField(input, 'enabled', DEFAULT_CONFIG.enabled);
  const platformBase = input.platformBase === undefined
    ? DEFAULT_CONFIG.platformBase
    : String(input.platformBase).trim().replace(/\/+$/, '');
  const rawInterval = input.refreshIntervalMs === undefined
    ? DEFAULT_CONFIG.refreshIntervalMs
    : Number(input.refreshIntervalMs);
  const refreshIntervalMs = Number.isFinite(rawInterval) && rawInterval > 0
    ? Math.floor(rawInterval)
    : 0;
  const rawReadyTimeout = input.readyTimeoutMs === undefined
    ? DEFAULT_CONFIG.readyTimeoutMs
    : Number(input.readyTimeoutMs);
  const readyTimeoutMs = Number.isFinite(rawReadyTimeout) && rawReadyTimeout > 0
    ? Math.min(Math.floor(rawReadyTimeout), 10000)
    : 0;
  const fallback = input.fallbackOn404 === undefined && input.fallbackOnMiss === undefined
    ? DEFAULT_CONFIG.fallbackOn404
    : Boolean(input.fallbackOn404 ?? input.fallbackOnMiss);
  return {
    enabled,
    projectCode: typeof input.projectCode === 'string' ? input.projectCode.trim() : '',
    envCode: typeof input.envCode === 'string' ? input.envCode.trim() : '',
    paths: normalizePathList(input.paths),
    excludePaths: normalizePathList(input.excludePaths ?? input.exclude ?? []),
    platformBase,
    refreshIntervalMs,
    fallbackOn404: fallback,
    devGuards: booleanField(input, 'devGuards', DEFAULT_CONFIG.devGuards),
    allowedHosts: normalizeStringList(input.allowedHosts),
    allowedOrigins: normalizeStringList(input.allowedOrigins).map((origin) => {
      try {
        return new URL(origin).origin;
      } catch {
        return origin.replace(/\/+$/, '');
      }
    }),
    forwardSensitiveHeaders: booleanField(
      input, 'forwardSensitiveHeaders', DEFAULT_CONFIG.forwardSensitiveHeaders),
    configToken: typeof input.configToken === 'string' ? input.configToken.trim() : '',
    waitForPlatform: booleanField(input, 'waitForPlatform', DEFAULT_CONFIG.waitForPlatform),
    readyTimeoutMs
  };
}

/**
 * Fails early with an actionable message when routing fields are missing or dangerous. A disabled
 * config never needs projectCode/envCode.
 */
export function validateConfig(raw) {
  const config = normalizeConfig(raw);
  if (!config.enabled) {
    return config;
  }
  if (!config.projectCode || !config.envCode) {
    throw new Error('mock.config.json: enabled=true 时必须填写 projectCode 和 envCode');
  }
  const catchAll = findCatchAllPaths(config.paths);
  if (catchAll.length > 0) {
    throw new Error(
      `mock.config.json: paths 不支持根级通配 ${catchAll.join(', ')}（会连开发服务器自身的 `
      + '/@vite、/src、/node_modules 与全部业务请求一起拦截）；请写具体前缀，例如 /api/pay/**');
  }
  if (config.paths.length === 0 && config.refreshIntervalMs <= 0) {
    throw new Error(
      'mock.config.json: enabled=true 时要么填 paths，要么设置 refreshIntervalMs>0 由平台下发路径');
  }
  return config;
}

export function buildConfigUrl(config) {
  const normalized = normalizeConfig(config);
  const query = new URLSearchParams({
    projectCode: normalized.projectCode,
    envCode: normalized.envCode
  });
  const base = normalized.platformBase ? normalized.platformBase.replace(/\/+$/, '') : '';
  return `${base}/api/mock-client/config?${query.toString()}`;
}

export function buildMockPath(projectCode, pathname, search = '') {
  const code = encodeURIComponent(projectCode);
  const path = pathname.startsWith('/') ? pathname : `/${pathname}`;
  return `/mock/${code}${path}${search || ''}`;
}

/** Host part of a page origin, without the port (the loopback check ignores ports on purpose). */
export function pageHost(locationLike) {
  const href = locationLike && typeof locationLike.href === 'string' ? locationLike.href : '';
  if (!href) {
    return '';
  }
  try {
    return new URL(href).hostname.toLowerCase();
  } catch {
    return '';
  }
}

export function pageOrigin(locationLike) {
  const href = locationLike && typeof locationLike.href === 'string' ? locationLike.href : '';
  if (!href) {
    return '';
  }
  try {
    const url = new URL(href);
    if (!url.protocol.startsWith('http')) {
      return '';
    }
    return url.origin;
  } catch {
    return '';
  }
}

export function isLoopbackHost(host) {
  if (!host) {
    return false;
  }
  const normalized = String(host).toLowerCase().replace(/^\[|\]$/g, '');
  if (LOOPBACK_HOSTS.has(normalized)) {
    return true;
  }
  if (/^127\./.test(normalized)) {
    return true;
  }
  return /^0*:0*$/.test(normalized);
}

function booleanFlag(scope, key) {
  const value = scope ? scope[key] : undefined;
  return typeof value === 'boolean' ? value : undefined;
}

/**
 * Decides whether the SDK may intercept at all. Every rejection carries a readable `reason` so a
 * mistaken production deploy shows up in the console instead of silently hijacking traffic.
 */
export function resolveDevPermission(config, { location: locationLike, devBuildFlag } = {}) {
  const flag = devBuildFlag === undefined ? booleanFlag(globalThis, '__MOCK_FE_SDK_DEV__') : devBuildFlag;
  const host = pageHost(locationLike);
  if (!config.devGuards) {
    return { allowed: true, reason: 'devGuards=false：显式关闭开发守卫', host };
  }
  if (flag === false) {
    return {
      allowed: false,
      host,
      reason: '生产构建（__MOCK_FE_SDK_DEV__=false）：SDK 不在构建产物里拦截请求。'
        + '确实需要时设 devGuards:false 显式覆盖'
    };
  }
  if (flag === true) {
    return { allowed: true, reason: 'bundler 开发模式标记 __MOCK_FE_SDK_DEV__=true', host };
  }
  if (!host) {
    // No page location (Node, worker without a document origin): trust the caller.
    return { allowed: true, reason: '无页面 origin（Node/Worker），按调用方意图放行', host };
  }
  if (isLoopbackHost(host)) {
    return { allowed: true, reason: '本机 loopback 开发页面', host };
  }
  const allowedHost = (config.allowedHosts || []).some((entry) => {
    const normalized = entry.trim().toLowerCase().replace(/:\d+$/, '');
    return normalized && (normalized === host || host.endsWith(normalized));
  });
  if (allowedHost) {
    return { allowed: true, reason: `allowedHosts 命中 ${host}`, host };
  }
  return {
    allowed: false,
    host,
    reason: `页面 host=${host} 不是本机开发地址：SDK 不拦截，避免误上线劫持线上流量。`
      + ' 团队共享/真机调试请把该地址写进 allowedHosts'
  };
}

/** Only same-origin (or explicitly whitelisted) origins may have absolute URLs rewritten. */
export function isRewritableOrigin(config, pageOriginValue, requestOrigin) {
  if (!pageOriginValue) {
    // No page origin to compare against (Node/worker harness): nothing is cross-origin here.
    return true;
  }
  if (!requestOrigin || requestOrigin === 'null') {
    return false;
  }
  if (requestOrigin === pageOriginValue) {
    return true;
  }
  return (config.allowedOrigins || []).includes(requestOrigin);
}

export function isSensitiveHeader(name) {
  return SENSITIVE_HEADERS.includes(String(name || '').trim().toLowerCase());
}
