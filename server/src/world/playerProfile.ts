import { createDefaultMaleAppearance } from "./playerAppearance.ts";
import type { PlayerAppearance } from "./playerAppearance.ts";

/** Lumbridge castle courtyard default spawn location. */
export const LUMBRIDGE_SPAWN = {
  x: 3222,
  z: 3218,
  plane: 0,
} as const;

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

/** Single skill entry transmitted via {@code UPDATE_STAT}. */
export interface SkillStat {
  /** Skill id (0..23). */
  readonly id: number;
  /** Current skill level (1..99). */
  readonly level: number;
  /** Total experience points matching {@link level}. */
  readonly experience: number;
}

/** Account state loaded for an entering player session. */
export interface PlayerProfile {
  /** Login username. */
  readonly username: string;
  /** Whether the account has members privileges. */
  readonly member: boolean;
  /** Staff rights level (0 player, 1 mod, 2 admin). */
  readonly rights: number;
  /** Spawn absolute X coordinate. */
  readonly spawnX: number;
  /** Spawn absolute Z coordinate. */
  readonly spawnZ: number;
  /** Spawn plane (0..3). */
  readonly spawnPlane: number;
  /** Character visual appearance. */
  readonly appearance: PlayerAppearance;
  /** All 24 initial skill states. */
  readonly skills: readonly SkillStat[];
  /** Starting run energy percentage (0..100). */
  readonly runEnergy: number;
  /** Starting carried weight in kilograms. */
  readonly weight: number;
  /** Initial player variables (varp id -> value). */
  readonly varps: ReadonlyMap<number, number>;
  /** Initial player varbits (varbit id -> value). */
  readonly varbits: ReadonlyMap<number, number>;
  /** Welcome messages sent to the chatbox on login. */
  readonly welcomeMessages: readonly string[];
}

/** Creates a fresh Lumbridge player profile for {@code username}. */
export function createDefaultProfile(username: string): PlayerProfile {
  const cleanName = username.trim().length > 0 ? username.trim() : "Player";
  const skills: SkillStat[] = SKILL_NAMES.map((skillName, index) => {
    const level = skillName === "hitpoints" ? 10 : 1;
    return { id: index, level, experience: xpForLevel(level) };
  });
  return {
    username: cleanName,
    member: true,
    rights: 0,
    spawnX: LUMBRIDGE_SPAWN.x,
    spawnZ: LUMBRIDGE_SPAWN.z,
    spawnPlane: LUMBRIDGE_SPAWN.plane,
    appearance: createDefaultMaleAppearance(cleanName, 3),
    skills,
    runEnergy: 100,
    weight: 0,
    varps: new Map<number, number>([[173, 0]]),
    varbits: new Map<number, number>([[4280, 1]]),
    welcomeMessages: ["Welcome to RuneScape."],
  };
}
