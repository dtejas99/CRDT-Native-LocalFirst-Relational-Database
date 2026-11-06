import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The dashboard talks to the Spring Boot backend on port 8080 through this proxy,
// so the browser only ever sees http://localhost:5173.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: { '/api': 'http://localhost:8080' },
  },
});
