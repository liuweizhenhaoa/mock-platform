import { defineStore } from 'pinia'
import { listEnvironments, listProjects } from '../api/projects'
import { pickScopedEnvironment } from '../utils/envRoute'

export const useProjectStore = defineStore('project', {
  state: () => ({
    projects: [],
    currentId: Number(localStorage.getItem('mock.projectId')) || null,
    environments: [],
    currentEnvironmentId: null,
    loading: false
  }),
  getters: {
    currentProject(state) {
      return state.projects.find((project) => project.id === state.currentId) || null
    },
    currentEnvironment(state) {
      return state.environments.find((environment) => environment.id === state.currentEnvironmentId) || null
    },
    currentEnvironmentCode() {
      return this.currentEnvironment?.code || ''
    },
    /**
     * Whether the active environment is production. The backend already returns the effective
     * flag (explicit value or the prod/production code heuristic), so the UI never re-derives it.
     */
    isProduction() {
      return this.currentEnvironment?.production === true
    }
  },
  actions: {
    async loadProjects() {
      this.loading = true
      try {
        const { data } = await listProjects()
        this.projects = data
        if (!this.projects.some((project) => project.id === this.currentId)) {
          this.currentId = this.projects.length ? this.projects[0].id : null
          this.persist()
        }
        if (this.currentId) {
          await this.loadEnvironments(this.currentId)
        } else {
          this.environments = []
          this.currentEnvironmentId = null
        }
      } finally {
        this.loading = false
      }
    },
    async loadEnvironments(projectId = this.currentId) {
      if (!projectId) {
        this.environments = []
        this.currentEnvironmentId = null
        return []
      }
      const { data } = await listEnvironments(projectId)
      if (this.currentId !== projectId) {
        return data || []
      }
      this.environments = data || []
      const storedId = Number(localStorage.getItem(`mock.environmentId.${projectId}`)) || null
      const chosen =
        this.environments.find((environment) => environment.id === storedId) ||
        this.environments.find((environment) => environment.isDefault) ||
        this.environments[0] ||
        null
      this.currentEnvironmentId = chosen ? chosen.id : null
      return this.environments
    },
    async selectProject(id) {
      if (this.currentId === id && this.environments.length) {
        return this.environments
      }
      this.currentId = id
      this.environments = []
      this.currentEnvironmentId = null
      this.persist()
      return this.loadEnvironments(id)
    },
    /**
     * Resolves a shareable URL scope (/p/:projectCode/e/:envCode) into store state.
     * Returns null when the link points at a project/environment that no longer exists,
     * so the router can fall back instead of silently showing another scope's data.
     */
    async applyRoute(projectCode, environmentCode) {
      if (!this.projects.length) {
        await this.loadProjects()
      }
      const project = this.projects.find((item) => item.code === projectCode)
      if (!project) return null
      if (this.currentId !== project.id || !this.environments.length) {
        this.currentId = project.id
        this.environments = []
        this.currentEnvironmentId = null
        this.persist()
        await this.loadEnvironments(project.id)
      }
      const environment = pickScopedEnvironment(
        this.environments,
        environmentCode,
        this.currentEnvironmentId
      )
      if (!environment) return null
      this.selectEnvironment(environment.id)
      return { project, environment }
    },
    selectEnvironment(id) {
      this.currentEnvironmentId = id
      if (this.currentId && id) {
        localStorage.setItem(`mock.environmentId.${this.currentId}`, String(id))
      }
    },
    persist() {
      if (this.currentId) {
        localStorage.setItem('mock.projectId', String(this.currentId))
      } else {
        localStorage.removeItem('mock.projectId')
      }
    }
  }
})
