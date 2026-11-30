import { defineConfig } from 'vite'

export default defineConfig({
  server: {
    host: '127.0.0.1',
    proxy: {
      '/api': { target: process.env.GOVERNANCE_API_URL ?? 'http://127.0.0.1:18080' },
    },
  },
})
