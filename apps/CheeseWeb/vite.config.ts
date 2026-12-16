import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";

const apiTarget = process.env.CHEESEWEB_API_TARGET || "http://127.0.0.1:18079";
const wsTarget = process.env.CHEESEWEB_WS_TARGET || "ws://127.0.0.1:5147";

export default defineConfig({
  server: {
    host: process.env.CHEESEWEB_HOST || "0.0.0.0",
    port: Number(process.env.CHEESEWEB_PORT) || 5173,
    strictPort: true,
    proxy: {
      "/api": {
        target: apiTarget,
        changeOrigin: true,
      },
      "/ws": {
        target: wsTarget,
        ws: true,
        changeOrigin: true,
      },
    },
  },
  plugins: [react(), tailwindcss()],
});
