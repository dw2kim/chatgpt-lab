import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'

// The browser talks only to Vite (:5173). Vite forwards API calls to the Spring app (:8080),
// so the page and the API look like one origin: no CORS setup needed in Spring.
// API_URL picks another instance, e.g. API_URL=http://localhost:8081 npm run dev.
export default defineConfig(({ mode }) => {
  const api = loadEnv(mode, '.', 'API_').API_URL || 'http://localhost:8080'
  return {
    plugins: [react()],
    server: {
      proxy: {
        '/chats': api,
        '/runs': api,
      },
    },
  }
})
