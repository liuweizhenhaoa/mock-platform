export const CONFIG_FILE_NAME = 'mock.config.json';

export const DEFAULT_CONFIG = Object.freeze({
  enabled: true,
  projectCode: '',
  envCode: '',
  paths: [],
  excludePaths: [],
  platformBase: 'http://127.0.0.1:8081',
  refreshIntervalMs: 30000,
  fallbackOn404: false
});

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

/**
 * Normalizes a mock.config.json object and applies safe defaults. Unknown fields are ignored.
 * `exclude` is accepted as a backwards-friendly alias for `excludePaths`.
 */
export function normalizeConfig(raw = {}) {
  const input = raw && typeof raw === 'object' ? raw : {};
  const enabled = input.enabled === undefined ? DEFAULT_CONFIG.enabled : Boolean(input.enabled);
  const platformBase = input.platformBase === undefined
    ? DEFAULT_CONFIG.platformBase
    : String(input.platformBase).trim().replace(/\/+$/, '');
  const rawInterval = input.refreshIntervalMs === undefined
    ? DEFAULT_CONFIG.refreshIntervalMs
    : Number(input.refreshIntervalMs);
  const refreshIntervalMs = Number.isFinite(rawInterval) && rawInterval > 0
    ? Math.floor(rawInterval)
    : 0;
  return {
    enabled,
    projectCode: typeof input.projectCode === 'string' ? input.projectCode.trim() : '',
    envCode: typeof input.envCode === 'string' ? input.envCode.trim() : '',
    paths: normalizePathList(input.paths),
    excludePaths: normalizePathList(input.excludePaths ?? input.exclude ?? []),
    platformBase,
    refreshIntervalMs,
    fallbackOn404: input.fallbackOn404 === undefined
      ? DEFAULT_CONFIG.fallbackOn404
      : Boolean(input.fallbackOn404)
  };
}

/**
 * Fails early with an actionable message when the minimal project/env routing fields are missing.
 * A disabled config never needs projectCode/envCode.
 */
export function validateConfig(raw) {
  const config = normalizeConfig(raw);
  if (config.enabled && (!config.projectCode || !config.envCode)) {
    throw new Error('mock.config.json: enabled=true 时必须填写 projectCode 和 envCode');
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
