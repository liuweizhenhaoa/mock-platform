import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { execSync } from 'node:child_process'

function gitShortHash() {
  try {
    return execSync('git rev-parse --short HEAD', {
      cwd: process.cwd(),
      stdio: ['ignore', 'pipe', 'ignore']
    }).toString().trim()
  } catch (error) {
    return 'unknown'
  }
}

const buildHash = gitShortHash()
const startedAt = new Date().toISOString()

const backend = process.env.BACKEND_PORT
  ? `http://127.0.0.1:${process.env.BACKEND_PORT}`
  : 'http://127.0.0.1:8081'

const proxy = {
  '/api': { target: backend, changeOrigin: true },
  '/mock': { target: backend, changeOrigin: true }
}

export default defineConfig({
  plugins: [vue()],
  define: {
    __APP_BUILD_HASH__: JSON.stringify(buildHash),
    __APP_STARTED_AT__: JSON.stringify(startedAt)
  },
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy
  },
  preview: {
    host: '127.0.0.1',
    port: 4173,
    proxy
  },
  build: {
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('/element-plus/')) return 'element-plus'
          if (
            id.includes('/@vue/')
            || id.includes('/vue/')
            || id.includes('/vue-router/')
            || id.includes('/pinia/')
          ) {
            return 'vue-vendor'
          }
          return 'vendor'
        }
      }
    }
  }
})
