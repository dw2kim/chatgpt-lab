import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// The browser talks only to Vite (:5173). Vite forwards API calls to the Spring app (:8080),
// so the page and the API look like one origin: no CORS setup needed in Spring.
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/chats': 'http://localhost:8080',
      '/runs': 'http://localhost:8080',
    },
  },
})
