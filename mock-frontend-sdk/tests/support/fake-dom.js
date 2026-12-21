/**
 * Tiny DOM stand-in for the debug panel tests. It models only what `src/panel.js` touches: element
 * creation, parent/child links, class lookup, event registration and removal. The point is to assert
 * what the panel renders and which handle calls a click triggers — not to reimplement a browser.
 */
function makeNode(tagName) {
  const node = {
    tagName: String(tagName).toUpperCase(),
    children: [],
    parentNode: null,
    className: '',
    id: '',
    textContent: '',
    title: '',
    type: '',
    value: '',
    disabled: false,
    hidden: false,
    dataset: {},
    _listeners: Object.create(null)
  };
  node.appendChild = (child) => {
    child.parentNode = node;
    node.children.push(child);
    return child;
  };
  node.removeChild = (child) => {
    const index = node.children.indexOf(child);
    if (index >= 0) {
      node.children.splice(index, 1);
      child.parentNode = null;
    }
    return child;
  };
  node.remove = () => {
    if (node.parentNode) {
      node.parentNode.removeChild(node);
    }
  };
  node.addEventListener = (type, listener) => {
    const list = node._listeners[type] || (node._listeners[type] = []);
    if (!list.includes(listener)) {
      list.push(listener);
    }
  };
  node.querySelector = (selector) => {
    const className = selector.startsWith('.') ? selector.slice(1) : null;
    const walk = (current) => {
      for (const child of current.children) {
        if (className && String(child.className).split(/\s+/).includes(className)) {
          return child;
        }
        const found = walk(child);
        if (found) {
          return found;
        }
      }
      return null;
    };
    return walk(node);
  };
  node.dispatch = (type, event = {}) => {
    for (const listener of [...(node._listeners[type] || [])]) {
      listener({ type, target: node, ...event });
    }
  };
  return node;
}

/** Flattened "class name -> texts" view, handy for readable assertions. */
export function collect(node, out = []) {
  out.push({
    tag: node.tagName,
    className: node.className,
    text: node.textContent,
    hidden: node.hidden,
    disabled: node.disabled,
    options: node.tagName === 'SELECT'
      ? node.children.map((option) => ({
        text: option.textContent, value: option.value, disabled: option.disabled
      }))
      : undefined
  });
  for (const child of node.children) {
    collect(child, out);
  }
  return out;
}

export function findNodes(node, className) {
  return collect(node).filter((entry) => entry.className === className);
}

/** Live element nodes in document order, for tests that need to click something. */
export function walkNodes(node, out = []) {
  out.push(node);
  for (const child of node.children) {
    walkNodes(child, out);
  }
  return out;
}

export function selectNodes(node) {
  return walkNodes(node).filter((entry) => entry.tagName === 'SELECT');
}

export function createFakeDom() {
  const byId = new Map();
  const document = {
    createElement: (tag) => makeNode(tag),
    getElementById: (id) => byId.get(id) || null,
    head: makeNode('head'),
    documentElement: makeNode('html'),
    body: makeNode('body')
  };
  const originalAppend = document.head.appendChild;
  document.head.appendChild = (child) => {
    if (child.id) {
      byId.set(child.id, child);
    }
    return originalAppend(child);
  };
  return document;
}

/** Installs a fake global document for one test and hands back a restore function. */
export function withFakeDom(run) {
  const previous = globalThis.document;
  const document = createFakeDom();
  Object.defineProperty(globalThis, 'document', {
    value: document, configurable: true, writable: true
  });
  const cleanup = () => {
    if (previous === undefined) {
      delete globalThis.document;
    } else {
      Object.defineProperty(globalThis, 'document', {
        value: previous, configurable: true, writable: true
      });
    }
  };
  return Promise.resolve(run(document)).then(cleanup, (error) => {
    cleanup();
    throw error;
  });
}

export { makeNode };
