/**
 * Type declarations for `mock-frontend-sdk/vite`.
 */
import type { MockClientConfig } from './config';

export interface ViteMockPluginOptions {
  /** Project root used to locate `mock.config.json`; defaults to Vite's root / cwd. */
  root?: string;
  /** Config file name, relative to `root`. Defaults to `mock.config.json`. */
  configFile?: string;
  /** Inline config instead of reading the file (tests, monorepos). */
  config?: MockClientConfig;
  /** Proxy target override; defaults to `config.platformBase`, then `http://127.0.0.1:8081`. */
  target?: string;
  /**
   * Whether the plugin also proxies the business paths listed in `mock.config.json`.
   * - `true` (default, plugin route): covers every same-origin channel (SSE, sendBeacon, workers),
   *   but a mock MISS stays on the platform because the browser never sees the real backend path.
   * - `false` (SDK route): only `/mock` and the config endpoint are proxied; the SDK rewrites matched
   *   requests in the browser, so the fallback on a MISS can reach the real backend proxy.
   */
  proxyRulePaths?: boolean;
  /**
   * What `vite build` does with the SDK:
   * - `strip` (default): alias the SDK import to a no-op module.
   * - `guard`: keep the bundle but mark it as a production build so `installMockClient` is inert.
   * - `allow`: no protection (explicit opt-out).
   */
  productionStrategy?: 'strip' | 'guard' | 'allow';
  /** Set to false to stop watching `mock.config.json` for edits in dev. */
  watchConfig?: boolean;
}

/**
 * Import this module from app code to get the exact object the dev proxies were built from, so
 * `mock.config.json` stays the only file anyone edits. On a production build (strategy `strip` or
 * `guard`) it resolves to `{ enabled: false }` instead.
 */
export declare const VIRTUAL_CONFIG_ID: 'virtual:mock-platform/config';

/** Vite plugin object (compatible with Vite 4/5/6 `plugins: []`). */
export interface ViteMockPlugin {
  name: 'mock-frontend-sdk';
  apply: () => boolean;
  config: (userConfig: any, env?: { command: 'serve' | 'build'; mode?: string }) => any;
  resolveId?: (id: string) => string | null;
  load?: (id: string) => string | undefined;
  configureServer?: (server: any) => void;
  configResolved?: (resolvedConfig: any) => void;
}

export declare function mockPlatformPlugin(options?: ViteMockPluginOptions): ViteMockPlugin;
export declare const viteMockPlugin: typeof mockPlatformPlugin;

/** Vite `server.proxy` context regex for a platform path pattern. */
export declare function pathPatternToProxyContext(pattern: string, excludePaths?: string[]): string;
/** Ordered `server.proxy` entries for a normalized config (used by the plugin and tests). */
export declare function resolveProxyEntries(
  config: MockClientConfig,
  options?: Pick<ViteMockPluginOptions, 'target' | 'proxyRulePaths'>
): Record<string, any>;

export default mockPlatformPlugin;
