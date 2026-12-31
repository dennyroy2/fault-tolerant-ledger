import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

// `npm run dev` serves the page with hot reload and sends /api to the
// dashboard server (`npm run server`, port 3000), which holds the token.
export default defineConfig({
  plugins: [react()],
  server: { port: 5173, proxy: { "/api": "http://127.0.0.1:3000" } },
  test: { include: ["src/**/*.test.ts"] },
});
