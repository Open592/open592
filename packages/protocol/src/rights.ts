/** Revision-592 deployment environment identifiers matching client {@code ModeWhere}. */
export const MODE_WHERE = {
  LIVE: 0,
  WTRC: 1,
  WTQA: 2,
  WTWIP: 3,
  LOCAL: 4,
  WTI: 5,
} as const;

/** Revision-592 staff rights byte encoded at offset 0 of the 10-byte login info block. */
export const STAFF_RIGHTS = {
  PLAYER: 0,
  PLAYER_MOD: 1,
  JAGEX_MOD: 2,
} as const;

/** Valid staff rights tier ({@code 0} player, {@code 1} Player Moderator, {@code 2} Jagex Moderator). */
export type StaffRights = (typeof STAFF_RIGHTS)[keyof typeof STAFF_RIGHTS];

/** Revision-592 player moderator level thresholds decoded from login info byte 1 by CS2 ops 3323/3324. */
export const PLAYER_MOD_LEVEL = {
  NONE: 0,
  SUGGEST_MUTE_MIN: 5,
  DIRECT_MUTE_MIN: 7,
  MAX: 9,
} as const;

/** Immutable privilege view providing uniform staff and moderator capability checks. */
export interface PlayerPrivileges {
  /** Normalized staff rights byte ({@code 0}, {@code 1}, or {@code 2}). */
  readonly rights: StaffRights;
  /** Raw player moderator tier byte ({@code 5..6} suggest mute, {@code 7..9} direct mute). */
  readonly playerModLevel: number;
  /** Returns true when this player's {@link rights} meets or exceeds {@code required}. */
  hasRights(required: StaffRights): boolean;
  /** Returns true when this player holds Player Moderator status (or higher). */
  isPlayerMod(): boolean;
  /** Returns true when this player holds Jagex Moderator / administrator rights. */
  isJagexMod(): boolean;
  /** Returns true when this player can suggest 48-hour mutes in Report Abuse. */
  canSuggestMute(): boolean;
  /** Returns true when this player can apply 48-hour mutes directly in Report Abuse. */
  canDirectMute(): boolean;
}

/** Clamps an arbitrary numeric rights value into a valid {@link StaffRights} tier. */
export function normalizeStaffRights(raw: number): StaffRights {
  if (raw >= STAFF_RIGHTS.JAGEX_MOD) {
    return STAFF_RIGHTS.JAGEX_MOD;
  }
  if (raw >= STAFF_RIGHTS.PLAYER_MOD) {
    return STAFF_RIGHTS.PLAYER_MOD;
  }
  return STAFF_RIGHTS.PLAYER;
}

/** Constructs a {@link PlayerPrivileges} facade from login info bytes 0 ({@code rights}) and 1 ({@code playerModLevel}). */
export function createPlayerPrivileges(rights: number, playerModLevel = 0): PlayerPrivileges {
  const normalized = normalizeStaffRights(rights);
  const clampedModLevel = Math.max(0, Math.min(255, Math.trunc(playerModLevel)));
  const inPmodRange =
    clampedModLevel >= PLAYER_MOD_LEVEL.SUGGEST_MUTE_MIN && clampedModLevel <= PLAYER_MOD_LEVEL.MAX;
  return {
    rights: normalized,
    playerModLevel: clampedModLevel,
    hasRights: (required: StaffRights): boolean => normalized >= required,
    isPlayerMod: (): boolean => normalized >= STAFF_RIGHTS.PLAYER_MOD || inPmodRange,
    isJagexMod: (): boolean => normalized >= STAFF_RIGHTS.JAGEX_MOD,
    canSuggestMute: (): boolean => normalized >= STAFF_RIGHTS.JAGEX_MOD || inPmodRange,
    canDirectMute: (): boolean =>
      normalized >= STAFF_RIGHTS.JAGEX_MOD ||
      (clampedModLevel >= PLAYER_MOD_LEVEL.DIRECT_MUTE_MIN &&
        clampedModLevel <= PLAYER_MOD_LEVEL.MAX),
  };
}

/** Computes default rights for newly provisioned accounts: JMod on {@code LOCAL}/{@code WTQA} dev-auto-create, Player otherwise. */
export function defaultRightsForEnvironment(
  modeWhere: number | undefined,
  authMode: "dev-auto-create" | "strict",
): StaffRights {
  if (authMode !== "dev-auto-create") {
    return STAFF_RIGHTS.PLAYER;
  }
  if (modeWhere === MODE_WHERE.WTQA || modeWhere === MODE_WHERE.LOCAL) {
    return STAFF_RIGHTS.JAGEX_MOD;
  }
  return STAFF_RIGHTS.PLAYER;
}
