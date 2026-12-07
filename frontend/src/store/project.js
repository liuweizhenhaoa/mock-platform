import { defineStore } from 'pinia'
import { listProjects } from '../api/projects'

export const useProjectStore = defineStore('project', {
  state: () => ({
    projects: [],
    currentId: Number(localStorage.getItem('mock.projectId')) || null,
    loading: false
  }),
  getters: {
    currentProject(state) {
      return state.projects.find((project) => project.id === state.currentId) || null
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
      } finally {
        this.loading = false
      }
    },
    selectProject(id) {
      this.currentId = id
      this.persist()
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
