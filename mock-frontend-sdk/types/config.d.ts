/**
 * Type declarations for `mock-frontend-sdk/config`.
 * The runtime is plain ESM with zero dependencies; these types describe the same contract.
 */

export interface MockClientConfig {
  /** Master switch. Defaults to `false` so a bundle that ships by accident cannot intercept. */
  enabled?: boolean;
  /** Project code issued by the mock platform (required once `enabled` is true). */
  projectCode?: string;
  /** Environment code, e.g. `dev` / `test` (required once `enabled` is true). */
  envCode?: string;
  /** Request path whitelist; supports `*`, `{var}` and `**`. Root-level wildcards are rejected. */
  paths?: string[];
  /** Paths that must never be mocked; wins over `paths`. */
  excludePaths?: string[];
  /** Alias of `excludePaths`. */
  exclude?: string[];
  /** Platform base URL. Empty means same-origin (use the Vite plugin proxy in dev). */
  platformBase?: string;
  /** Platform config poll interval in ms. `0` disables polling and uses `paths` only. */
  refreshIntervalMs?: number;
  /** Retry the real backend when the platform answers 404 or `X-Mock-Result: MISS`. Defaults to true. */
  fallbackOn404?: boolean;
  /** Alias of `fallbackOn404`. */
  fallbackOnMiss?: boolean;
  /** Dev-environment guards (loopback/allowedHosts/build flag). Defaults to true. */
  devGuards?: boolean;
  /** Extra page hosts that may run the SDK, e.g. a shared dev machine or a phone over LAN. */
  allowedHosts?: string[];
  /** Extra request origins whose absolute URLs may be rewritten. */
  allowedOrigins?: string[];
  /** Forward `Authorization`/`Cookie` and friends to the mock platform. Defaults to false. */
  forwardSensitiveHeaders?: boolean;
  /** Read-only token sent as `X-Mock-Client-Token` on the config request. */
  configToken?: string;
  /** Hold first-screen requests until the first platform config settles. Defaults to true. */
  waitForPlatform?: boolean;
  /** Upper bound for that hold, in ms (capped at 10000). */
  readyTimeoutMs?: number;
}

/** Output of `normalizeConfig`: every field present, aliases resolved. */
export interface ResolvedMockClientConfig {
  enabled: boolean;
  projectCode: string;
  envCode: string;
  paths: string[];
  excludePaths: string[];
  platformBase: string;
  refreshIntervalMs: number;
  fallbackOn404: boolean;
  devGuards: boolean;
  allowedHosts: string[];
  allowedOrigins: string[];
  forwardSensitiveHeaders: boolean;
  configToken: string;
  waitForPlatform: boolean;
  readyTimeoutMs: number;
}

export interface DevPermission {
  allowed: boolean;
  reason: string;
  host: string;
}

export declare const CONFIG_FILE_NAME: 'mock.config.json';
export declare const SENSITIVE_HEADERS: readonly string[];
export declare const DEFAULT_CONFIG: ResolvedMockClientConfig;
/** Dev-server proxy target default, used by the Vite plugin only. */
export declare const DEFAULT_PLATFORM_BASE: string;

export declare function normalizePathList(list: unknown): string[];
export declare function isCatchAllPath(entry: string): boolean;
export declare function findCatchAllPaths(list: unknown): string[];
export declare function normalizeConfig(raw?: MockClientConfig): ResolvedMockClientConfig;
/** Throws with an actionable message when an enabled config is unsafe or incomplete. */
export declare function validateConfig(raw: MockClientConfig): ResolvedMockClientConfig;
export declare function buildConfigUrl(config: MockClientConfig): string;
export declare function buildMockPath(projectCode: string, pathname: string, search?: string): string;
export declare function pageHost(locationLike: { href?: string } | undefined): string;
export declare function pageOrigin(locationLike: { href?: string } | undefined): string;
export declare function isLoopbackHost(host: string): boolean;
export declare function resolveDevPermission(
  config: MockClientConfig,
  options?: { location?: { href?: string } | null; devBuildFlag?: boolean }
): DevPermission;
export declare function isRewritableOrigin(
  config: MockClientConfig,
  pageOriginValue: string,
  requestOrigin: string
): boolean;
export declare function isSensitiveHeader(name: string): boolean;
