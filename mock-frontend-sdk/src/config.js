import { pathMatches } from './matcher.js';

export const CONFIG_FILE_NAME = 'mock.config.json';

/**
 * Internal header carrying the selected Case. The SDK/Vite plugin set it next to `X-Mock-Env`;
 * business code never writes it, which is the whole point of the Case model.
 */
export const MOCK_CASE_HEADER = 'X-Mock-Case';
export const MOCK_ENV_HEADER = 'X-Mock-Env';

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
  caseName: '',
  cases: {},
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
 * A Case name is transported as an HTTP header value (`X-Mock-Case`), so it has to stay inside the
 * character set every browser accepts: ASCII, no separators that would let one value become two
 * headers, and short enough to survive any proxy. Names like `超时` are rejected here with an
 * actionable message instead of exploding as "Invalid header value" deep inside fetch().
 */
const CASE_NAME_MAX_LENGTH = 64;

const CASE_NAME_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]*$/;

export function normalizeCaseName(value, label = 'caseName') {
  if (value === undefined || value === null || value === '') {
    return '';
  }
  const text = String(value).trim();
  if (!text) {
    return '';
  }
  if (/[\r\n\0]/.test(String(value))) {
    throw new Error(`${label}: 不能包含换行或控制字符（它会作为 HTTP 请求头发给平台）`);
  }
  if (text.length > CASE_NAME_MAX_LENGTH) {
    throw new Error(`${label}: 最长 ${CASE_NAME_MAX_LENGTH} 个字符，当前 ${text.length} 个`);
  }
  if (!CASE_NAME_PATTERN.test(text)) {
    throw new Error(
      `${label}: "${text}" 不是合法的 Case 名。Case 名要作为 HTTP 头值传输，只能用 ASCII 字母、数字和 `
      + '. _ : -（字母或数字开头），例如 timeout-500、user-not-found');
  }
  return text;
}

/**
 * Non-throwing companion of `normalizeCaseName`, for values that come from the platform rather than
 * from a human's config file: an oddly-named rule must cost that one Case, not the whole panel.
 */
export function isSafeCaseName(value) {
  if (value === undefined || value === null) {
    return false;
  }
  const text = String(value).trim();
  return text.length > 0 && text.length <= CASE_NAME_MAX_LENGTH
    && CASE_NAME_PATTERN.test(text);
}

const MAX_PANEL_INTERFACES = 200;
const MAX_PANEL_CASES = 20;

function intField(value, fallback = 0) {
  const num = Number(value);
  return Number.isFinite(num) ? Math.floor(num) : fallback;
}

function conditionDescriptors(list) {
  if (!Array.isArray(list)) {
    return [];
  }
  return list.slice(0, 8).map((condition) => {
    if (!condition || typeof condition !== 'object') {
      return null;
    }
    return {
      kind: typeof condition.kind === 'string' ? condition.kind : '',
      field: typeof condition.field === 'string' ? condition.field : '',
      operator: typeof condition.operator === 'string' ? condition.operator : '',
      value: condition.value === undefined || condition.value === null
        ? ''
        : String(condition.value).slice(0, 80)
    };
  }).filter(Boolean);
}

function caseDescriptors(list) {
  if (!Array.isArray(list)) {
    return [];
  }
  const cases = [];
  for (const entry of list.slice(0, MAX_PANEL_CASES)) {
    if (!entry || typeof entry !== 'object') {
      continue;
    }
    const name = isSafeCaseName(entry.name) ? String(entry.name).trim() : '';
    const sequence = entry.sequence && typeof entry.sequence === 'object'
      ? { steps: intField(entry.sequence.steps), mode: String(entry.sequence.mode || '') }
      : null;
    // 超时 / 断连是平台侧配置，只认这两个值，其他一律当作「正常返回」，避免把脏数据渲染成告警。
    const fault = entry.fault === 'timeout' || entry.fault === 'reset' ? entry.fault : null;
    cases.push({
      name,
      ruleId: Number.isFinite(Number(entry.ruleId)) ? Number(entry.ruleId) : null,
      priority: intField(entry.priority),
      enabled: entry.enabled !== false,
      fallback: entry.fallback === true,
      switchable: entry.switchable === true && Boolean(name),
      statusCode: intField(entry.statusCode, 200),
      delayMs: intField(entry.delayMs),
      conditions: conditionDescriptors(entry.conditions),
      sequence,
      fault
    });
  }
  return cases;
}

/**
 * The additive `interfaces[].cases[]` view of `/api/mock-client/config`: what the debug panel lists.
 * Deliberately forgiving — platform data is read, never trusted, so a malformed entry is dropped and
 * an absent field degrades to "no Cases" instead of throwing inside a request path.
 */
export function normalizeInterfaces(input) {
  if (!Array.isArray(input)) {
    return [];
  }
  const result = [];
  for (const entry of input.slice(0, MAX_PANEL_INTERFACES)) {
    if (!entry || typeof entry !== 'object') {
      continue;
    }
    const path = normalizePathEntry(entry.path);
    if (!path) {
      continue;
    }
    const method = String(entry.method || 'GET').trim().toUpperCase() || 'GET';
    result.push({
      method,
      path,
      displayName: typeof entry.displayName === 'string' && entry.displayName.trim()
        ? entry.displayName.trim()
        : `${method} ${path}`,
      cases: caseDescriptors(entry.cases)
    });
  }
  return result;
}

/** `POST /api/pay` / `post   /api/pay` -> `POST /api/pay`; `/api/pay` and `api/pay` -> `/api/pay`. */
export function normalizeCaseKey(key) {
  const text = String(key === undefined || key === null ? '' : key).trim().replace(/\s+/g, ' ');
  if (!text) {
    return '';
  }
  const parts = text.split(' ');
  if (parts.length > 1 && /^[A-Za-z]+$/.test(parts[0])) {
    const method = parts[0].toUpperCase();
    return `${method} ${normalizePathEntry(parts.slice(1).join(' '))}`;
  }
  return normalizePathEntry(text);
}

/**
 * Per-endpoint Case selection from `mock.config.json`, e.g. `{"cases": {"POST /api/pay": "timeout"}}`.
 * An empty/removed value drops that endpoint from the map so the global `caseName` applies again.
 */
export function normalizeCaseMap(input) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    return {};
  }
  const result = {};
  for (const [rawKey, rawValue] of Object.entries(input)) {
    const routeKey = normalizeCaseKey(rawKey);
    if (!routeKey) {
      continue;
    }
    const name = normalizeCaseName(rawValue, `cases["${rawKey}"]`);
    if (name) {
      result[routeKey] = name;
    }
  }
  return result;
}

/** Does a case-map key apply to this request? Keys may be `METHOD PATH`, `ANY PATH` or just a path. */
export function caseKeyMatches(key, method = 'GET', pathname = '/') {
  const normalized = normalizeCaseKey(key);
  if (!normalized) {
    return false;
  }
  const parts = normalized.split(' ');
  const hasMethod = parts.length > 1 && /^[A-Za-z]+$/.test(parts[0]);
  const pattern = hasMethod ? parts.slice(1).join(' ') : normalized;
  if (hasMethod && parts[0] !== 'ANY' && parts[0] !== String(method).toUpperCase()) {
    return false;
  }
  return pathMatches(pattern, pathname);
}

/** Most specific key wins: explicit method before `ANY`/path-only, then the longer literal prefix. */
export function pickCaseForRequest(cases = {}, method = 'GET', pathname = '/') {
  const candidates = [];
  Object.keys(cases || {}).forEach((key, index) => {
    if (caseKeyMatches(key, method, pathname)) {
      const normalized = normalizeCaseKey(key);
      const parts = normalized.split(' ');
      const hasMethod = parts.length > 1 && /^[A-Za-z]+$/.test(parts[0]);
      candidates.push({
        key: normalized,
        index,
        pinned: hasMethod && parts[0] !== 'ANY',
        specificity: (hasMethod ? parts.slice(1).join(' ') : normalized).replace(/\*+$/g, '').length
      });
    }
  });
  if (candidates.length === 0) {
    return '';
  }
  candidates.sort((a, b) => (b.pinned - a.pinned)
    || (b.specificity - a.specificity)
    || (a.index - b.index));
  return cases[candidates[0].key] || '';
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
 * `fallbackOn404` (a mock MISS is either 404 or carries `X-Mock-Result: MISS`). `case` is accepted
 * as an alias for `caseName`. Case fields throw when a name could not be sent as a header value.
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
    caseName: normalizeCaseName(input.caseName ?? input.case),
    cases: normalizeCaseMap(input.cases ?? {}),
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
  // RFC 6761: every `*.localhost` name is loopback too, matching the platform's CORS rule and docs.
  if (normalized.endsWith('.localhost') && normalized.length > '.localhost'.length) {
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
    // Exact host match only: `mock.corp.test` must not also allow `evil-mock.corp.test`.
    return normalized && normalized === host;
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
