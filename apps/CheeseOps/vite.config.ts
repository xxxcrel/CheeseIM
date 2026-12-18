import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";

const opsApiTarget = process.env.CHEESEOPS_API_TARGET || "http://127.0.0.1:18090";

export default defineConfig({
  server: {
    host: process.env.CHEESEOPS_HOST || "127.0.0.1",
    port: Number(process.env.CHEESEOPS_PORT) || 5180,
    strictPort: true,
    proxy: {
      "/ops-api": {
        target: opsApiTarget,
        changeOrigin: true,
      },
    },
  },
  plugins: [react(), tailwindcss()],
});
