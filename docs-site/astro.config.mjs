import starlight from "@astrojs/starlight";
import mermaid from "astro-mermaid";
import { defineConfig } from "astro/config";

/** Astro Starlight site configuration rendering repository Markdown from docs/. */
export default defineConfig({
  site: "https://open592.github.io",
  integrations: [
    mermaid(),
    starlight({
      title: "Open592",
      description:
        "Clean-room revision 592 game server, deterministic client pipeline, and cross-platform native libraries.",
      social: [
        {
          icon: "github",
          label: "GitHub",
          href: "https://github.com/open592/open592",
        },
      ],
      customCss: ["./src/styles/custom.css"],
      sidebar: [
        {
          label: "Getting Started",
          items: [{ autogenerate: { directory: "getting-started" } }],
        },
        {
          label: "Engineering",
          items: [{ autogenerate: { directory: "engineering" } }],
        },
        {
          label: "Architecture",
          items: [
            "architecture/monorepo",
            "architecture/server",
            "architecture/content-and-engine",
            "architecture/coordinator-and-storage",
            "architecture/networking",
            "architecture/developer-tools",
            "architecture/client-pipeline",
            "architecture/signlink",
            "architecture/graphics",
            "architecture/natives",
          ],
        },
      ],
    }),
  ],
});
