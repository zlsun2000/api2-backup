import { defineConfig, type ProxyOptions } from 'vite'
import vue from '@vitejs/plugin-vue'

const backend = 'http://127.0.0.1:8081'

const proxy: Record<string, ProxyOptions> = {
  '/api': {
    target: backend,
    changeOrigin: true,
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
