import { defineConfig, type ProxyOptions } from 'vite'
import vue from '@vitejs/plugin-vue'

const backend = 'http://127.0.0.1:8081'

const proxy: Record<string, ProxyOptions> = {
  '/api': {
    target: backend,
    changeOrigin: true,
  },
  // SEI / OSD 实时推送：/ws/sei -> Spring WebSocket
  '/ws': {
    target: backend.replace(/^http/, 'ws'),
    changeOrigin: true,
    ws: true,
  },
}

export default defineConfig({
  plugins: [vue()],
  server: {
    host: '0.0.0.0',
    port: 9090,
    strictPort: true,
    proxy,
  },
  preview: {
    host: '0.0.0.0',
    port: 9090,
    strictPort: true,
    proxy,
  },
})
