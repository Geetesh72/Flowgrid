import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
const local = {
  host: "127.0.0.1",
  strictPort: true,
  proxy: { "/api": "http://127.0.0.1:8080" },
};
export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: local,
  preview: local,
  test: { environment: "jsdom", testTimeout: 10000 },
});
