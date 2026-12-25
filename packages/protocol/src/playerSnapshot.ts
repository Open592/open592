/** Current schema version for serialized {@link PlayerSnapshot} payloads. */
export const PLAYER_SNAPSHOT_SCHEMA_VERSION = 1;

/** Lumbridge castle courtyard default spawn location. */
export const LUMBRIDGE_SPAWN: {
  readonly x: number;
  readonly z: number;
  readonly plane: number;
} = {
  x: 3222,
  z: 3218,
  plane: 0,
};

/** All 24 named revision-592 skills in wire order (enum 680). */
export const SKILL_NAMES: readonly string[] = [
  "attack",
  "defence",
  "strength",
  "hitpoints",
  "ranged",
  "prayer",
  "magic",
  "cooking",
  "woodcutting",
  "fletching",
  "fishing",
  "firemaking",
  "crafting",
  "smithing",
  "mining",
  "herblore",
  "agility",
  "thieving",
  "slayer",
  "farming",
  "runecrafting",
  "hunter",
  "construction",
  "summoning",
];

/** Maximum standard skill level supported by the 592 XP table. */
export const MAX_SKILL_LEVEL = 99;

function buildXpTable(): readonly number[] {
  const table: number[] = [];
  let points = 0;
  for (let level = 1; level <= MAX_SKILL_LEVEL; level += 1) {
    points += Math.floor(level + 300 * 2 ** (level / 7));
    table.push(Math.floor(points / 4));
  }
  return table;
}

const XP_TABLE: readonly number[] = buildXpTable();

/** Computes the exact revision-592 minimum XP for {@code level} (1..99). */
export function xpForLevel(level: number): number {
  if (level <= 1) {
    return 0;
  }
  const clamped = Math.min(level, MAX_SKILL_LEVEL);
  return XP_TABLE[clamped - 2] ?? 0;
}

/** Single skill entry transmitted via {@code UPDATE_STAT} and stored in snapshots. */
export interface SkillStat {
  /** Skill id (0..23). */
  readonly id: number;
  /** Current skill level (1..99). */
  readonly level: number;
  /** Total experience points matching {@link level}. */
  readonly experience: number;
}

/** JSON/RPC-safe representation of a player's character visual appearance. */
export interface AppearanceSnapshot {
  /** Female gender flag ({@code false} = male, {@code true} = female). */
  readonly female: boolean;
  /** Render/animation set id (BAS); 1426 is the standard unarmed biped set. */
  readonly bas: number;
  /** Identity kit pairs {@code [slotIndex, kitId]} for slots 0..11. */
  readonly body: readonly (readonly [number, number])[];
  /** Five recolour palette indices (hair, torso, legs, feet, skin). */
  readonly colours: readonly [number, number, number, number, number];
}

/** Serializable, immutable player game state persisted in SQL and transferred over Cap'n Web RPC. */
export interface PlayerSnapshot {
  /** Schema version enabling forward-compatible save upcasting. */
  readonly schemaVersion: number;
  /** Absolute X coordinate. */
  readonly x: number;
  /** Absolute Z coordinate. */
  readonly z: number;
  /** Plane index (0..3). */
  readonly plane: number;
  /** Character visual appearance configuration. */
  readonly appearance: AppearanceSnapshot;
  /** All 24 skill levels and experience values. */
  readonly skills: readonly SkillStat[];
  /** Current run energy percentage (0..100). */
  readonly runEnergy: number;
  /** Current carried weight in kilograms. */
  readonly weight: number;
  /** Persisted player variables as {@code [varpId, value]} pairs. */
  readonly varps: readonly (readonly [number, number])[];
  /** Persisted player varbits as {@code [varbitId, value]} pairs. */
  readonly varbits: readonly (readonly [number, number])[];
}

/** Creates the classic default male Lumbridge appearance snapshot. */
export function createDefaultAppearanceSnapshot(): AppearanceSnapshot {
  return {
    female: false,
    bas: 1426,
    body: [
      [4, 18],
      [6, 26],
      [7, 36],
      [8, 0],
      [9, 33],
      [10, 42],
      [11, 10],
    ],
    colours: [0, 0, 0, 0, 0],
  };
}

/** Creates a fresh Lumbridge {@link PlayerSnapshot} for newly created accounts. */
export function createDefaultPlayerSnapshot(): PlayerSnapshot {
  const skills: SkillStat[] = SKILL_NAMES.map((skillName, index) => {
    const level = skillName === "hitpoints" ? 10 : 1;
    return { id: index, level, experience: xpForLevel(level) };
  });
  return {
    schemaVersion: PLAYER_SNAPSHOT_SCHEMA_VERSION,
    x: LUMBRIDGE_SPAWN.x,
    z: LUMBRIDGE_SPAWN.z,
    plane: LUMBRIDGE_SPAWN.plane,
    appearance: createDefaultAppearanceSnapshot(),
    skills,
    runEnergy: 100,
    weight: 0,
    varps: [[173, 0]],
    varbits: [[4280, 1]],
  };
}

/** Computes total skill level across all entries in {@code skills}. */
export function computeTotalLevel(skills: readonly SkillStat[]): number {
  let total = 0;
  for (const skill of skills) {
    total += skill.level;
  }
  return total;
}

/** Computes the classic RuneScape combat level (including Summoning) for {@code skills}. */
export function computeCombatLevel(skills: readonly SkillStat[]): number {
  const byId = (id: number, fallback: number): number => skills[id]?.level ?? fallback;
  const attack = byId(0, 1);
  const defence = byId(1, 1);
  const strength = byId(2, 1);
  const hitpoints = byId(3, 10);
  const ranged = byId(4, 1);
  const prayer = byId(5, 1);
  const magic = byId(6, 1);
  const summoning = byId(23, 1);
  const base = 0.25 * (defence + hitpoints + Math.floor(prayer / 2) + Math.floor(summoning / 2));
  const melee = 0.325 * (attack + strength);
  const range = 0.325 * Math.floor(ranged * 1.5);
  const mage = 0.325 * Math.floor(magic * 1.5);
  return Math.max(3, Math.floor(base + Math.max(melee, range, mage)));
}

/** Serializes a {@link PlayerSnapshot} to canonical JSON for database persistence. */
export function serializePlayerSnapshot(snapshot: PlayerSnapshot): string {
  return JSON.stringify(snapshot);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function readIntPairArray(raw: unknown, fieldName: string): readonly (readonly [number, number])[] {
  if (!Array.isArray(raw)) {
    throw new TypeError(`Invalid PlayerSnapshot.${fieldName}: expected array.`);
  }
  const result: Array<readonly [number, number]> = [];
  for (const entry of raw) {
    if (
      !Array.isArray(entry) ||
      entry.length !== 2 ||
      typeof entry[0] !== "number" ||
      typeof entry[1] !== "number"
    ) {
      throw new Error(`Invalid PlayerSnapshot.${fieldName} entry.`);
    }
    result.push([entry[0], entry[1]]);
  }
  return result;
}

/** Parses and validates a JSON string back into a {@link PlayerSnapshot}. */
export function deserializePlayerSnapshot(json: string): PlayerSnapshot {
  const parsed: unknown = JSON.parse(json);
  if (!isRecord(parsed)) {
    throw new Error("Invalid PlayerSnapshot: expected object.");
  }
  const schemaVersion = parsed["schemaVersion"];
  const x = parsed["x"];
  const z = parsed["z"];
  const plane = parsed["plane"];
  const runEnergy = parsed["runEnergy"];
  const weight = parsed["weight"];
  const rawAppearance = parsed["appearance"];
  const rawSkills = parsed["skills"];

  if (
    typeof schemaVersion !== "number" ||
    typeof x !== "number" ||
    typeof z !== "number" ||
    typeof plane !== "number" ||
    typeof runEnergy !== "number" ||
    typeof weight !== "number" ||
    !isRecord(rawAppearance) ||
    !Array.isArray(rawSkills)
  ) {
    throw new Error("Invalid PlayerSnapshot: missing required scalar or nested fields.");
  }

  const female = rawAppearance["female"];
  const bas = rawAppearance["bas"];
  const rawColours = rawAppearance["colours"];
  if (
    typeof female !== "boolean" ||
    typeof bas !== "number" ||
    !Array.isArray(rawColours) ||
    rawColours.length !== 5 ||
    rawColours.some((value) => typeof value !== "number")
  ) {
    throw new Error("Invalid PlayerSnapshot.appearance.");
  }

  const colours: readonly [number, number, number, number, number] = [
    Number(rawColours[0]),
    Number(rawColours[1]),
    Number(rawColours[2]),
    Number(rawColours[3]),
    Number(rawColours[4]),
  ];

  const skills: SkillStat[] = [];
  for (const item of rawSkills) {
    if (
      !isRecord(item) ||
      typeof item["id"] !== "number" ||
      typeof item["level"] !== "number" ||
      typeof item["experience"] !== "number"
    ) {
      throw new Error("Invalid PlayerSnapshot.skills entry.");
    }
    skills.push({
      id: item["id"],
      level: item["level"],
      experience: item["experience"],
    });
  }

  return {
    schemaVersion,
    x,
    z,
    plane,
    appearance: {
      female,
      bas,
      body: readIntPairArray(rawAppearance["body"], "appearance.body"),
      colours,
    },
    skills,
    runEnergy,
    weight,
    varps: readIntPairArray(parsed["varps"], "varps"),
    varbits: readIntPairArray(parsed["varbits"], "varbits"),
  };
}
