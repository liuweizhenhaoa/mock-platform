import {
  buildConfigUrl,
  buildMockPath,
  isRewritableOrigin,
  isSensitiveHeader,
  MOCK_CASE_HEADER,
  MOCK_ENV_HEADER,
  normalizeCaseName,
  normalizeCaseKey,
  normalizeCaseMap,
  normalizeConfig,
  normalizeInterfaces,
  normalizePathList,
  pageOrigin,
  pickCaseForRequest,
  resolveDevPermission,
  validateConfig
} from './config.js';
import {
  isAlreadyMockedPath,
  isMockedPath,
  resolveRequestUrl,
  splitPaths
} from './matcher.js';

const STATE_KEY = Symbol.for('mock-platform.frontend-sdk.state');
export const SDK_VERSION = '1.1.0';
const XHR_EVENT_TYPES = [
  'readystatechange', 'loadstart', 'progress', 'abort', 'error', 'load', 'timeout', 'loadend'
];
const moduleStates = new WeakMap();

function locationHref(target) {
  return target.location && typeof target.location.href === 'string'
    ? target.location.href
    : undefined;
}

function loggerFor(state) {
  return (state.target && state.target.console) || (typeof console === 'object' ? console : null);
}

function warnOnce(state, key, text) {
  if (state.warned.has(key)) {
    return;
  }
  state.warned.add(key);
  const logger = loggerFor(state);
  if (logger && typeof logger.warn === 'function') {
    logger.warn(`[mock-frontend-sdk] ${text}`);
  }
}

/**
 * Case selection (`X-Mock-Case`). Business code never writes this header: it comes from
 * `mock.config.json` (per-developer, gitignore-able) or from the debug handle, and the platform
 * matches it with an ordinary header condition. Runtime overrides live in sessionStorage so one
 * browser tab switching to `timeout-500` never changes a colleague's tab, a teammate's checkout, or
 * what any other developer's page does.
 */
const CASE_SESSION_KEY = 'mock-frontend-sdk:case';

function caseSessionStorage(state) {
  if (state.caseStorage === undefined) {
    let store = null;
    try {
      const candidate = state.target && state.target.sessionStorage;
      if (candidate && typeof candidate.getItem === 'function' && typeof candidate.setItem === 'function') {
        store = candidate;
      }
    } catch {
      // Opaque origin / storage disabled: overrides stay in memory for this page lifetime.
      store = null;
    }
    state.caseStorage = store;
  }
  return state.caseStorage;
}

function caseOverrideShape(value) {
  const input = value && typeof value === 'object' ? value : {};
  let global = '';
  try {
    global = normalizeCaseName(input.global ?? input.caseName, 'stored case');
  } catch {
    global = '';
  }
  let byEndpoint = {};
  try {
    byEndpoint = normalizeCaseMap(input.byEndpoint ?? input.cases ?? {});
  } catch {
    byEndpoint = {};
  }
  return { global, byEndpoint };
}

function readStoredCaseOverride(state) {
  const store = caseSessionStorage(state);
  if (!store) {
    return { global: '', byEndpoint: {} };
  }
  try {
    const raw = store.getItem(CASE_SESSION_KEY);
    if (!raw) {
      return { global: '', byEndpoint: {} };
    }
    return caseOverrideShape(JSON.parse(raw));
  } catch {
    warnOnce(state, 'case-storage-read', '本标签页的 Case 选择无法读取，已回退到 mock.config.json');
    return { global: '', byEndpoint: {} };
  }
}

function persistCaseOverride(state) {
  const store = caseSessionStorage(state);
  if (!store) {
    return;
  }
  try {
    const { global, byEndpoint } = state.caseOverride;
    if (!global && Object.keys(byEndpoint).length === 0) {
      if (typeof store.removeItem === 'function') {
        store.removeItem(CASE_SESSION_KEY);
      }
      return;
    }
    store.setItem(CASE_SESSION_KEY, JSON.stringify({ global, byEndpoint }));
  } catch {
    warnOnce(state, 'case-storage-write', '本标签页的 Case 选择无法持久化（隐私模式或存储已满），切换仍然即时生效');
  }
}

/** Header value for one request, or '' when no Case is selected (platform then uses its fallback). */
function caseNameFor(state, method, pathname) {
  const override = state.caseOverride || { global: '', byEndpoint: {} };
  const byEndpoint = pickCaseForRequest(override.byEndpoint, method, pathname);
  if (byEndpoint) {
    return byEndpoint;
  }
  if (override.global) {
    return override.global;
  }
  const config = state.caseConfig || { global: '', byEndpoint: {} };
  const fromConfig = pickCaseForRequest(config.byEndpoint, method, pathname);
  return fromConfig || config.global || '';
}

function requestMethodOf(input, init) {
  const raw = (init && init.method)
    || (input && typeof input === 'object' && typeof input.method === 'string' && input.method)
    || 'GET';
  return String(raw).toUpperCase();
}

/** Writes the selected Case onto an outgoing request; returns the name (or '' when unselected). */
function setCaseHeader(state, headers, method, pathname) {
  const name = caseNameFor(state, method, pathname);
  if (!name) {
    return '';
  }
  headers.set(MOCK_CASE_HEADER, name);
  state.stats.caseHeaders += 1;
  return name;
}

/** What this tab selected (override) versus what mock.config.json says (file). */
function caseSnapshot(state) {
  const override = state.caseOverride || { global: '', byEndpoint: {} };
  const config = state.caseConfig || { global: '', byEndpoint: {} };
  const hasOverride = Boolean(override.global) || Object.keys(override.byEndpoint).length > 0;
  const hasConfig = Boolean(config.global) || Object.keys(config.byEndpoint).length > 0;
  return {
    global: override.global || '',
    byEndpoint: { ...config.byEndpoint, ...override.byEndpoint },
    file: { global: config.global, byEndpoint: { ...config.byEndpoint } },
    source: hasOverride ? 'session' : (hasConfig ? 'config' : 'none')
  };
}

/**
 * Hit evidence, kept in memory for the debug panel only. Eight entries is enough to see whether the
 * Case just clicked actually answered, and it has to stay tiny because every mocked request appends to
 * it. Nothing here is persisted or sent anywhere: the platform already logged the same trace id.
 */
const RECENT_HITS_LIMIT = 8;

function headerValue(read, name) {
  if (typeof read !== 'function') {
    return '';
  }
  try {
    const value = read(name);
    return value === undefined || value === null ? '' : String(value);
  } catch {
    // Opaque responses and closed XHRs refuse header reads; a missing chip beats an exception.
    return '';
  }
}

function recordHit(state, entry) {
  if (state.uninstalled || !Array.isArray(state.recentHits)) {
    return;
  }
  state.recentHits.unshift(entry);
  if (state.recentHits.length > RECENT_HITS_LIMIT) {
    state.recentHits.length = RECENT_HITS_LIMIT;
  }
}

/** One mock answer, as the panel reads it: what the platform says it used versus what we asked for. */
function hitEntry(read, status, method, pathname, selectedCase) {
  const result = headerValue(read, 'X-Mock-Result').toUpperCase()
    || (status === 404 ? 'MISS' : '');
  return {
    at: new Date().toISOString(),
    method,
    path: pathname,
    status,
    result: result || 'HIT',
    ruleId: headerValue(read, 'X-Mock-Rule-Id'),
    mockCase: headerValue(read, MOCK_CASE_HEADER),
    selectedCase,
    matchMode: headerValue(read, 'X-Mock-Match-Mode'),
    traceId: headerValue(read, 'X-Mock-Trace-Id')
  };
}

function recordFetchHit(state, response, method, pathname, selectedCase) {
  if (!state.recentHits) {
    return;
  }
  const headers = response && response.headers;
  const read = headers && typeof headers.get === 'function'
    ? (name) => headers.get(name)
    : null;
  const status = response && typeof response.status === 'number' ? response.status : 0;
  recordHit(state, hitEntry(read, status, method, pathname, selectedCase));
}

function recordXhrHit(state, xhr, meta) {
  if (!state.recentHits || !xhr) {
    return;
  }
  const read = typeof xhr.getResponseHeader === 'function'
    ? (name) => xhr.getResponseHeader(name)
    : null;
  const status = typeof xhr.status === 'number' ? xhr.status : 0;
  recordHit(state, hitEntry(read, status, meta.method, meta.info.pathname,
    caseNameFor(state, meta.method, meta.info.pathname)));
}

/**
 * The dev-only floating panel. It is imported lazily and mounted only when this SDK instance is
 * really intercepting, so `productionStrategy:'strip'` never pulls it into a bundle and a production
 * host (dev guard) never shows a mock dial. A failure here is cosmetic and must stay that way.
 */
async function mountDebugPanel(state, handle) {
  if (state.panel || state.panelFailed || state.uninstalled) {
    return;
  }
  if (!state.local.enabled || !state.devPermission.allowed) {
    return;
  }
  if (typeof document === 'undefined' || !document.body) {
    return;
  }
  try {
    const panel = await import('./panel.js');
    if (state.uninstalled || state.panel || typeof panel.mountPanel !== 'function') {
      return;
    }
    state.panel = panel.mountPanel(handle, state);
  } catch (error) {
    state.panelFailed = true;
    warnOnce(state, 'panel-mount',
      `Mock 调试浮窗加载失败（${errorMessage(error)}），请求拦截与 Case 切换不受影响`);
  }
}

function unmountDebugPanel(state) {
  const panel = state.panel;
  state.panel = null;
  if (panel && typeof panel.unmount === 'function') {
    try {
      panel.unmount();
    } catch {
      // Already detached by the page; nothing left to clean.
    }
  }
}

const DEBUG_GLOBAL = '__mock';
const FALLBACK_DEBUG_GLOBAL = '__mockPlatform';

/**
 * `window.__mock` is the human-facing switch: `case()` reads the current selection,
 * `case('timeout-500')` switches every mocked interface for this tab, `case('POST /api/pay',
 * 'slow')` pins one interface, `clear()` falls back to mock.config.json. Only the real SDK creates
 * it, so a stripped production bundle has nothing to click and no debug entry point to find.
 */
function exposeDebugApi(state, handle) {
  const target = state.target;
  if (!target || typeof target !== 'object') {
    return;
  }
  const previous = target[DEBUG_GLOBAL];
  const taken = Boolean(previous) && typeof previous === 'object' && !previous.__mockHandle;
  if (taken) {
    warnOnce(state, 'debug-global-taken',
      'window.__mock 已被应用自己占用，SDK 调试入口改用 window.__mockPlatform，不覆盖业务全局变量');
  }
  const name = taken ? FALLBACK_DEBUG_GLOBAL : DEBUG_GLOBAL;
  const api = {
    version: SDK_VERSION,
    __mockHandle: handle,
    case: (...args) => (args.length === 0 ? caseSnapshot(state) : handle.setCase(...args)),
    clear: () => handle.clearCases(),
    env: (envCode) => (envCode === undefined ? state.local.envCode : handle.setEnv(envCode)),
    project: (projectCode) => (
      projectCode === undefined ? state.local.projectCode : handle.setProject(projectCode)),
    status: () => handle.getStatus(),
    refresh: () => handle.refresh(),
    /** What the platform offers for this environment, and the last few answers this tab got. */
    interfaces: () => handle.getInterfaces(),
    hits: () => handle.recentHits(),
    /** `panel(false)` hides the floating widget for this tab; `panel(true)` brings it back. */
    panel: (visible) => {
      if (visible === undefined) {
        return Boolean(state.panel);
      }
      if (visible) {
        state.panelFailed = false;
        mountDebugPanel(state, handle);
      } else {
        unmountDebugPanel(state);
      }
      return Boolean(state.panel);
    },
    handle
  };
  try {
    Object.defineProperty(target, name, { value: api, configurable: true, writable: true });
  } catch {
    target[name] = api;
  }
}

/** Local whitelist is only authoritative while the platform has not disabled mock for us. */
function applyLocalConfig(state) {
  const { paths, patterns } = splitPaths(state.local.paths);
  const enabled = state.local.enabled && !state.platformDisabled && state.devPermission.allowed;
  state.active = { enabled, paths, patterns };
  state.lastSource = state.platformDisabled ? 'platform-disabled' : 'local';
}

function shouldMockPath(state, pathname) {
  if (state.uninstalled || !state.installed || !state.active.enabled) {
    return false;
  }
  return isMockedPath(pathname, {
    paths: state.active.paths,
    patterns: state.active.patterns,
    excludePaths: state.local.excludePaths
  });
}

function errorMessage(error) {
  return error && error.message ? error.message : String(error);
}

function requestOrigin(info) {
  if (!info || !info.url || typeof info.url.origin !== 'string') {
    return '';
  }
  return info.url.origin;
}

function isMockMissResponse(response) {
  if (!response) {
    return false;
  }
  if (response.status === 404) {
    return true;
  }
  const headers = response.headers;
  if (!headers || typeof headers.get !== 'function') {
    return false;
  }
  try {
    return String(headers.get('X-Mock-Result') || '').toUpperCase() === 'MISS';
  } catch {
    return false;
  }
}

function isMockMissXhr(xhr) {
  if (!xhr) {
    return false;
  }
  if (xhr.status === 404) {
    return true;
  }
  if (typeof xhr.getResponseHeader !== 'function') {
    return false;
  }
  try {
    return String(xhr.getResponseHeader('X-Mock-Result') || '').toUpperCase() === 'MISS';
  } catch {
    return false;
  }
}

/** Waits (bounded) for the first platform config so first-screen traffic is not misrouted. */
function whenConfigSettled(state) {
  if (!state.firstRefreshPending || !state.local.waitForPlatform) {
    return Promise.resolve();
  }
  const timeoutMs = state.local.readyTimeoutMs;
  if (!timeoutMs) {
    return state.readyPromise || Promise.resolve();
  }
  const setTimeoutFn = state.setTimeoutFn || (typeof setTimeout === 'function' ? setTimeout : null);
  if (!setTimeoutFn) {
    return state.readyPromise || Promise.resolve();
  }
  return new Promise((resolve) => {
    let done = false;
    const finish = () => {
      if (done) {
        return;
      }
      done = true;
      resolve();
    };
    const timer = setTimeoutFn(finish, timeoutMs);
    if (timer && typeof timer.unref === 'function') {
      timer.unref();
    }
    (state.readyPromise || Promise.resolve()).then(() => {
      finish();
      const clearTimeoutFn = state.clearTimeoutFn || (typeof clearTimeout === 'function' ? clearTimeout : null);
      if (clearTimeoutFn) {
        clearTimeoutFn(timer);
      }
    }, finish);
  });
}

async function refreshConfig(state) {
  if (state.uninstalled) {
    return null;
  }
  if (!state.local.enabled || !state.devPermission.allowed) {
    // Interception is off for local reasons, but a previous platform "disabled" answer stays latched:
    // re-enabling locally must not silently resurrect the whitelist either (see clearPlatformLock).
    applyLocalConfig(state);
    return null;
  }
  if (typeof state.nativeFetch !== 'function') {
    applyLocalConfig(state);
    return null;
  }
  const url = buildConfigUrl(state.local);
  const headers = { Accept: 'application/json' };
  if (state.local.configToken) {
    headers['X-Mock-Client-Token'] = state.local.configToken;
  }
  try {
    const response = await state.nativeFetch.call(state.target, url, {
      method: 'GET',
      headers,
      cache: 'no-store'
    });
    if (!response || !response.ok) {
      throw new Error(`HTTP ${response ? response.status : 'NO_RESPONSE'}`);
    }
    const data = await response.json();
    if (!data || typeof data !== 'object' || typeof data.enabled !== 'boolean') {
      throw new Error('平台下发配置缺少 enabled 字段');
    }
    state.platformDisabled = data.enabled !== true;
    if (state.platformDisabled) {
      // A disabled answer is authoritative: never resurrect the local whitelist afterwards.
      state.active = { enabled: false, paths: [], patterns: [] };
      state.interfaces = [];
      state.lastSource = 'platform-disabled';
      warnOnce(state, 'disabled',
        '平台返回 enabled=false（生产环境或已停用），SDK 已锁定关闭且不会回退本地 paths');
    } else {
      state.active = {
        enabled: true,
        paths: normalizePathList(data.paths),
        patterns: normalizePathList(data.patterns)
      };
      // The panel's switch list comes from the platform; the local file only carries the selection.
      state.interfaces = normalizeInterfaces(data.interfaces);
      if (state.devPermission.allowed) {
        mountDebugPanel(state, state.handle);
      }
      state.lastSource = 'platform';
    }
    state.lastError = null;
    state.lastRefreshAt = new Date().toISOString();
    return data;
  } catch (error) {
    state.lastError = errorMessage(error);
    state.lastRefreshAt = new Date().toISOString();
    if (state.platformDisabled) {
      state.active = { enabled: false, paths: [], patterns: [] };
      state.interfaces = [];
      state.lastSource = 'platform-disabled';
      warnOnce(state, 'disabled-fallback',
        `平台配置拉取失败（${state.lastError}），但此前已收到 enabled=false：保持关闭，不使用本地 paths`);
    } else {
      // Offline platform: the local whitelist is the documented dev-time fallback.
      applyLocalConfig(state);
      state.lastSource = 'local';
      warnOnce(state, `refresh:${state.lastError}`,
        `平台配置拉取失败（${state.lastError}），已回退本地 paths；平台恢复后自动重来`);
    }
    return null;
  } finally {
    state.firstRefreshPending = false;
  }
}

function clearRefreshTimer(state) {
  if (state.timer !== null && state.timer !== undefined) {
    const clear = state.clearIntervalFn || globalThis.clearInterval;
    clear.call(state.target, state.timer);
    state.timer = null;
  }
}

function scheduleRefresh(state) {
  clearRefreshTimer(state);
  // The platform's "this project/environment is not mocked" answer is sticky: only a *successful*
  // refresh may lift it. Clearing it here would let a local config edit (or setEnv) fall back to the
  // local whitelist while the platform is unreachable, which is precisely the hijack path the latch
  // exists to close. `handle.clearPlatformLock()` is the deliberate way to forget it.
  state.warned.delete('disabled');
  state.warned.delete('disabled-fallback');
  const canRefresh = !state.uninstalled && state.installed && state.local.enabled
    && state.local.refreshIntervalMs > 0 && typeof state.nativeFetch === 'function'
    && state.devPermission.allowed;
  if (!canRefresh) {
    state.firstRefreshPending = false;
    applyLocalConfig(state);
    state.readyPromise = Promise.resolve(null);
    return;
  }
  state.firstRefreshPending = true;
  state.readyPromise = refreshConfig(state);
  const setIntervalFn = state.setIntervalFn || globalThis.setInterval;
  state.timer = setIntervalFn.call(state.target, () => {
    refreshConfig(state);
  }, state.local.refreshIntervalMs);
  if (state.timer && typeof state.timer.unref === 'function') {
    state.timer.unref();
  }
}

function extractRawUrl(input) {
  if (typeof input === 'string') {
    return input;
  }
  if (input && typeof input === 'object' && typeof input.url === 'string') {
    return input.url;
  }
  return String(input);
}

function resolveInfo(state, rawUrl) {
  try {
    return resolveRequestUrl(String(rawUrl), locationHref(state.target));
  } catch {
    return null;
  }
}

/** Same-origin rule + whitelist/pattern match + not already rewritten. */
function matchesMockRequest(state, info) {
  if (!info || !info.pathname) {
    return false;
  }
  if (isAlreadyMockedPath(info.pathname)) {
    return false;
  }
  if (!shouldMockPath(state, info.pathname)) {
    return false;
  }
  if (!isRewritableOrigin(state.local, state.pageOrigin, requestOrigin(info))) {
    state.stats.crossOriginSkipped += 1;
    warnOnce(state, 'cross-origin',
      `跨域绝对地址不会被改写（${requestOrigin(info)}）：只拦截同源请求，`
      + '确有需要请把 origin 加进 allowedOrigins');
    return false;
  }
  return true;
}

function allowOutgoingHeader(state, name) {
  if (state.local.forwardSensitiveHeaders) {
    return true;
  }
  if (!isSensitiveHeader(name)) {
    return true;
  }
  state.stats.sensitiveHeadersStripped += 1;
  return false;
}

function createFetchWrapper(state) {
  const nativeFetch = state.nativeFetch;
  return async function mockClientFetch(input, init) {
    if (state.uninstalled || !state.installed) {
      return nativeFetch.apply(this, arguments);
    }
    const info = resolveInfo(state, extractRawUrl(input));
    if (!info) {
      return nativeFetch.apply(this, arguments);
    }
    await whenConfigSettled(state);
    if (!matchesMockRequest(state, info)) {
      return nativeFetch.apply(this, arguments);
    }

    const mockUrl = buildMockPath(state.local.projectCode, info.pathname, info.search);
    const fallbackEnabled = state.local.fallbackOn404;
    const RequestCtor = state.target.Request
      || (typeof Request === 'function' ? Request : null);
    const HeadersCtor = state.target.Headers
      || (typeof Headers === 'function' ? Headers : null);
    const isRequestInput = input && typeof input === 'object' && typeof input.url === 'string';
    state.stats.rewritten += 1;

    if (!isRequestInput || !RequestCtor || !HeadersCtor) {
      const headers = new HeadersCtor(init && init.headers ? init.headers : undefined);
      if (typeof headers.delete === 'function') {
        for (const name of headerNamesFromInit(init && init.headers)) {
          if (!allowOutgoingHeader(state, name)) {
            headers.delete(name);
          }
        }
      }
      headers.set(MOCK_ENV_HEADER, state.local.envCode);
      const method = requestMethodOf(input, init);
      const selectedCase = setCaseHeader(state, headers, method, info.pathname);
      const mockInit = { ...(init || {}), headers };
      const response = await nativeFetch.call(this, mockUrl, mockInit);
      recordFetchHit(state, response, method, info.pathname, selectedCase);
      if (fallbackEnabled && isMockMissResponse(response)) {
        state.stats.fallbacks += 1;
        return nativeFetch.call(this, input, init);
      }
      return response;
    }

    const source = init ? new RequestCtor(input, init) : input;
    const fallbackRequest = fallbackEnabled && typeof source.clone === 'function'
      ? source.clone()
      : null;
    const mockBase = locationHref(state.target) || 'http://localhost/';
    const mockRequest = new RequestCtor(new URL(mockUrl, mockBase).href, source);
    if (mockRequest.headers && typeof mockRequest.headers.delete === 'function') {
      for (const name of headerNamesFromRequest(mockRequest)) {
        if (!allowOutgoingHeader(state, name)) {
          mockRequest.headers.delete(name);
        }
      }
    }
    mockRequest.headers.set(MOCK_ENV_HEADER, state.local.envCode);
    const requestMethod = mockRequest.method || requestMethodOf(input, init);
    const selectedCase = setCaseHeader(state, mockRequest.headers, requestMethod, info.pathname);
    const response = await nativeFetch.call(this, mockRequest);
    recordFetchHit(state, response, requestMethod, info.pathname, selectedCase);
    if (fallbackEnabled && isMockMissResponse(response)) {
      if (fallbackRequest) {
        state.stats.fallbacks += 1;
        return nativeFetch.call(this, fallbackRequest);
      }
      state.stats.fallbacks += 1;
      return nativeFetch.call(this, input, init);
    }
    if (fallbackRequest && !isMockMissResponse(response)
        && fallbackRequest.body && typeof fallbackRequest.body.cancel === 'function') {
      fallbackRequest.body.cancel().catch(() => {});
    }
    return response;
  };
}

function headerNamesFromInit(headers) {
  if (!headers) {
    return [];
  }
  if (headers instanceof globalThis.Headers || typeof headers.forEach === 'function') {
    const names = [];
    try {
      headers.forEach((_value, name) => names.push(name));
    } catch {
      // Non-iterable header container; nothing to strip.
    }
    return names;
  }
  return Object.keys(headers);
}

function headerNamesFromRequest(request) {
  const names = [];
  if (request.headers && typeof request.headers.forEach === 'function') {
    try {
      request.headers.forEach((_value, name) => names.push(name));
    } catch {
      return [];
    }
  }
  return names;
}

function createXhrWrapper(state, NativeXHR) {
  const nativeProto = NativeXHR.prototype;
  const nativeOpen = nativeProto.open;
  const nativeSend = nativeProto.send;
  const nativeSetRequestHeader = nativeProto.setRequestHeader;
  const nativeOverrideMimeType = typeof nativeProto.overrideMimeType === 'function'
    ? nativeProto.overrideMimeType
    : null;
  const nativeAddEventListener = typeof nativeProto.addEventListener === 'function'
    ? nativeProto.addEventListener
    : null;
  if (!nativeOpen || !nativeSend || !nativeSetRequestHeader || !nativeAddEventListener) {
    return null;
  }

  return class MockXMLHttpRequest extends NativeXHR {
    constructor() {
      super();
      this._mockEventHandlers = Object.create(null);
      this._mockListeners = Object.create(null);
      this._mockMeta = null;
      for (const type of XHR_EVENT_TYPES) {
        Object.defineProperty(this, `on${type}`, {
          configurable: true,
          enumerable: true,
          get: () => this._mockEventHandlers[type] ?? null,
          set: (handler) => {
            this._mockEventHandlers[type] = typeof handler === 'function' ? handler : null;
          }
        });
        nativeAddEventListener.call(this, type, (event) => {
          this._handleMockNativeEvent(type, event);
        });
      }
    }

    addEventListener(type, listener, options) {
      if (typeof listener !== 'function'
          && (!listener || typeof listener.handleEvent !== 'function')) {
        return;
      }
      const list = this._mockListeners[type] || (this._mockListeners[type] = []);
      if (list.some((entry) => entry.listener === listener)) {
        return;
      }
      list.push({
        listener,
        once: Boolean(options && typeof options === 'object' && options.once)
      });
    }

    removeEventListener(type, listener) {
      const list = this._mockListeners[type];
      if (!list) {
        return;
      }
      const index = list.findIndex((entry) => entry.listener === listener);
      if (index >= 0) {
        list.splice(index, 1);
      }
    }

    _dispatchMockEvent(type, event) {
      const handler = this._mockEventHandlers[type];
      if (typeof handler === 'function') {
        handler.call(this, event);
      }
      const list = this._mockListeners[type];
      if (!list) {
        return;
      }
      for (const entry of [...list]) {
        if (entry.once) {
          this.removeEventListener(type, entry.listener);
        }
        if (typeof entry.listener === 'function') {
          entry.listener.call(this, event);
        } else {
          entry.listener.handleEvent(event);
        }
      }
    }

    _handleMockNativeEvent(type, event) {
      const meta = this._mockMeta;
      if (meta && meta.matched && !meta.hitRecorded && meta.info
          && this.readyState === 4 && (type === 'loadend' || type === 'load')) {
        meta.hitRecorded = true;
        recordXhrHit(state, this, meta);
      }
      if (meta && meta.matched && meta.fallback && !meta.retried && meta.asyncFlag !== false) {
        if (this.readyState >= 2 && isMockMissXhr(this)) {
          this._retryRealRequest(meta);
          return;
        }
        if (this.readyState >= 2) {
          meta.decisionMade = true;
        } else if (!meta.decisionMade) {
          // Hide early mock lifecycle events until we know whether this response is a miss.
          return;
        }
      }
      this._dispatchMockEvent(type, event);
    }

    _applyNativeHeaders(meta) {
      for (const [name, value] of meta.headers) {
        if (allowOutgoingHeader(state, name)) {
          nativeSetRequestHeader.call(this, name, value);
        }
      }
    }

    _openMockRequest(meta) {
      const args = [
        meta.method,
        buildMockPath(state.local.projectCode, meta.info.pathname, meta.info.search),
        meta.asyncFlag
      ];
      if (meta.user !== undefined) {
        args.push(meta.user);
      }
      if (meta.password !== undefined) {
        args.push(meta.password);
      }
      nativeOpen.apply(this, args);
      if (meta.mimeType && nativeOverrideMimeType) {
        nativeOverrideMimeType.call(this, meta.mimeType);
      }
      this._applyNativeHeaders(meta);
      nativeSetRequestHeader.call(this, MOCK_ENV_HEADER, state.local.envCode);
      const caseName = caseNameFor(state, meta.method, meta.info.pathname);
      if (caseName) {
        nativeSetRequestHeader.call(this, MOCK_CASE_HEADER, caseName);
        state.stats.caseHeaders += 1;
      }
      meta.matched = true;
    }

    _openRealRequest(meta) {
      const args = [meta.method, meta.originalUrl, meta.asyncFlag];
      if (meta.user !== undefined) {
        args.push(meta.user);
      }
      if (meta.password !== undefined) {
        args.push(meta.password);
      }
      nativeOpen.apply(this, args);
      if (meta.mimeType && nativeOverrideMimeType) {
        nativeOverrideMimeType.call(this, meta.mimeType);
      }
      for (const [name, value] of meta.headers) {
        nativeSetRequestHeader.call(this, name, value);
      }
      meta.matched = false;
    }

    _retryRealRequest(meta) {
      if (meta.retried) {
        return;
      }
      meta.retried = true;
      meta.decisionMade = true;
      const responseType = this.responseType;
      const timeout = this.timeout;
      const withCredentials = this.withCredentials;
      this._openRealRequest(meta);
      try {
        this.responseType = responseType;
        this.timeout = timeout;
        this.withCredentials = withCredentials;
      } catch {
        // Some engines reject setting responseType on reopened sync requests; status still works.
      }
      state.stats.fallbacks += 1;
      nativeSend.call(this, meta.body);
    }

    open(method, url, async = true, user, password) {
      const info = resolveInfo(state, url);
      this._mockMeta = {
        info,
        matched: false,
        method,
        originalUrl: url,
        asyncFlag: arguments.length >= 3 ? async !== false : true,
        user,
        password,
        headers: [],
        mimeType: null,
        body: undefined,
        fallback: false,
        retried: false,
        hitRecorded: false,
        decisionMade: false
      };
      // Open natively with the original URL first; send() reopens with the mock URL when the
      // whitelist (possibly just refreshed from the platform) says so.
      return nativeOpen.apply(this, arguments);
    }

    setRequestHeader(name, value) {
      const meta = this._mockMeta;
      if (meta) {
        meta.headers.push([name, value]);
      }
      // Apply immediately so pass-through traffic behaves exactly like the native XHR. When the
      // request turns out to be mocked, send() reopens it and replays only the allowed headers.
      return nativeSetRequestHeader.call(this, name, value);
    }

    overrideMimeType(mime) {
      const meta = this._mockMeta;
      if (meta) {
        meta.mimeType = mime;
      }
      if (nativeOverrideMimeType) {
        return nativeOverrideMimeType.call(this, mime);
      }
    }

    send(body) {
      const meta = this._mockMeta;
      if (!meta || !meta.info) {
        return nativeSend.call(this, body);
      }
      meta.body = body;
      const shouldRewrite = state.installed && !state.uninstalled
        && matchesMockRequest(state, meta.info);
      if (!shouldRewrite) {
        nativeSend.call(this, body);
        return undefined;
      }
      meta.fallback = Boolean(state.local.fallbackOn404);
      if (state.firstRefreshPending && meta.asyncFlag !== false
          && state.local.waitForPlatform && state.local.refreshIntervalMs > 0) {
        whenConfigSettled(state).then(() => {
          // The platform whitelist may have arrived while waiting; decide with the fresh config.
          if (!matchesMockRequest(state, meta.info)) {
            nativeSend.call(this, meta.body);
            return;
          }
          this._openMockRequest(meta);
          state.stats.rewritten += 1;
          nativeSend.call(this, meta.body);
        });
        return undefined;
      }
      this._openMockRequest(meta);
      state.stats.rewritten += 1;
      nativeSend.call(this, body);
      if (meta.fallback && meta.asyncFlag === false && isMockMissXhr(this) && !meta.retried) {
        this._retryRealRequest(meta);
      }
      return undefined;
    }
  };
}

function refreshDevPermission(state) {
  state.devPermission = resolveDevPermission(state.local, {
    location: state.target.location,
    devBuildFlag: state.devBuildFlag
  });
  state.pageOrigin = pageOrigin(state.target.location);
  return state.devPermission;
}

function detachWrappers(state) {
  const target = state.target;
  if (state.fetchWrapper && target.fetch === state.fetchWrapper) {
    target.fetch = state.originalFetch;
  }
  if (state.xhrWrapper && target.XMLHttpRequest === state.xhrWrapper) {
    target.XMLHttpRequest = state.nativeXhr;
  }
  state.fetchWrapper = null;
  state.xhrWrapper = null;
  state.installed = false;
}

function attachWrappers(state) {
  const target = state.target;
  if (state.installed) {
    return;
  }
  if (state.nativeFetch) {
    state.fetchWrapper = createFetchWrapper(state);
    target.fetch = state.fetchWrapper;
  }
  if (state.nativeXhr) {
    state.xhrWrapper = createXhrWrapper(state, state.nativeXhr);
    if (state.xhrWrapper) {
      target.XMLHttpRequest = state.xhrWrapper;
    }
  }
  state.installed = Boolean(state.fetchWrapper || state.xhrWrapper);
}

function applyConfigToState(state, normalized) {
  state.local = normalized;
  // The file is the fallback; whatever this tab clicked wins until it is cleared.
  state.caseConfig = { global: normalized.caseName, byEndpoint: normalized.cases };
  clearRefreshTimer(state);
  refreshDevPermission(state);
  applyLocalConfig(state);
  // The panel is part of the interception, not a separate feature: no interception, no widget.
  if (!state.local.enabled || !state.devPermission.allowed) {
    unmountDebugPanel(state);
  }
}

/**
 * Installs the browser mock client once, as early as possible in app startup.
 *
 * Intercepts fetch and XMLHttpRequest; matched same-origin requests are rewritten to
 * `/mock/{projectCode}{path}` with `X-Mock-Env`. Unmatched, excluded, cross-origin or blocked
 * requests pass through untouched. Platform config is refreshed when refreshIntervalMs > 0; a
 * platform `enabled:false` latches the SDK off and network failures never resurrect local paths.
 * Calling it again updates config and reuses the existing wrappers (no double wrapping).
 */
export function installMockClient(rawConfig, options = {}) {
  const target = options.target || globalThis;
  const existing = target[STATE_KEY] || moduleStates.get(target);
  if (existing && !existing.uninstalled) {
    existing.handle.updateConfig(rawConfig);
    return existing.handle;
  }

  const normalized = validateConfig(rawConfig);
  const caseConfig = {
    global: normalized.caseName,
    byEndpoint: normalized.cases
  };
  const rawFetch = typeof target.fetch === 'function' ? target.fetch : null;
  const state = {
    target,
    local: normalized,
    active: { enabled: false, paths: [], patterns: [] },
    interfaces: [],
    recentHits: [],
    panel: null,
    panelFailed: false,
    handle: null,
    lastSource: 'local',
    lastError: null,
    lastRefreshAt: null,
    platformDisabled: false,
    firstRefreshPending: false,
    readyPromise: Promise.resolve(null),
    devBuildFlag: options.devBuildFlag,
    devPermission: { allowed: true, reason: 'pending' },
    pageOrigin: '',
    installed: false,
    uninstalled: false,
    timer: null,
    warned: new Set(),
    stats: {
      rewritten: 0,
      fallbacks: 0,
      crossOriginSkipped: 0,
      sensitiveHeadersStripped: 0,
      caseHeaders: 0
    },
    caseConfig,
    caseOverride: { global: '', byEndpoint: {} },
    caseStorage: undefined,
    originalFetch: rawFetch,
    nativeFetch: rawFetch ? rawFetch.bind(target) : null,
    nativeXhr: typeof target.XMLHttpRequest === 'function' ? target.XMLHttpRequest : null,
    fetchWrapper: null,
    xhrWrapper: null,
    setIntervalFn: typeof target.setInterval === 'function' ? target.setInterval : null,
    clearIntervalFn: typeof target.clearInterval === 'function' ? target.clearInterval : null,
    setTimeoutFn: typeof target.setTimeout === 'function' ? target.setTimeout : null,
    clearTimeoutFn: typeof target.clearTimeout === 'function' ? target.clearTimeout : null
  };
  refreshDevPermission(state);
  // A reload keeps this tab's Case selection; other tabs and other people keep the file's value.
  state.caseOverride = readStoredCaseOverride(state);

  if (normalized.enabled && !state.devPermission.allowed) {
    warnOnce(state, `blocked:${state.devPermission.reason}`, state.devPermission.reason);
  }
  if (normalized.enabled && state.devPermission.allowed && !normalized.devGuards) {
    warnOnce(state, 'guards-off',
      'devGuards=false：已关闭开发环境守卫，SDK 会在任意 origin 拦截，请确认不会打进生产');
  }
  if (normalized.enabled && state.devPermission.allowed) {
    attachWrappers(state);
  }

  const handle = {
    version: SDK_VERSION,
    config: () => ({ ...state.local }),
    refresh: () => refreshConfig(state),
    /**
     * Deliberately forget the platform's last `enabled:false` answer and fall back to the local
     * whitelist until the platform answers again. Only for an operator who means it: the latch is what
     * keeps a dead or misconfigured platform from hijacking real traffic, so this is never automatic.
     */
    clearPlatformLock: () => {
      if (!state.platformDisabled) {
        return false;
      }
      state.platformDisabled = false;
      state.warned.delete('disabled');
      state.warned.delete('disabled-fallback');
      scheduleRefresh(state);
      return true;
    },
    /** Switch environment live (no dev server restart): re-pulls platform paths for the new env. */
    setEnv: (envCode) => {
      const next = normalizeConfig({ ...state.local, envCode: String(envCode || '').trim() });
      validateConfig(next);
      applyConfigToState(state, next);
      scheduleRefresh(state);
      return handle.getStatus();
    },
    /** Switch project live, mirroring setEnv, for single-SPA multi-project setups. */
    setProject: (projectCode) => {
      const next = normalizeConfig({ ...state.local, projectCode: String(projectCode || '').trim() });
      validateConfig(next);
      applyConfigToState(state, next);
      scheduleRefresh(state);
      return handle.getStatus();
    },
    /**
     * Case selection for this browser tab only — never for the project, never for a teammate.
     * `setCase('timeout-500')` picks one for every mocked interface, `setCase('POST /api/pay',
     * 'timeout-500')` pins a single one, and `null`/`''` clears that entry so mock.config.json
     * applies again. Persisted in sessionStorage; the next request carries `X-Mock-Case`.
     */
    setCase: (keyOrName, maybeName) => {
      const perEndpoint = maybeName !== undefined;
      if (perEndpoint) {
        const routeKey = normalizeCaseKey(keyOrName);
        if (!routeKey) {
          throw new Error('setCase(methodPath, name): 接口键不能为空，例如 "POST /api/pay"');
        }
        const name = normalizeCaseName(maybeName, `setCase("${routeKey}")`);
        if (name) {
          state.caseOverride.byEndpoint[routeKey] = name;
        } else {
          delete state.caseOverride.byEndpoint[routeKey];
        }
      } else {
        state.caseOverride.global = normalizeCaseName(keyOrName, 'setCase');
      }
      persistCaseOverride(state);
      return handle.getCase();
    },
    /** Active selection: `global`/`byEndpoint` are what requests use, `file` is the fallback. */
    getCase: () => caseSnapshot(state),
    clearCases: () => {
      state.caseOverride = { global: '', byEndpoint: {} };
      persistCaseOverride(state);
      return caseSnapshot(state);
    },
    /** Which Case would this request get? Read-only helper for the debug panel and tests. */
    caseFor: (pathname, method = 'GET') => {
      const info = resolveInfo(state, pathname);
      return caseNameFor(state, String(method).toUpperCase(), info ? info.pathname : pathname);
    },
    /**
     * Case catalogue the platform offers for this project/env, grouped by method+path. Empty until the
     * first successful config refresh — the local file deliberately carries the selection, not the list.
     */
    getInterfaces: () => (state.interfaces || []).map((iface) => ({
      ...iface,
      cases: (iface.cases || []).map((mockCase) => ({
        ...mockCase,
        conditions: (mockCase.conditions || []).map((condition) => ({ ...condition }))
      }))
    })),
    /** Last few mock answers this tab saw, newest first, read from the platform's evidence headers. */
    recentHits: () => (state.recentHits || []).map((hit) => ({ ...hit })),
    /**
     * Case catalogue the platform offers for this project/env, grouped by method+path. Empty until the
     * first successful config refresh — the local file deliberately carries the selection, not the list.
     */
    getInterfaces: () => (state.interfaces || []).map((iface) => ({
      ...iface,
      cases: (iface.cases || []).map((mockCase) => ({
        ...mockCase,
        conditions: (mockCase.conditions || []).map((condition) => ({ ...condition }))
      }))
    })),
    /** Last few mock answers this tab saw, newest first, read from the platform's evidence headers. */
    recentHits: () => (state.recentHits || []).map((hit) => ({ ...hit })),
    getStatus: () => ({
      version: SDK_VERSION,
      installed: state.installed,
      uninstalled: state.uninstalled,
      enabled: state.active.enabled,
      requestedEnabled: state.local.enabled,
      blockedReason: state.devPermission.allowed ? null : state.devPermission.reason,
      devReason: state.devPermission.reason,
      host: state.devPermission.host || null,
      source: state.lastSource,
      paths: [...state.active.paths],
      patterns: [...state.active.patterns],
      excludePaths: [...state.local.excludePaths],
      projectCode: state.local.projectCode,
      envCode: state.local.envCode,
      caseSelection: caseSnapshot(state),
      platformBase: state.local.platformBase,
      refreshIntervalMs: state.local.refreshIntervalMs,
      fallbackOn404: state.local.fallbackOn404,
      devGuards: state.local.devGuards,
      platformDisabled: state.platformDisabled,
      pendingFirstRefresh: state.firstRefreshPending,
      lastError: state.lastError,
      lastRefreshAt: state.lastRefreshAt,
      stats: { ...state.stats }
    }),
    updateConfig: (nextConfig) => {
      const next = validateConfig(nextConfig);
      applyConfigToState(state, next);
      if (next.enabled && state.devPermission.allowed) {
        attachWrappers(state);
      } else if (!next.enabled || !state.devPermission.allowed) {
        detachWrappers(state);
        if (next.enabled && !state.devPermission.allowed) {
          warnOnce(state, `blocked:${state.devPermission.reason}`, state.devPermission.reason);
        }
      }
      scheduleRefresh(state);
      return handle;
    },
    uninstall: () => {
      if (state.uninstalled) {
        return;
      }
      state.uninstalled = true;
      clearRefreshTimer(state);
      unmountDebugPanel(state);
      // The panel is gone, so its data is dead weight; a re-install starts from a clean slate.
      state.recentHits = [];
      state.interfaces = [];
      detachWrappers(state);
      for (const name of [DEBUG_GLOBAL, FALLBACK_DEBUG_GLOBAL]) {
        const value = target[name];
        if (value && typeof value === 'object' && value.__mockHandle === handle) {
          try {
            delete target[name];
          } catch {
            target[name] = undefined;
          }
        }
      }
      try {
        delete target[STATE_KEY];
      } catch {
        // Ignore non-configurable targets; moduleStates still prevents double wrapping.
      }
      moduleStates.delete(target);
    },
    get ready() {
      return state.readyPromise;
    }
  };
  state.handle = handle;
  exposeDebugApi(state, handle);
  applyLocalConfig(state);
  if (state.local.enabled && state.devPermission.allowed) {
    // Fires even before the platform answers: the widget then shows *why* mock is still inactive.
    mountDebugPanel(state, handle);
  }
  moduleStates.set(target, state);
  try {
    Object.defineProperty(target, STATE_KEY, {
      value: state,
      configurable: true,
      enumerable: false,
      writable: true
    });
  } catch {
    // A frozen target still works within this module instance via moduleStates.
  }
  scheduleRefresh(state);
  return handle;
}

export { normalizeConfig, validateConfig, buildConfigUrl } from './config.js';
export { isMockedPath, pathMatches, splitPaths } from './matcher.js';
export default installMockClient;
