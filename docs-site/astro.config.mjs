import starlight from "@astrojs/starlight";
import { defineConfig } from "astro/config";
import mermaid from "astro-mermaid";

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
          items: [{ autogenerate: { directory: "architecture" } }],
        },
      ],
    }),
  ],
});
