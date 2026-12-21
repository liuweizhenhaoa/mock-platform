/**
 * Minimal XMLHttpRequest stand-in for SDK unit tests. It models async/sync completion, headers,
 * body, event dispatch and reopen-cancels-previous-request via a generation counter.
 */
export function createFakeXhrClass(responder = () => ({ status: 200, body: 'ok' })) {
  class FakeXMLHttpRequest {
    static UNSENT = 0;
    static OPENED = 1;
    static HEADERS_RECEIVED = 2;
    static LOADING = 3;
    static DONE = 4;
    static requests = [];

    constructor() {
      this._listeners = Object.create(null);
      this.readyState = 0;
      this.status = 0;
      this.responseText = '';
      this.response = null;
      this.responseType = '';
      this.timeout = 0;
      this.withCredentials = false;
      this._requestHeaders = [];
      this._method = '';
      this._url = '';
      this._async = true;
      this._generation = 0;
      this._mimeType = null;
      this._responseHeaders = {};
    }

    getResponseHeader(name) {
      const wanted = String(name).toLowerCase();
      const found = Object.entries(this._responseHeaders)
        .find(([key]) => key.toLowerCase() === wanted);
      return found ? String(found[1]) : null;
    }

    getAllResponseHeaders() {
      return Object.entries(this._responseHeaders)
        .map(([key, value]) => `${key}: ${value}`).join('\r\n');
    }

    addEventListener(type, listener) {
      const list = this._listeners[type] || (this._listeners[type] = []);
      list.push(listener);
    }

    removeEventListener(type, listener) {
      const list = this._listeners[type];
      if (!list) {
        return;
      }
      const index = list.indexOf(listener);
      if (index >= 0) {
        list.splice(index, 1);
      }
    }

    _emit(type) {
      const generation = this._generation;
      const event = { type, target: this, currentTarget: this };
      for (const listener of [...(this._listeners[type] || [])]) {
        if (this._generation !== generation) {
          return;
        }
        listener.call(this, event);
      }
    }

    open(method, url, async = true, user, password) {
      this._generation += 1;
      this._method = method;
      this._url = String(url);
      this._async = async !== false;
      this._user = user;
      this._password = password;
      this._requestHeaders = [];
      this.readyState = 1;
      this.status = 0;
      this.responseText = '';
      this.response = null;
      this._responseHeaders = {};
    }

    setRequestHeader(name, value) {
      this._requestHeaders.push([String(name), String(value)]);
    }

    overrideMimeType(mime) {
      this._mimeType = mime;
    }

    send(body) {
      const generation = this._generation;
      const request = {
        method: this._method,
        url: this._url,
        async: this._async,
        headers: this._requestHeaders.map(([name, value]) => [name, value]),
        body,
        xhr: this
      };
      FakeXMLHttpRequest.requests.push(request);
      const result = responder(request) || { status: 200, body: '' };

      const deliver = () => {
        if (this._generation !== generation) {
          return;
        }
        this.status = result.status === undefined ? 200 : result.status;
        this._responseHeaders = result.headers || {};
        this.responseText = result.body === undefined ? '' : String(result.body);
        this.response = this.responseType === 'json' && this.responseText
          ? JSON.parse(this.responseText)
          : this.responseText;
        this.readyState = 2;
        this._emit('readystatechange');
        if (this._generation !== generation) {
          return;
        }
        this.readyState = 3;
        this._emit('readystatechange');
        if (this._generation !== generation) {
          return;
        }
        this.readyState = 4;
        this._emit('readystatechange');
        if (this._generation !== generation) {
          return;
        }
        this._emit('load');
        if (this._generation !== generation) {
          return;
        }
        this._emit('loadend');
      };

      if (this._async) {
        Promise.resolve().then(deliver);
      } else {
        deliver();
      }
    }
  }
  return FakeXMLHttpRequest;
}

/** Storage stub: same API surface the SDK touches, plus `_dump` for assertions. */
function createStorageStub(initial = {}) {
  const data = new Map(Object.entries(initial));
  return {
    getItem: (key) => (data.has(key) ? data.get(key) : null),
    setItem: (key, value) => {
      data.set(key, String(value));
    },
    removeItem: (key) => {
      data.delete(key);
    },
    clear: () => data.clear(),
    _dump: () => Object.fromEntries(data)
  };
}

export function createFakeTarget({
  fetchImpl,
  XHRClass,
  locationHref = 'http://localhost:5173/app/',
  timers = false,
  storage = false,
  sessionStorage: sessionOverride,
  localStorage: localOverride
} = {}) {
  const target = {
    location: { href: locationHref },
    Request: globalThis.Request,
    Headers: globalThis.Headers,
    Response: globalThis.Response,
    URL: globalThis.URL,
    fetch: fetchImpl || (async () => new Response('ok', { status: 200 })),
    XMLHttpRequest: XHRClass || createFakeXhrClass()
  };
  if (storage) {
    target.sessionStorage = sessionOverride || createStorageStub();
    target.localStorage = localOverride || createStorageStub();
  }
  if (timers) {
    target.timerState = { intervalMs: null, callback: null, cleared: false, id: { unref() {} } };
    target.setInterval = (callback, ms) => {
      target.timerState.callback = callback;
      target.timerState.intervalMs = ms;
      return target.timerState.id;
    };
    target.clearInterval = () => {
      target.timerState.cleared = true;
    };
  }
  return target;
}

export function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' }
  });
}

export function flush() {
  return new Promise((resolve) => setTimeout(resolve, 0));
}

export function headerValue(headers, name) {
  const found = headers.find(([key]) => key.toLowerCase() === name.toLowerCase());
  return found ? found[1] : undefined;
}
