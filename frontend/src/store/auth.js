import { defineStore } from 'pinia'
import * as authApi from '../api/auth'

export const useAuthStore = defineStore('auth', {
  state: () => ({
    user: null,
    checked: false
  }),
  getters: {
    isLocal: (state) => state.user?.mode === 'local',
    displayName: (state) => state.user?.displayName || state.user?.username || ''
  },
  actions: {
    async fetchMe() {
      try {
        const { data } = await authApi.me()
        this.user = data?.authenticated ? data : null
      } catch (error) {
        this.user = null
      } finally {
        this.checked = true
      }
    }
  }
})
