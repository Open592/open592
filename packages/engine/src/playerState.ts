import { MAX_SKILL_LEVEL, SKILL_NAMES, computeCombatLevel, xpForLevel } from "@open592/protocol";
import type { SkillStat } from "@open592/protocol";

/** Initial persistent state used to hydrate a {@link PlayerState} instance. */
export interface InitialPlayerState {
  /** Skill table loaded from storage or default profile. */
  readonly skills: readonly SkillStat[];
  /** Persistent player variables ({@code varp}). */
  readonly varps: ReadonlyMap<number, number>;
  /** Persistent player varbits. */
  readonly varbits: ReadonlyMap<number, number>;
  /** Run energy percentage ({@code 0..100}). */
  readonly runEnergy: number;
  /** Carried weight in kilograms. */
  readonly weight: number;
}

/** Result returned when mutating a skill via {@link PlayerState.setSkill}. */
export interface SkillMutationResult {
  /** Updated skill stat record. */
  readonly stat: SkillStat;
  /** Recomputed combat level across the full skill table. */
  readonly combatLevel: number;
}

/** Pure transport-free live skill, variable, run-energy, and weight store for a {@link Player}. */
export class PlayerState {
  readonly #skills: SkillStat[];
  readonly #varps: Map<number, number>;
  readonly #varbits: Map<number, number>;
  #runEnergy: number;
  readonly #weight: number;

  /** Clones initial persistent values into mutable live state. */
  constructor(initial: InitialPlayerState) {
    this.#skills = initial.skills.map((skill) => ({ ...skill }));
    this.#varps = new Map<number, number>(initial.varps);
    this.#varbits = new Map<number, number>(initial.varbits);
    this.#runEnergy = initial.runEnergy;
    this.#weight = initial.weight;
  }

  /** Current live skill table. */
  get skills(): readonly SkillStat[] {
    return this.#skills;
  }

  /** Current live player variables map. */
  get varps(): ReadonlyMap<number, number> {
    return this.#varps;
  }

  /** Current live player varbits map. */
  get varbits(): ReadonlyMap<number, number> {
    return this.#varbits;
  }

  /** Current run energy percentage ({@code 0..100}). */
  get runEnergy(): number {
    return this.#runEnergy;
  }

  /** Current carried weight in kilograms. */
  get weight(): number {
    return this.#weight;
  }

  /** Updates a single skill level and experience and returns the updated stat and combat level. */
  setSkill(skillId: number, rawLevel: number, rawXp?: number): SkillMutationResult {
    const level = Math.max(1, Math.min(MAX_SKILL_LEVEL, Math.trunc(rawLevel)));
    const experience = rawXp === undefined ? xpForLevel(level) : Math.max(0, Math.trunc(rawXp));
    const idx = this.#skills.findIndex((s) => s.id === skillId);
    const stat: SkillStat = { id: skillId, level, experience };
    if (idx >= 0) {
      this.#skills[idx] = stat;
    } else {
      this.#skills.push(stat);
    }
    return { stat, combatLevel: computeCombatLevel(this.#skills) };
  }

  /** Updates all 24 skills to {@code rawLevel} and returns every updated stat plus final combat level. */
  setAllSkills(rawLevel: number): {
    readonly stats: readonly SkillStat[];
    readonly combatLevel: number;
  } {
    const stats: SkillStat[] = [];
    let combatLevel = 3;
    for (let id = 0; id < SKILL_NAMES.length; id += 1) {
      const outcome = this.setSkill(id, rawLevel);
      stats.push(outcome.stat);
      combatLevel = outcome.combatLevel;
    }
    return { stats, combatLevel };
  }

  /** Updates a persistent player variable value. */
  setVarp(varpId: number, value: number): void {
    this.#varps.set(varpId, value);
  }

  /** Updates a persistent player varbit value. */
  setVarbit(varbitId: number, value: number): void {
    this.#varbits.set(varbitId, value);
  }

  /** Updates run energy clamped to {@code 0..100} and returns the clamped percentage. */
  setRunEnergy(energy: number): number {
    this.#runEnergy = Math.max(0, Math.min(100, Math.trunc(energy)));
    return this.#runEnergy;
  }
}

/** Resolves a skill name or numeric id ({@code 0..23}) to its Archive skill index, or {@code undefined}. */
export function resolveSkillId(raw: string): number | undefined {
  const trimmed = raw.trim().toLowerCase();
  if (/^\d+$/u.test(trimmed)) {
    const id = Number(trimmed);
    return id >= 0 && id < SKILL_NAMES.length ? id : undefined;
  }
  const alias = trimmed === "runecraft" ? "runecrafting" : trimmed;
  const idx = SKILL_NAMES.indexOf(alias);
  return idx >= 0 ? idx : undefined;
}
