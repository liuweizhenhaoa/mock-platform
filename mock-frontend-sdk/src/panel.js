/**
 * Dev-only debugging panel for the mock client.
 *
 * Loaded lazily (dynamic import) and mounted only while the SDK is actually intercepting, so a
 * production bundle never reaches this module: `productionStrategy:"strip"` aliases the whole package to
 * the no-op stub, and `guard` leaves the dev permission off. The panel therefore talks to the SDK only
 * through the handle — it never calls the platform itself.
 *
 * What it is for: switching the Case of one interface must not require editing a file, restarting a dev
 * server, or writing a header in business code. Every change it makes lives in this browser tab.
 */

const ROOT_CLASS = 'mock-panel-root';
const STYLE_ID = 'mock-platform-panel-style';
const MAX_LISTED_INTERFACES = 60;
const REFRESH_INTERVAL_MS = 5000;
/** The internal marker the platform keys a hand-switchable Case on. */
const CASE_MARKER_HEADER = 'X-Mock-Case';
/** Only a suggestion list: the environment input accepts anything the platform knows. */
const COMMON_ENVS = ['dev', 'test', 'staging', 'default', 'local', 'sandbox'];

const CSS = `
.${ROOT_CLASS} { position: fixed; right: 16px; bottom: 16px; z-index: 2147483000;
  font: 12px/1.5 ui-sans-serif, system-ui, "PingFang SC", sans-serif; color: #1f2329; }
.${ROOT_CLASS} .fab { border: 1px solid #c9d1d9; background: #fff; border-radius: 999px; padding: 7px 12px;
  cursor: pointer; box-shadow: 0 2px 10px rgba(15,20,26,.12); font: inherit; }
.${ROOT_CLASS} .fab[data-off="1"] { border-style: dashed; color: #8a94a6; }
.${ROOT_CLASS} .panel { width: 320px; max-height: 62vh; overflow: auto; background: #fff;
  border: 1px solid #e5e8ec; border-radius: 12px; box-shadow: 0 8px 28px rgba(15,20,26,.18);
  padding: 12px; margin-bottom: 8px; }
.${ROOT_CLASS} .head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.${ROOT_CLASS} .head b { font-size: 13px; }
.${ROOT_CLASS} .hint { color: #5b6472; margin: 4px 0 10px; }
.${ROOT_CLASS} .row { display: flex; gap: 6px; align-items: center; margin-bottom: 8px; }
.${ROOT_CLASS} .row input, .${ROOT_CLASS} .row select { font: inherit; padding: 5px 7px;
  border: 1px solid #c9d1d9; border-radius: 7px; min-width: 0; flex: 1; }
.${ROOT_CLASS} .item { border-top: 1px solid #f0f2f5; padding: 8px 0; }
.${ROOT_CLASS} .path { font-weight: 600; word-break: break-all; }
.${ROOT_CLASS} .meta { color: #5b6472; margin-top: 2px; }
.${ROOT_CLASS} .chip { display: inline-block; padding: 0 6px; border-radius: 999px; background: #eef2ff;
  color: #3355d0; font-size: 11px; margin-right: 4px; }
.${ROOT_CLASS} .chip[data-warn="1"] { background: #fff3e8; color: #a1591b; }
.${ROOT_CLASS} .recent { color: #5b6472; word-break: break-all; }
.${ROOT_CLASS} .btn { font: inherit; padding: 3px 8px; border: 1px solid #c9d1d9; border-radius: 6px;
  background: #fff; cursor: pointer; }
.${ROOT_CLASS} .btn:hover { border-color: #3370ff; color: #3370ff; }
`;

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}

function chip(parent, label, warn) {
  const node = el('span', 'chip', label);
  if (warn) node.dataset.warn = '1';
  parent.appendChild(node);
  return node;
}

function ensureStyle(doc) {
  if (doc.getElementById(STYLE_ID)) return;
  const style = doc.createElement('style');
  style.id = STYLE_ID;
  style.textContent = CSS;
  (doc.head || doc.documentElement).appendChild(style);
}

function caseLabel(mockCase) {
  if (mockCase.fallback) return '(默认兜底)';
  return mockCase.name || `规则 ${mockCase.ruleId}`;
}

/**
 * Whether the only thing holding this rule back is the marker header itself — a wildcard or an
 * exists/contains read that names no Case. Such a rule is not clickable, and it is not the interface's
 * default answer either: a request that sends no marker never reaches it.
 */
function markerOnlyCase(mockCase) {
  const conditions = (mockCase && mockCase.conditions) || [];
  return conditions.length > 0 && conditions.every((condition) => condition
    && condition.kind === 'header'
    && String(condition.field || '').toLowerCase() === CASE_MARKER_HEADER.toLowerCase());
}

/**
 * The words the hit path really uses for one marker read. Legacy `matchHeaders` values and a `contains`
 * condition accept any marker that holds them, `equals` compares the whole value, `regex` is a pattern, and
 * an existence read only wants the header present. The operator names come from `MockCaseMarker.markerReadings`,
 * so the panel can describe a rule's marker test without inventing a second one.
 */
const MARKER_OPERATOR_LABEL = {
  contains: '包含',
  equals: '完全相等',
  regex: '正则匹配',
  exists: '只要头存在',
  notexists: '不带该头'
};

function markerConditionText(condition) {
  const value = String((condition && condition.value) || '');
  // "*" is how a legacy existence read is stored: any marker at all reaches that rule.
  if (value === '*') return '任意值';
  const label = MARKER_OPERATOR_LABEL[String(condition && condition.operator).toLowerCase()]
    || MARKER_OPERATOR_LABEL.equals;
  return value ? `${label} ${value}` : label;
}

/** How the rule reads the marker, e.g. `任意值` or `包含 del`, so the row can say why it is not a Case. */
function markerReading(mockCase) {
  return (((mockCase && mockCase.conditions) || [])).map(markerConditionText).filter(Boolean).join(' + ');
}

/**
 * @param {object} handle SDK handle: getStatus / getInterfaces / caseFor / setCase / recentHits / setEnv
 * @param {object} state SDK internal state (used for the per-project open/closed preference only)
 * @returns {{refresh: () => void, unmount: () => void}}
 */
export function mountPanel(handle, state) {
  if (typeof document === 'undefined' || !document.body) {
    return { refresh() {}, unmount() {} };
  }
  ensureStyle(document);
  const root = el('div', ROOT_CLASS);
  const panel = el('div', 'panel');
  panel.hidden = true;
  const fab = el('button', 'fab');
  fab.type = 'button';
  root.appendChild(panel);
  root.appendChild(fab);
  document.body.appendChild(root);

  let filter = '';
  const preferenceKey = () => `mock-panel:${(state.config && state.config.projectCode) || 'default'}`;
  const readOpen = () => {
    try {
      return sessionStorage.getItem(preferenceKey()) !== 'closed';
    } catch {
      return true;
    }
  };
  const writeOpen = (open) => {
    try {
      sessionStorage.setItem(preferenceKey(), open ? 'open' : 'closed');
    } catch {
      /* private mode: the panel just forgets whether it was open */
    }
  };

  function renderFab() {
    const status = handle.getStatus();
    const selected = (status.caseSelection && status.caseSelection.global) || '';
    fab.textContent = `Mock ${status.enabled ? '开' : '关'}${selected ? ` · ${selected}` : ''}`;
    if (status.enabled) {
      delete fab.dataset.off;
      fab.title = '平台 mock 生效中：切 Case、看命中证据';
    } else {
      fab.dataset.off = '1';
      fab.title = `平台 mock 未生效：${status.blockedReason || status.lastError || '尚未就绪'}`;
    }
  }

  function renderEnvRow(target, status) {
    const row = el('div', 'row');
    row.appendChild(el('span', 'hint', `${status.projectCode || '-'} /`));
    const env = el('select');
    const current = el('option', undefined, `${status.envCode || '(未选)'}（当前）`);
    current.value = status.envCode || '';
    env.appendChild(current);
    for (const candidate of COMMON_ENVS) {
      if (candidate === status.envCode) continue;
      const option = el('option', undefined, candidate);
      option.value = candidate;
      env.appendChild(option);
    }
    env.value = status.envCode || '';
    env.addEventListener('change', async () => {
      await handle.setEnv(env.value);
      render();
    });
    row.appendChild(env);
    const clear = el('button', 'btn', '清 Case');
    clear.type = 'button';
    clear.title = '回到 mock.config.json 的取值（只影响这个标签页）';
    clear.addEventListener('click', () => {
      handle.clearCases();
      render();
    });
    row.appendChild(clear);
    target.appendChild(row);
  }

  function renderCaseSelect(target, iface) {
    const row = el('div', 'row');
    const select = el('select');
    const auto = el('option', undefined, '跟随请求条件');
    auto.value = '';
    select.appendChild(auto);
    for (const mockCase of iface.cases || []) {
      const option = el('option', undefined, caseLabel(mockCase));
      option.value = mockCase.name || '';
      if (!mockCase.switchable && !mockCase.fallback) {
        option.disabled = true;
        const why = markerOnlyCase(mockCase)
          ? `按 ${CASE_MARKER_HEADER} ${markerReading(mockCase)} 命中`
          : '按业务字段命中';
        option.textContent = `${caseLabel(mockCase)}（${why}，点不了）`;
      }
      select.appendChild(option);
    }
    const key = `${iface.method} ${iface.path}`;
    const pinned = handle.caseFor(iface.path, iface.method);
    if (pinned) select.value = pinned;
    select.addEventListener('change', () => {
      handle.setCase(key, select.value || null);
      renderFab();
    });
    row.appendChild(select);

    const copy = el('button', 'btn', '复制');
    copy.type = 'button';
    copy.title = '复制控制台调用；粘给同事也能复现你自己的选择';
    copy.addEventListener('click', async () => {
      const snippet = `window.__mock.case(${JSON.stringify(key)}, ${JSON.stringify(select.value || '')})`;
      try {
        await navigator.clipboard.writeText(snippet);
        copy.textContent = '已复制';
      } catch {
        window.prompt('复制到控制台：', snippet);
      }
      setTimeout(() => { copy.textContent = '复制'; }, 1200);
    });
    row.appendChild(copy);
    target.appendChild(row);
  }

  function renderInterfaces(target) {
    const interfaces = handle.getInterfaces();
    if (!interfaces.length) {
      target.appendChild(el('div', 'hint',
        '平台还没有为这个环境配置 HTTP 规则；先在管理台「HTTP Mock」页给这个环境加规则。'));
      return;
    }
    const needle = filter.trim().toLowerCase();
    const matched = interfaces.filter((iface) => !needle
      || iface.displayName.toLowerCase().includes(needle)
      || (iface.cases || []).some((mockCase) => (mockCase.name || '').toLowerCase().includes(needle)));
    if (!matched.length) {
      target.appendChild(el('div', 'hint', `没有匹配「${filter}」的接口`));
      return;
    }
    for (const iface of matched.slice(0, MAX_LISTED_INTERFACES)) {
      const item = el('div', 'item');
      const head = el('div', 'path');
      chip(head, iface.method);
      head.appendChild(el('span', undefined, ` ${iface.path}`));
      item.appendChild(head);
      renderCaseSelect(item, iface);
      for (const mockCase of iface.cases || []) {
        const meta = el('div', 'meta');
        if (mockCase.fallback) {
          chip(meta, '默认兜底');
          meta.appendChild(el('span', undefined, '无条件命中；没选 Case 时就是它'));
        } else if (mockCase.switchable) {
          meta.appendChild(el('span', undefined,
            `可切换 · priority ${mockCase.priority} · 回 ${mockCase.statusCode}`));
        } else {
          chip(meta, '不可手动切', true);
          if (markerOnlyCase(mockCase)) {
            const reading = `${CASE_MARKER_HEADER} ${markerReading(mockCase)}`;
            meta.appendChild(el('span', undefined,
              `它按 ${reading} 命中，本身不是一个 Case · 回 ${mockCase.statusCode}`));
          } else {
            const kinds = [...new Set((mockCase.conditions || []).map((condition) => condition.kind))]
              .filter(Boolean);
            meta.appendChild(el('span', undefined,
              `${kinds.length ? `按 ${kinds.join('/')} 命中` : '按条件命中'} · 回 ${mockCase.statusCode}`));
          }
        }
        if (mockCase.sequence) {
          chip(meta, `顺序 ${mockCase.sequence.steps}·${mockCase.sequence.mode}`);
        }
        item.appendChild(meta);
      }
      target.appendChild(item);
    }
    if (matched.length > MAX_LISTED_INTERFACES) {
      target.appendChild(el('div', 'hint',
        `仅显示前 ${MAX_LISTED_INTERFACES} 个接口，共 ${matched.length} 个；用上面的搜索缩小范围`));
    }
  }

  function renderRecent(target) {
    const hits = handle.recentHits();
    const head = el('div', 'head');
    head.appendChild(el('b', undefined, `最近命中（${hits.length}）`));
    target.appendChild(head);
    if (!hits.length) {
      target.appendChild(el('div', 'hint', '还没有请求经过 mock。'));
      return;
    }
    for (const hit of hits) {
      const parts = [`${hit.result || '?'} ${hit.method} ${hit.path} → ${hit.status}`];
      if (hit.ruleId) parts.push(`rule ${hit.ruleId}`);
      if (hit.mockCase) {
        parts.push(`case ${hit.mockCase}`);
        // An equals claim echoes the same name it was given, so a name that is merely inside what we sent
        // can only be a legacy/contains rule taking it — the Case did answer, just under its own spelling.
        if (hit.selectedCase && hit.mockCase.toLowerCase() !== hit.selectedCase.toLowerCase()
          && hit.selectedCase.toLowerCase().includes(hit.mockCase.toLowerCase())) {
          parts.push(`你选的 ${hit.selectedCase} 按包含命中`);
        }
      } else if (hit.selectedCase) parts.push(`你选了 ${hit.selectedCase}（没生效）`);
      if (hit.matchMode && hit.matchMode !== 'exact') parts.push(hit.matchMode);
      const line = el('div', 'recent', parts.join(' · '));
      if (hit.traceId) line.title = `X-Mock-Trace-Id: ${hit.traceId}（管理台「调用日志」可按此检索）`;
      target.appendChild(line);
    }
  }

  function render() {
    panel.textContent = '';
    const title = el('div', 'head');
    title.appendChild(el('b', '', 'Mock 调试台'));
    const fold = el('button', 'btn', '收起');
    fold.type = 'button';
    fold.addEventListener('click', () => {
      panel.hidden = true;
      writeOpen(false);
    });
    title.appendChild(fold);
    panel.appendChild(title);
    panel.appendChild(el('div', 'hint', '切 Case 只影响这个标签页，业务代码不写任何 header。'));

    renderEnvRow(panel, handle.getStatus());

    const search = el('input');
    search.type = 'search';
    search.placeholder = '搜索接口或 Case';
    search.value = filter;
    search.addEventListener('input', () => {
      filter = search.value;
      const list = panel.querySelector('.list');
      if (list) renderInterfaces(list);
    });
    panel.appendChild(search);

    const list = el('div', 'list');
    panel.appendChild(list);
    renderInterfaces(list);
    renderRecent(list);
  }

  fab.addEventListener('click', () => {
    panel.hidden = !panel.hidden;
    if (!panel.hidden) render();
    writeOpen(!panel.hidden);
  });

  renderFab();
  if (readOpen()) {
    render();
    panel.hidden = false;
  }

  const timer = setInterval(() => {
    renderFab();
    if (!panel.hidden) render();
  }, REFRESH_INTERVAL_MS);

  return {
    refresh: renderFab,
    unmount() {
      clearInterval(timer);
      root.remove();
    }
  };
}

export const PANEL_DEFAULTS = Object.freeze({ MAX_LISTED_INTERFACES, REFRESH_INTERVAL_MS });
