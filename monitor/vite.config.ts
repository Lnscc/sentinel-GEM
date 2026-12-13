import { loadEnv, normalizePath, type Plugin } from "vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig(({ mode }) => {
  let base = "/";
  const mapModuleUrl: Plugin = {
    name: "live-map-module-url",
    configResolved(config) { base = config.base; },
    transformIndexHtml: {
      order: "post",
      handler(_, context) {
        const chunk = Object.values(context.bundle ?? {}).find((entry) => entry.type === "chunk"
          && normalizePath(entry.facadeModuleId ?? "").endsWith("/features/live-map/LiveMap.tsx"));
        if (context.bundle && !chunk) throw new Error("LiveMap chunk missing from the production bundle");
        return [{ tag: "meta", attrs: {
          name: "live-map-module",
          content: base + (chunk?.fileName ?? "src/features/live-map/LiveMap.tsx"),
        } }];
      },
    },
  };
  const engineUrl = loadEnv(mode, ".", "").ENGINE_URL || "http://localhost:8080";
  const proxy = {
    "/api": {
      target: engineUrl,
      changeOrigin: true,
      rewrite: (path: string) => path.replace(/^\/api/, ""),
    },
  };

  return {
    plugins: [react(), mapModuleUrl],
    test: {
      include: ["src/**/*.test.{ts,tsx}"],
      environment: "jsdom",
      setupFiles: "./src/testSetup.ts",
    },
    server: { proxy },
    preview: { proxy },
  };
});
