import { docsSchema } from "@astrojs/starlight/schema";
import { defineCollection } from "astro:content";
import { glob } from "astro/loaders";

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
