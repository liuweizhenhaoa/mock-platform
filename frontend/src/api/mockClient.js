import api, { READ_TIMEOUT_MS } from './client'

/**
 * The read-only answer the browser SDK gets. The 前端接入 page shows this exact payload so the
 * copy-paste snippets are generated from the platform's real rules instead of a second, drifting
 * implementation of the whitelist logic.
 *
 * `skipGlobalError` because a disabled/unknown scope is a normal state here (200 + enabled:false)
 * and a failure is rendered inline with its code and remediation.
 */
export const getMockClientConfig = (projectCode, envCode) =>
  api.get('/mock-client/config', {
    params: { projectCode, envCode },
    timeout: READ_TIMEOUT_MS,
    skipGlobalError: true
  })
