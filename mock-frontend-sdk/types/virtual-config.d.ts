/**
 * Ambient declaration for the config module the Vite plugin serves.
 *
 * Add it once to a TypeScript project (tsconfig `include` or a `vite-env.d.ts` reference) so
 * `import mockConfig from 'virtual:mock-platform/config'` type-checks:
 *
 *   { "include": ["src", "node_modules/mock-frontend-sdk/types/virtual-config.d.ts"] }
 */
declare module 'virtual:mock-platform/config' {
  import type { ResolvedMockClientConfig } from './config';

  /**
   * The normalized content of mock.config.json — the same object the dev proxy entries were built
   * from. On a production build (`productionStrategy: strip` / `guard`) only `enabled: false` is
   * emitted, so the bundle cannot disclose the project code or the mock path whitelist.
   */
  const mockConfig: ResolvedMockClientConfig | { enabled: false };
  export default mockConfig;
}
