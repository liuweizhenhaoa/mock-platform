/**
 * Type declarations for `mock-frontend-sdk`.
 */
import type { MockClientConfig, ResolvedMockClientConfig } from './config';

export type {
  DevPermission,
  MockClientConfig,
  ResolvedMockClientConfig
} from './config';
export { buildConfigUrl, normalizeConfig, validateConfig } from './config';

/** What the platform config endpoint returns for a project + environment. */
export interface PlatformMockConfig {
  enabled: boolean;
  projectCode?: string;
  envCode?: string;
  paths?: string[];
  patterns?: string[];
  excludePaths?: string[];
  fallbackOn404?: boolean;
  refreshIntervalMs?: number;
  message?: string;
  version?: string | number;
}

export interface MockClientStats {
  /** Requests rewritten to `/mock/{projectCode}...`. */
  rewritten: number;
  /** Mock misses retried against the real backend. */
  fallbacks: number;
  /** Requests skipped because their origin is not same-origin/whitelisted. */
  crossOriginSkipped: number;
  /** Credential headers withheld from mock traffic. */
  sensitiveHeadersStripped: number;
}

export interface MockClientStatus {
  version: string;
  installed: boolean;
  uninstalled: boolean;
  /** Whether interception is live right now. */
  enabled: boolean;
  /** What `mock.config.json` asked for, before guards and platform overrides. */
  requestedEnabled: boolean;
  /** Readable reason when the SDK refused to install, otherwise null. */
  blockedReason: string | null;
  devReason: string;
  host: string | null;
  source: 'local' | 'platform' | 'platform-disabled';
  paths: string[];
  patterns: string[];
  excludePaths: string[];
  projectCode: string;
  envCode: string;
  platformBase: string;
  refreshIntervalMs: number;
  fallbackOn404: boolean;
  devGuards: boolean;
  platformDisabled: boolean;
  pendingFirstRefresh: boolean;
  lastError: string | null;
  lastRefreshAt: string | null;
  stats: MockClientStats;
}

export interface MockClientHandle {
  readonly version: string;
  config: () => ResolvedMockClientConfig;
  /** Pull the platform config now; resolves to the payload or null when it failed. */
  refresh: () => Promise<PlatformMockConfig | null>;
  /**
   * Forget a platform `enabled:false` answer and fall back to the local whitelist until the platform
   * replies again. The latch survives `setEnv`/`setProject`/`updateConfig` and failed refreshes on
   * purpose, so this explicit call is the only way back to mocking while the platform is unreachable.
   * Returns whether a latch was cleared.
   */
  clearPlatformLock: () => boolean;
  /** Switch environment without restarting the dev server. */
  setEnv: (envCode: string) => MockClientStatus;
  /** Switch project without restarting the dev server. */
  setProject: (projectCode: string) => MockClientStatus;
  getStatus: () => MockClientStatus;
  updateConfig: (nextConfig: MockClientConfig) => MockClientHandle;
  uninstall: () => void;
  /** Resolves after the first platform refresh attempt settles. */
  readonly ready: Promise<PlatformMockConfig | null>;
}

export interface InstallMockClientOptions {
  /** Object whose `fetch`/`XMLHttpRequest` are patched; defaults to `globalThis`. */
  target?: any;
  /** Bundler dev flag override; defaults to `globalThis.__MOCK_FE_SDK_DEV__`. */
  devBuildFlag?: boolean;
}

/**
 * Install the browser mock client. Idempotent per `target`: a second call updates the config and
 * reuses the existing wrappers. Returns an inert handle in production builds (`strip` strategy).
 */
export declare function installMockClient(
  config?: MockClientConfig,
  options?: InstallMockClientOptions
): MockClientHandle;

export declare const SDK_VERSION: string;

/** Platform-compatible path matching: `pathMatches('/api/pay/**', '/api/pay/orders')`. */
export declare function pathMatches(pattern: string, pathname: string): boolean;
/** `{ paths, patterns, excludePaths }` whitelist check used by the interceptors. */
export declare function isMockedPath(
  pathname: string,
  options?: { paths?: string[]; patterns?: string[]; excludePaths?: string[] }
): boolean;
/** Split literal paths from wildcard patterns the way the platform stores them. */
export declare function splitPaths(entries?: string[]): { paths: string[]; patterns: string[] };

export default installMockClient;
