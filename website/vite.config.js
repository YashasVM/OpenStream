import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  // The logo is imported straight from ../brand, so the dev server must be allowed to read it.
  server: { fs: { allow: [".."] } },
});
