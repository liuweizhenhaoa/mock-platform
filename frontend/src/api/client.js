import axios from 'axios'
import { ElMessage } from 'element-plus'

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

    const message =
      error.response?.data?.message || error.message || '请求失败'
    if (!error.config?.skipGlobalError) {
      ElMessage.error(message)
    }
    return Promise.reject(error)
  }
)

export default api
