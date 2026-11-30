import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', 'VENUS_')
  return {
    plugins: [vue()],
    server: {
      proxy: {
        '/api': env.VENUS_BACKEND_URL || 'http://127.0.0.1:8090',
      },
    },
  }
})
