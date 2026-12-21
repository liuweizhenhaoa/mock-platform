/**
 * Production build stub. The Vite plugin aliases `mock-frontend-sdk` to this module when
 * `vite build` runs with the default `productionStrategy: 'strip'`, so no interception code —
 * and no mock configuration — ends up in the shipped bundle.
 *
 * Keeping the same exported names means application code needs no environment branch.
 */
export const SDK_VERSION = '1.1.0-stub';

/** No-op install: returns an inert handle so callers can keep their dev wiring in place. */
export function installMockClient() {
  return {
    version: SDK_VERSION,
    config: {},
    ready: Promise.resolve({ enabled: false, reason: 'production build: SDK stripped' }),
    refresh() {
      return Promise.resolve({ enabled: false, reason: 'production build: SDK stripped' });
    },
    setEnv() {
      return Promise.resolve({ enabled: false, reason: 'production build: SDK stripped' });
    },
    setProject() {
      return Promise.resolve({ enabled: false, reason: 'production build: SDK stripped' });
    },
    /** Case switching is inert here on purpose: a shipped build must not offer a mock dial. */
    setCase() {
      return { global: '', byEndpoint: {}, file: { global: '', byEndpoint: {} }, source: 'none' };
    },
    getCase() {
      return { global: '', byEndpoint: {}, file: { global: '', byEndpoint: {} }, source: 'none' };
    },
    clearCases() {
      return { global: '', byEndpoint: {}, file: { global: '', byEndpoint: {} }, source: 'none' };
    },
    caseFor() {
      return '';
    },
    /** No platform catalogue and no hit log: a stripped build never sees mock traffic. */
    getInterfaces() {
      return [];
    },
    recentHits() {
      return [];
    },
    updateConfig() {
      return { enabled: false, reason: 'production build: SDK stripped' };
    },
    getStatus() {
      return {
        installed: false,
        enabled: false,
        stripped: true,
        caseSelection: {
          global: '', byEndpoint: {}, file: { global: '', byEndpoint: {} }, source: 'none'
        },
        reason: 'production build: SDK stripped'
      };
    },
    uninstall() {
      return false;
    }
  };
}

export const normalizeConfig = (config = {}) => config;
export const mockPlatformPlugin = () => ({ name: 'mock-frontend-sdk-stub' });
export const viteMockPlugin = mockPlatformPlugin;
export default installMockClient;
