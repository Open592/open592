import { docsSchema } from "@astrojs/starlight/schema";
import { glob } from "astro/loaders";
import { defineCollection } from "astro:content";

/** Content collections loading Markdown documentation directly from repository docs/. */
export const collections = {
  docs: defineCollection({
    loader: glob({
      base: "../docs",
      pattern: "**/[^_]*.{md,mdx}",
    }),
    schema: docsSchema(),
  }),
};
