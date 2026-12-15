import {
  buildConfigUrl,
  buildMockPath,
  normalizePathList,
  validateConfig
} from './config.js';
import {
  isAlreadyMockedPath,
  isMockedPath,
  resolveRequestUrl,
  splitPaths
} from './matcher.js';

const STATE_KEY = Symbol.for('mock-platform.frontend-sdk.state');
const XHR_EVENT_TYPES = [
  'readystatechange', 'loadstart', 'progress', 'abort', 'error', 'load', 'timeout', 'loadend'
];
const moduleStates = new WeakMap();

function locationHref(target) {
  return target.location && typeof target.location.href === 'string'
    ? target.location.href
    : undefined;
}

function applyLocalConfig(state) {
  const { paths, patterns } = splitPaths(state.local.paths);
  state.active = {
    enabled: state.local.enabled,
    paths,
    patterns
  };
  state.lastSource = 'local';
}

function shouldMockPath(state, pathname) {
  if (state.uninstalled || !state.active.enabled) {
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

async function refreshConfig(state) {
  if (state.uninstalled) {
    return null;
  }
  if (!state.local.enabled) {
    applyLocalConfig(state);
    return null;
  }
  if (typeof state.nativeFetch !== 'function') {
    applyLocalConfig(state);
    return null;
  }
  const url = buildConfigUrl(state.local);
  try {
    const response = await state.nativeFetch.call(state.target, url, {
      method: 'GET',
      headers: { Accept: 'application/json' },
      cache: 'no-store'
    });
    if (!response || !response.ok) {
      throw new Error(`HTTP ${response ? response.status : 'NO_RESPONSE'}`);
    }
    const data = await response.json();
    if (!data || typeof data !== 'object' || typeof data.enabled !== 'boolean') {
      throw new Error('平台下发配置缺少 enabled 字段');
    }
    state.active = {
      enabled: state.local.enabled && data.enabled === true,
      paths: normalizePathList(data.paths),
      patterns: normalizePathList(data.patterns)
    };
    state.lastSource = 'platform';
    state.lastError = null;
    return data;
  } catch (error) {
    // The local whitelist is the explicit offline fallback when the platform is unreachable.
    applyLocalConfig(state);
    state.lastSource = 'local';
    state.lastError = errorMessage(error);
    return null;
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
  if (state.uninstalled || !state.local.enabled || state.local.refreshIntervalMs <= 0
      || typeof state.nativeFetch !== 'function') {
    applyLocalConfig(state);
    state.ready = Promise.resolve(null);
    return;
  }
  state.ready = refreshConfig(state);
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

function createFetchWrapper(state) {
  const nativeFetch = state.nativeFetch;
  return async function mockClientFetch(input, init) {
    if (state.uninstalled || !state.active.enabled) {
      return nativeFetch.apply(this, arguments);
    }
    let info;
    try {
      info = resolveRequestUrl(extractRawUrl(input), locationHref(state.target));
    } catch {
      return nativeFetch.apply(this, arguments);
    }
    if (isAlreadyMockedPath(info.pathname) || !shouldMockPath(state, info.pathname)) {
      return nativeFetch.apply(this, arguments);
    }

    const mockUrl = buildMockPath(state.local.projectCode, info.pathname, info.search);
    const fallbackOn404 = state.local.fallbackOn404;
    const RequestCtor = state.target.Request
      || (typeof Request === 'function' ? Request : null);
    const HeadersCtor = state.target.Headers
      || (typeof Headers === 'function' ? Headers : null);
    const isRequestInput = input && typeof input === 'object' && typeof input.url === 'string';

    if (!isRequestInput || !RequestCtor || !HeadersCtor) {
      const headers = new HeadersCtor(init && init.headers ? init.headers : undefined);
      headers.set('X-Mock-Env', state.local.envCode);
      const mockInit = { ...(init || {}), headers };
      const response = await nativeFetch.call(this, mockUrl, mockInit);
      if (fallbackOn404 && response && response.status === 404) {
        return nativeFetch.call(this, input, init);
      }
      return response;
    }

    const source = init ? new RequestCtor(input, init) : input;
    const fallbackRequest = fallbackOn404 && typeof source.clone === 'function'
      ? source.clone()
      : null;
    const mockBase = locationHref(state.target) || 'http://localhost/';
    const mockRequest = new RequestCtor(new URL(mockUrl, mockBase).href, source);
    mockRequest.headers.set('X-Mock-Env', state.local.envCode);
    const response = await nativeFetch.call(this, mockRequest);
    if (fallbackOn404 && response && response.status === 404) {
      if (fallbackRequest) {
        return nativeFetch.call(this, fallbackRequest);
      }
      return nativeFetch.call(this, input, init);
    }
    if (fallbackRequest && response && response.status !== 404
        && fallbackRequest.body && typeof fallbackRequest.body.cancel === 'function') {
      fallbackRequest.body.cancel().catch(() => {});
    }
    return response;
  };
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
      if (meta && meta.matched && meta.fallback && !meta.retried && meta.asyncFlag !== false) {
        if (this.readyState >= 2 && this.status === 404) {
          this._retryRealRequest(meta);
          return;
        }
        if (this.readyState >= 2) {
          meta.decisionMade = true;
        } else if (!meta.decisionMade) {
          // Hide early mock lifecycle events until we know whether this response is a 404.
          return;
        }
      }
      this._dispatchMockEvent(type, event);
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
      try {
        this.responseType = responseType;
        this.timeout = timeout;
        this.withCredentials = withCredentials;
      } catch {
        // Some engines reject setting responseType on reopened sync requests; status still works.
      }
      for (const [name, value] of meta.headers) {
        nativeSetRequestHeader.call(this, name, value);
      }
      nativeSend.call(this, meta.body);
    }

    open(method, url, async = true, user, password) {
      const info = resolveRequestUrl(String(url), locationHref(state.target));
      const matched = shouldMockPath(state, info.pathname)
        && !isAlreadyMockedPath(info.pathname);
      this._mockMeta = {
        matched,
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
        decisionMade: false
      };
      if (!matched) {
        return nativeOpen.apply(this, arguments);
      }
      const args = Array.from(arguments);
      args[1] = buildMockPath(state.local.projectCode, info.pathname, info.search);
      return nativeOpen.apply(this, args);
    }

    setRequestHeader(name, value) {
      const meta = this._mockMeta;
      if (meta && meta.matched) {
        meta.headers.push([name, value]);
      }
      return nativeSetRequestHeader.call(this, name, value);
    }

    overrideMimeType(mime) {
      const meta = this._mockMeta;
      if (meta && meta.matched) {
        meta.mimeType = mime;
      }
      if (nativeOverrideMimeType) {
        return nativeOverrideMimeType.call(this, mime);
      }
    }

    send(body) {
      const meta = this._mockMeta;
      if (!meta || !meta.matched) {
        return nativeSend.call(this, body);
      }
      meta.body = body;
      meta.fallback = Boolean(state.local.fallbackOn404);
      nativeSetRequestHeader.call(this, 'X-Mock-Env', state.local.envCode);
      nativeSend.call(this, body);
      if (meta.fallback && meta.asyncFlag === false && this.status === 404 && !meta.retried) {
        this._retryRealRequest(meta);
      }
    }
  };
}

function applyConfigToState(state, normalized) {
  state.local = normalized;
  clearRefreshTimer(state);
  applyLocalConfig(state);
}

/**
 * Installs the browser mock client once, as early as possible in app startup.
 *
 * Intercepts fetch and XMLHttpRequest; matched requests are rewritten to
 * `/mock/{projectCode}{path}` with `X-Mock-Env`. Unmatched requests pass through untouched.
 * Platform config is refreshed when refreshIntervalMs > 0 and falls back to local paths on error.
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
  const rawFetch = typeof target.fetch === 'function' ? target.fetch : null;
  const state = {
    target,
    local: normalized,
    active: { enabled: normalized.enabled, paths: [], patterns: [] },
    lastSource: 'local',
    lastError: null,
    uninstalled: false,
    timer: null,
    ready: Promise.resolve(null),
    originalFetch: rawFetch,
    nativeFetch: rawFetch ? rawFetch.bind(target) : null,
    nativeXhr: typeof target.XMLHttpRequest === 'function' ? target.XMLHttpRequest : null,
    fetchWrapper: null,
    xhrWrapper: null,
    setIntervalFn: typeof target.setInterval === 'function' ? target.setInterval : null,
    clearIntervalFn: typeof target.clearInterval === 'function' ? target.clearInterval : null
  };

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

  const handle = {
    config: () => ({ ...state.local }),
    refresh: () => refreshConfig(state),
    updateConfig: (nextConfig) => {
      const next = validateConfig(nextConfig);
      applyConfigToState(state, next);
      scheduleRefresh(state);
      return handle;
    },
    uninstall: () => {
      if (state.uninstalled) {
        return;
      }
      state.uninstalled = true;
      clearRefreshTimer(state);
      if (state.fetchWrapper && target.fetch === state.fetchWrapper) {
        target.fetch = state.originalFetch;
      }
      if (state.xhrWrapper && target.XMLHttpRequest === state.xhrWrapper) {
        target.XMLHttpRequest = state.nativeXhr;
      }
      try {
        delete target[STATE_KEY];
      } catch {
        // Ignore non-configurable targets; moduleStates still prevents double wrapping.
      }
      moduleStates.delete(target);
    },
    get ready() {
      return state.ready;
    }
  };
  state.handle = handle;
  applyLocalConfig(state);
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
