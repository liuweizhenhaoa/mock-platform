/**
 * Path matching mirrors the platform's HTTP rule matching:
 * - literal segments compare exactly;
 * - `*` matches one segment;
 * - `{name}` matches one segment;
 * - `**` matches zero or more segments;
 * - a trailing slash on a rule path is ignored.
 */
export function normalizeRulePath(path) {
  if (typeof path !== 'string') {
    return '';
  }
  return path.length > 1 && path.endsWith('/') ? path.slice(0, -1) : path;
}

export function isPathPattern(path) {
  return typeof path === 'string' && /[*{}]/.test(path);
}

export function pathMatches(pattern, pathname) {
  if (typeof pattern !== 'string' || typeof pathname !== 'string') {
    return false;
  }
  const normalized = normalizeRulePath(pattern);
  if (normalized === pathname) {
    return true;
  }
  const patternSegments = normalized.split('/');
  const pathSegments = pathname.split('/');
  return matchSegments(patternSegments, 0, pathSegments, 0);
}

function matchSegments(pattern, patternIndex, path, pathIndex) {
  if (patternIndex === pattern.length) {
    return pathIndex === path.length;
  }
  const segment = pattern[patternIndex];
  if (segment === '**') {
    for (let skip = pathIndex; skip <= path.length; skip += 1) {
      if (matchSegments(pattern, patternIndex + 1, path, skip)) {
        return true;
      }
    }
    return false;
  }
  if (pathIndex >= path.length) {
    return false;
  }
  const segmentMatches = (segment.startsWith('{') && segment.endsWith('}'))
    || segment === '*'
    || segment === path[pathIndex];
  return segmentMatches && matchSegments(pattern, patternIndex + 1, path, pathIndex + 1);
}

export function matchesAny(pathname, entries = []) {
  return entries.some((entry) => pathMatches(entry, pathname));
}

export function isExcluded(pathname, excludePaths = []) {
  return matchesAny(pathname, excludePaths);
}

export function isMockedPath(pathname, { paths = [], patterns = [], excludePaths = [] } = {}) {
  if (isExcluded(pathname, excludePaths)) {
    return false;
  }
  return matchesAny(pathname, paths) || matchesAny(pathname, patterns);
}

export function splitPaths(entries = []) {
  const paths = [];
  const patterns = [];
  for (const entry of entries) {
    if (isPathPattern(entry)) {
      patterns.push(entry);
    } else {
      paths.push(entry);
    }
  }
  return { paths, patterns };
}

export function isAlreadyMockedPath(pathname) {
  return pathname === '/mock' || pathname.startsWith('/mock/');
}

export function resolveRequestUrl(rawUrl, locationHref) {
  const base = locationHref || 'http://localhost/';
  const url = new URL(String(rawUrl), base);
  return { url, pathname: url.pathname, search: url.search };
}
