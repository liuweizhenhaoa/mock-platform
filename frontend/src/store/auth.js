import { defineStore } from 'pinia'
import * as authApi from '../api/auth'

export const useAuthStore = defineStore('auth', {
  state: () => ({
    user: null,
    checked: false
  }),
  getters: {
    isAuthenticated: (state) => Boolean(state.user),
    isLocal: (state) => state.user?.mode === 'local',
    displayName: (state) => state.user?.displayName || state.user?.username || ''
  },
  actions: {
    async login(username, password) {
      const { data } = await authApi.login(username, password)
      this.user = data
      this.checked = true
      return data
    },
    async changePassword(oldPassword, newPassword) {
      const { data } = await authApi.changePassword(oldPassword, newPassword)
      if (this.user) {
        this.user.mustChangePassword = Boolean(data?.mustChangePassword)
      }
      return data
    },
    async fetchMe() {
      try {
        const { data } = await authApi.me()
        this.user = data?.authenticated ? data : null
      } catch (error) {
        this.user = null
      } finally {
        this.checked = true
      }
    },
    async logout() {
      try {
        await authApi.logout()
      } finally {
        this.user = null
        this.checked = true
      }
    }
  }
})
