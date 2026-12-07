import { defineStore } from 'pinia'
import { listEnvironments, listProjects } from '../api/projects'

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
    selectProject(id) {
      if (this.currentId === id) return
      this.currentId = id
      this.environments = []
      this.currentEnvironmentId = null
      this.persist()
      this.loadEnvironments(id)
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
