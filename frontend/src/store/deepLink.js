import { defineStore } from 'pinia'
import {
  emptyDeepLinkContext,
  mergeDeepLinkContext,
  persistDeepLinkContext,
  pickDeepLinkParams,
  readDeepLinkContext
} from '../utils/deepLink'

function safeStorage() {
  try {
    return typeof localStorage === 'undefined' ? null : localStorage
  } catch (error) {
    return null
  }
}

/**
 * Global cross-platform deep-link context (batch / traceId / runId). Hydrated from localStorage
 * so a deep link received on the root route survives refresh and later sidebar navigation.
 */
export const useDeepLinkStore = defineStore('deepLink', {
  state: () => readDeepLinkContext(safeStorage()),
  getters: {
    hasContext(state) {
      return Boolean(state.batch || state.traceId || state.runId)
    }
  },
  actions: {
    /** Stores the three known keys from a route query; blanks/unknown keys are ignored. */
    capture(query) {
      const picked = pickDeepLinkParams(query)
      if (!Object.keys(picked).length) return false
      const next = mergeDeepLinkContext(this.$state, picked)
      this.batch = next.batch
      this.traceId = next.traceId
      this.runId = next.runId
      persistDeepLinkContext(next, safeStorage())
      return true
    },
    clear() {
      const empty = emptyDeepLinkContext()
      this.batch = empty.batch
      this.traceId = empty.traceId
      this.runId = empty.runId
      persistDeepLinkContext(empty, safeStorage())
    }
  }
})
