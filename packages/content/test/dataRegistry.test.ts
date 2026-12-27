import { describe, expect, it } from "vitest";

import {
  ANIM_SYMBOL,
  LANDMARK_SYMBOL,
  SOUND_SYMBOL,
  SPOTANIM_SYMBOL,
  loadContentData,
  parseIdRegistryYaml,
  parseLocationsYaml,
} from "../src/index.ts";

describe("YAML 1.2 symbolic ID and location registries (data/)", () => {
  it("loads all data/ids/*.yaml and data/locations.yaml entries in exact sync with typed symbol unions", () => {
    const { symbols, locations } = loadContentData();

    const yamlAnims = symbols.entries("anim").map(([name]) => name);
    expect(yamlAnims.toSorted()).toEqual(Object.keys(ANIM_SYMBOL).toSorted());
    expect(symbols.resolve("anim", ANIM_SYMBOL.teleport_tablet_break)).toBe(9597);
    expect(symbols.resolve("anim", ANIM_SYMBOL.teleport_standard_depart)).toBe(8939);

    const yamlSpotAnims = symbols.entries("spotanim").map(([name]) => name);
    expect(yamlSpotAnims.toSorted()).toEqual(Object.keys(SPOTANIM_SYMBOL).toSorted());
    expect(symbols.resolve("spotanim", SPOTANIM_SYMBOL.teleport_tablet_glow)).toBe(1680);

    const yamlSounds = symbols.entries("sound").map(([name]) => name);
    expect(yamlSounds.toSorted()).toEqual(Object.keys(SOUND_SYMBOL).toSorted());
    expect(symbols.resolve("sound", SOUND_SYMBOL.teleport_tablet_break)).toBe(965);

    expect(locations.canonicalNames().toSorted()).toEqual(Object.keys(LANDMARK_SYMBOL).toSorted());
    expect(locations.resolve("grand_exchange")).toEqual({ x: 3164, z: 3485, plane: 0 });
    expect(locations.resolve("ge")).toEqual({ x: 3164, z: 3485, plane: 0 });
    expect(locations.resolve("lumby")).toEqual({ x: 3222, z: 3218, plane: 0 });
    expect(locations.resolve("alkharid")).toEqual({ x: 3293, z: 3174, plane: 0 });
    expect(locations.resolve("al_kharid")).toEqual({ x: 3293, z: 3174, plane: 0 });
  });

  it("enforces strict YAML 1.2 Core schema, unique keys, snake_case names, and coordinate bounds", () => {
    expect(() => parseIdRegistryYaml("foo: 1\nfoo: 2\n", "dup.yaml")).toThrow(/Invalid YAML 1\.2/u);
    expect(() => parseIdRegistryYaml("BadKey: 1\n", "case.yaml")).toThrow(/snake_case/u);
    expect(() => parseIdRegistryYaml("bad_val: -1\n", "neg.yaml")).toThrow(TypeError);
    expect(() => parseIdRegistryYaml("bad_str: yes\n", "core.yaml")).toThrow(TypeError);

    const parsedLocs = parseLocationsYaml(
      "hub:\n  x: 3200\n  z: 3200\n  aliases: [home]\n",
      "locs.yaml",
    );
    expect(parsedLocs.resolve("home")).toEqual({ x: 3200, z: 3200, plane: 0 });

    expect(() => parseLocationsYaml("bad:\n  x: 3200\n  z: 3200\n  plane: 4\n", "p.yaml")).toThrow(
      RangeError,
    );
    expect(() =>
      parseLocationsYaml(
        "a:\n  x: 3200\n  z: 3200\n  aliases: [shared]\nb:\n  x: 3201\n  z: 3201\n  aliases: [shared]\n",
        "dup-alias.yaml",
      ),
    ).toThrow(/Duplicate location alias/u);
  });
});
