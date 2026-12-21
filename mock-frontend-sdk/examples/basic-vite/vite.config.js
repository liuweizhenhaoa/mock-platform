// 最小接入配置：SDK 路线（浏览器按平台实时下发的路径改写，MISS 自动回退真实后端）。
// 唯一需要改的就是 mock.config.json —— 由 `mockctl frontend init DEMO --env dev --out .` 生成。
import { defineConfig } from 'vite';
import { mockPlatformPlugin } from 'mock-frontend-sdk/vite';

export default defineConfig({
  plugins: [
    // proxyRulePaths: false = SDK 路线。留空（默认）即插件路线：插件按 paths 代理，零业务代码。
    mockPlatformPlugin({ proxyRulePaths: false })
  ],
  server: {
    host: '127.0.0.1',
    port: 5399,
    strictPort: true,
    // 未被 mock 的 /api 请求落在这里，用来看 fallbackOn404 的真实效果。
    proxy: {
      '/api': { target: 'http://127.0.0.1:5398', changeOrigin: true }
    }
  }
});
