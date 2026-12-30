import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
const host = process.env.TAURI_DEV_HOST;
export default defineConfig({
  plugins: [vue()],
  server: {
    port: 1420,
    strictPort: true,
    host: host || "localhost",
    watch: { ignored: ["**/src-tauri/**"] },
  },
});
