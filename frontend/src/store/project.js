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
     * An unknown environment falls back to the default one and reports it, so the router can
     * keep the same page under a valid scope and explain the substitution.
     */
    async applyRoute(projectCode, environmentCode) {
      if (!this.projects.length) {
        await this.loadProjects()
      }
      const project = this.projects.find((item) => item.code === projectCode)
      if (!project) return { status: 'PROJECT_NOT_FOUND' }
      if (this.currentId !== project.id || !this.environments.length) {
        this.currentId = project.id
        this.environments = []
        this.currentEnvironmentId = null
        this.persist()
        await this.loadEnvironments(project.id)
      }
      const requested = String(environmentCode || '').trim()
      if (requested) {
        const exact = this.environments.find((environment) => environment.code === requested)
        if (exact) {
          this.selectEnvironment(exact.id)
          return { status: 'OK', project, environment: exact }
        }
        const fallback =
          this.environments.find((environment) => environment.isDefault)
          || this.environments.find((environment) => environment.id === this.currentEnvironmentId)
          || this.environments[0]
          || null
        if (!fallback) return { status: 'NO_ENVIRONMENT', project }
        this.selectEnvironment(fallback.id)
        return { status: 'ENV_FALLBACK', project, environment: fallback, requested }
      }
      const environment = pickScopedEnvironment(
        this.environments,
        '',
        this.currentEnvironmentId
      )
      if (!environment) return { status: 'NO_ENVIRONMENT', project }
      this.selectEnvironment(environment.id)
      return { status: 'OK', project, environment }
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
