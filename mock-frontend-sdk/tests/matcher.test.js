import test from 'node:test';
import assert from 'node:assert/strict';
import {
  isAlreadyMockedPath,
  isMockedPath,
  matchesAny,
  pathMatches,
  resolveRequestUrl,
  splitPaths
} from '../src/matcher.js';

test('pathMatches supports exact, *, {var} and ** like the platform', () => {
  assert.equal(pathMatches('/api/pay/orders', '/api/pay/orders'), true);
  assert.equal(pathMatches('/api/pay/orders', '/api/pay/orders/1'), false);
  assert.equal(pathMatches('/api/pay/orders/', '/api/pay/orders'), true);
  assert.equal(pathMatches('/api/pay/*', '/api/pay/orders'), true);
  assert.equal(pathMatches('/api/pay/*', '/api/pay/orders/1'), false);
  assert.equal(pathMatches('/api/pay/orders/{id}', '/api/pay/orders/123'), true);
  assert.equal(pathMatches('/api/pay/orders/{id}', '/api/pay/orders/123/items'), false);
  assert.equal(pathMatches('/api/pay/**', '/api/pay'), true);
  assert.equal(pathMatches('/api/pay/**', '/api/pay/orders'), true);
  assert.equal(pathMatches('/api/pay/**', '/api/pay/orders/123/items'), true);
  assert.equal(pathMatches('/api/pay/**', '/api/payroll'), false);
  assert.equal(pathMatches('/api/**/orders', '/api/pay/orders'), true);
  assert.equal(pathMatches('/api/**/orders', '/api/pay/a/b/orders'), true);
});

test('isMockedPath lets exclusions override whitelist and patterns', () => {
  const config = {
    paths: ['/api/pay/orders'],
    patterns: ['/api/coupon/**'],
    excludePaths: ['/api/pay/orders/health', '/api/coupon/preview']
  };
  assert.equal(isMockedPath('/api/pay/orders', config), true);
  assert.equal(isMockedPath('/api/coupon/123', config), true);
  assert.equal(isMockedPath('/api/pay/orders/health', config), false);
  assert.equal(isMockedPath('/api/coupon/preview', config), false);
  assert.equal(isMockedPath('/api/other', config), false);
  assert.equal(isMockedPath('/api/coupon/x', { paths: [], patterns: [], excludePaths: [] }), false);
});

test('splitPaths separates literal paths from wildcard patterns', () => {
  assert.deepEqual(splitPaths(['/api/a', '/api/b/**', '/api/c/{id}', '/api/d/*']), {
    paths: ['/api/a'],
    patterns: ['/api/b/**', '/api/c/{id}', '/api/d/*']
  });
});

test('matchesAny and isAlreadyMockedPath', () => {
  assert.equal(matchesAny('/api/a', ['/api/a', '/api/b']), true);
  assert.equal(matchesAny('/api/c', ['/api/a', '/api/b']), false);
  assert.equal(isAlreadyMockedPath('/mock'), true);
  assert.equal(isAlreadyMockedPath('/mock/PAY/api/a'), true);
  assert.equal(isAlreadyMockedPath('/mockapi/a'), false);
});

test('resolveRequestUrl handles relative and absolute addresses', () => {
  const relative = resolveRequestUrl('/api/pay?a=1', 'http://localhost:5173/app/');
  assert.equal(relative.pathname, '/api/pay');
  assert.equal(relative.search, '?a=1');
  const absolute = resolveRequestUrl('https://real.example.com/api/pay?a=1',
    'http://localhost:5173/');
  assert.equal(absolute.pathname, '/api/pay');
  assert.equal(absolute.search, '?a=1');
  assert.equal(absolute.url.origin, 'https://real.example.com');
  const bare = resolveRequestUrl('api/pay', 'http://localhost:5173/app/');
  assert.equal(bare.pathname, '/app/api/pay');
});
