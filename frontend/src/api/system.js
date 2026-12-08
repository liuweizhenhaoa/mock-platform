import api, { READ_TIMEOUT_MS } from './client'

// The overview renders service health inline, so skip the global toast.
export const getHealth = () => api.get('/health', { timeout: READ_TIMEOUT_MS, skipGlobalError: true })
