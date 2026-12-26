import { defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'

// In dev, the page runs on Vite and forwards API and WebSocket calls to the
// web app on :8080. In production both share one origin, so no proxy is needed.
export default defineConfig({
  plugins: [react()],
  // Two pages: the placeholder, and the live page that web serves at / when itwillf.live is true.
  build: {
    rolldownOptions: { input: ['index.html', 'live.html'] },
  },
  test: {
    include: ['src/**/*.test.{ts,tsx}'],
  },
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/ws': { target: 'ws://localhost:8080', ws: true },
    },
  },
})
