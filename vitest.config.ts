import { defineConfig } from "vitest/config";
import type { ViteUserConfig } from "vitest/config";

const config: ViteUserConfig = defineConfig({
  test: {
    include: [
      "packages/*/test/**/*.test.ts",
      "services/*/test/**/*.test.ts",
      "server/test/**/*.test.ts",
      "scripts/**/*.test.ts",
    ],
    environment: "node",
  },
});

/** Vitest configuration covering TypeScript packages, server, and repository script tests. */
export default config;
