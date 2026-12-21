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
   * What `vite build` does with the SDK:
   * - `strip` (default): alias the SDK import to a no-op module.
   * - `guard`: keep the bundle but mark it as a production build so `installMockClient` is inert.
   * - `allow`: no protection (explicit opt-out).
   */
  productionStrategy?: 'strip' | 'guard' | 'allow';
}

/** Vite plugin object (compatible with Vite 4/5/6 `plugins: []`). */
export interface ViteMockPlugin {
  name: 'mock-frontend-sdk';
  apply: () => boolean;
  config: (userConfig: any, env?: { command: 'serve' | 'build'; mode?: string }) => any;
  configResolved?: (resolvedConfig: any) => void;
}

export declare function mockPlatformPlugin(options?: ViteMockPluginOptions): ViteMockPlugin;
export declare const viteMockPlugin: typeof mockPlatformPlugin;

/** Vite `server.proxy` context regex for a platform path pattern. */
export declare function pathPatternToProxyContext(pattern: string, excludePaths?: string[]): string;
/** Ordered `server.proxy` entries for a normalized config (used by the plugin and tests). */
export declare function resolveProxyEntries(
  config: MockClientConfig,
  options?: Pick<ViteMockPluginOptions, 'target'>
): Record<string, any>;

export default mockPlatformPlugin;
