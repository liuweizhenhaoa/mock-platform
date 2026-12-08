import axios from 'axios'
import { ElMessage } from 'element-plus'

// Read-only list endpoints answer in well under a second on a healthy backend.
// A shorter budget surfaces a stuck request as an error state instead of an
// indefinitely spinning empty table.
export const READ_TIMEOUT_MS = 10000

// Human-readable failure reason for inline error states and global toasts.
// Axios' own messages ("timeout of 10000ms exceeded") are not actionable.
export function describeApiError(error, fallback = '请求失败') {
  if (!error) return fallback
  const timedOut =
    error.code === 'ECONNABORTED' ||
    error.code === 'ETIMEDOUT' ||
    /timeout/i.test(error.message || '')
  if (timedOut) {
    return `请求超时（${error.config?.timeout || READ_TIMEOUT_MS}ms），后端未响应，请稍后重试`
  }
  if (error.code === 'ERR_NETWORK') {
    return '无法连接后端服务，请确认 8081 端口的 mock-platform 正在运行'
  }
  return error.response?.data?.message || error.message || fallback
}

const api = axios.create({
  baseURL: '/api',
  timeout: 20000,
  withCredentials: true
})

api.interceptors.response.use(
  (response) => response,
  (error) => {
    const status = error.response?.status
    const url = error.config?.url || ''

    if (status === 401) {
      if (!url.includes('/auth/login')) {
        import('../store/auth').then(({ useAuthStore }) => {
          useAuthStore().user = null
        })
        import('../router').then(({ default: router }) => {
          if (router.currentRoute.value.path !== '/login') {
            router.push({ path: '/login', query: { redirect: router.currentRoute.value.fullPath } })
          }
        })
      }
      return Promise.reject(error)
    }

    if (status === 403 && error.response?.data?.code === 'PASSWORD_CHANGE_REQUIRED') {
      import('../store/auth').then(({ useAuthStore }) => {
        const auth = useAuthStore()
        if (auth.user) auth.user.mustChangePassword = true
      })
      import('../router').then(({ default: router }) => {
        if (router.currentRoute.value.path !== '/change-password') {
          router.push('/change-password')
        }
      })
      return Promise.reject(error)
    }

    const message = describeApiError(error)
    if (!error.config?.skipGlobalError) {
      ElMessage.error(message)
    }
    return Promise.reject(error)
  }
)

export default api
