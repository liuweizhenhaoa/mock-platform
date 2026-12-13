import api from './client'

// This deployment runs in local single-user mode; the shell only needs the fixed identity.
export const me = () => api.get('/auth/me')
