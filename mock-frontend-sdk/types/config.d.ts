/**
 * Type declarations for `mock-frontend-sdk/config`.
 * The runtime is plain ESM with zero dependencies; these types describe the same contract.
 */
import type { PlatformMockInterface } from './index';

export interface MockClientConfig {
  /** Master switch. Defaults to `false` so a bundle that ships by accident cannot intercept. */
  enabled?: boolean;
  /** Project code issued by the mock platform (required once `enabled` is true). */
  projectCode?: string;
  /** Environment code, e.g. `dev` / `test` (required once `enabled` is true). */
  envCode?: string;
  /**
   * Case (same-endpoint variant) this local config selects. Empty means "no choice": the platform's
   * fallback rule answers. Sent as the `X-Mock-Case` request header, so the name must be ASCII.
   * Alias: `case`.
   */
  caseName?: string;
  /** Per-endpoint Case choices, e.g. `{ "POST /api/pay": "card-declined" }`. Wins over `caseName`. */
  cases?: Record<string, string>;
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
  caseName: string;
  cases: Record<string, string>;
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
/** Internal marker header carrying the locally selected Case. Never set it by hand in business code. */
export declare const MOCK_CASE_HEADER: 'X-Mock-Case';
/** Environment header the platform requires on every mocked request. */
export declare const MOCK_ENV_HEADER: 'X-Mock-Env';
export declare const SENSITIVE_HEADERS: readonly string[];
export declare const DEFAULT_CONFIG: ResolvedMockClientConfig;
/** Dev-server proxy target default, used by the Vite plugin only. */
export declare const DEFAULT_PLATFORM_BASE: string;

export declare function normalizePathList(list: unknown): string[];
export declare function isCatchAllPath(entry: string): boolean;
export declare function findCatchAllPaths(list: unknown): string[];
/**
 * Trims a Case name and rejects anything that could not travel as an HTTP header value
 * (control characters, non-ASCII, over 64 chars). Returns `''` for an empty value.
 */
export declare function normalizeCaseName(value: unknown, label?: string): string;
/** Normalizes an endpoint key to `METHOD /path`; `GET /api/x`, `get /api/x`, `/api/x`, `ANY /api/x`. */
export declare function normalizeCaseKey(key: unknown): string;
/** Normalizes a `{ "POST /api/pay": "declined" }` map; keys and values are both validated. */
export declare function normalizeCaseMap(input: unknown): Record<string, string>;
/** Does an endpoint key match this method+path (supports the same wildcards as `paths`)? */
export declare function caseKeyMatches(key: string, method?: string, pathname?: string): boolean;
/** Most specific Case for a request; pinned `METHOD /path` beats a broader `ANY`/wildcard entry. */
export declare function pickCaseForRequest(
  cases: Record<string, string> | undefined,
  method?: string,
  pathname?: string
): string;
/** Non-throwing check used for platform-supplied names; false when it could not be a header value. */
export declare function isSafeCaseName(value: unknown): boolean;
/**
 * Defensive reader of the platform's additive `interfaces[].cases[]` view: malformed entries are
 * dropped and unknown shapes degrade to an empty list, because it is data, not a human's config file.
 */
export declare function normalizeInterfaces(input: unknown): PlatformMockInterface[];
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
