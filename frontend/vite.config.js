import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// Vite 开发服务器配置
// 本机演示默认前端 5175、后端 8081；SERVER_PORT 可同时覆盖代理目标。
const backendPort = Number(process.env.SERVER_PORT || 8081)
if (!Number.isInteger(backendPort) || backendPort < 1 || backendPort > 65535) {
  throw new Error('SERVER_PORT must be an integer between 1 and 65535')
}
const backendTarget = `http://127.0.0.1:${backendPort}`
export default defineConfig({
  plugins: [vue()],
  build: {
    rollupOptions: {
      output: {
        // 第三方库分包：依赖不变则 chunk 缓存复用，主包更小
        manualChunks(id) {
          if (!id.includes('node_modules')) return
          if (id.includes('highlight.js')) return 'vendor-hljs'
          if (id.includes('marked')) return 'vendor-marked'
          if (id.includes('vue')) return 'vendor-vue'
        }
      }
    }
  },
  server: {
    host: '127.0.0.1',
    port: 5175,
    strictPort: true,
    proxy: {
      '/chat': {
        target: backendTarget,
        changeOrigin: true,
        ws: true
      },
      '/rag': {
        target: backendTarget,
        changeOrigin: true
      },
      '/models': {
        target: backendTarget,
        changeOrigin: true
      },
      '/api': {
        target: backendTarget,
        changeOrigin: true
      }
    }
  }
})
