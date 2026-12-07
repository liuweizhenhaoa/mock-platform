import api from './client'

export const exportProject = (id) =>
  api.get(`/projects/${id}/export`, { responseType: 'blob', timeout: 60000 })

export const dryRunImport = (file) => {
  const form = new FormData()
  form.append('file', file)
  return api.post('/import/dry-run', form, { timeout: 60000 })
}

export const executeImport = (file, mode) => {
  const form = new FormData()
  form.append('file', file)
  if (mode) form.append('mode', mode)
  return api.post('/import/execute', form, { timeout: 120000 })
}
