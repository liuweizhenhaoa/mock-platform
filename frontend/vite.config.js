import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const backend = process.env.BACKEND_PORT
  ? `http://localhost:${process.env.BACKEND_PORT}`
  : 'http://localhost:8080'

const proxy = {
  '/api': { target: backend, changeOrigin: true },
  '/mock': { target: backend, changeOrigin: true }
}

export default defineConfig({
  plugins: [vue()],
  server: {
    host: '0.0.0.0',
    port: 5173,
    proxy
  },
  preview: {
    host: '0.0.0.0',
    port: 4173,
    proxy
  }
})
