import type { AccountCreationStatusCode, LoginStatusCode, PlayerSnapshot } from "@open592/protocol";

/** Authenticated account attributes transmitted to a game world upon session acquisition. */
export interface AccountSummary {
  /** Immutable UUIDv7 account identifier. */
  readonly accountId: string;
  /** Canonical lowercase Base37 username. */
  readonly usernameNormalized: string;
  /** Formatted player display name. */
  readonly displayName: string;
  /** Staff rights level (0 player, 1 player moderator, 2 Jagex moderator). */
  readonly rights: number;
  /** Player moderator tier byte from loginok byte 1 (5..9 treated as pmod tiers). */
  readonly playerModLevel: number;
  /** Whether the account has active membership. */
  readonly isMembersAccount: boolean;
  /** Whether the account belongs to an under-13 user. */
  readonly isUnder13: boolean;
  /** Whether free chat is restricted to quickchat. */
  readonly isQuickChatRestricted: boolean;
  /** Whether quickchat restrictions are overridden for this session. */
  readonly isQuickChatOverride: boolean;
  /** Whether free-form chat input is muted. */
  readonly isChatMuted: boolean;
}

/** Request sent by a world server when a client completes service-14 RSA login decryption. */
export interface AcquireSessionRequest {
  /** Destination world id. */
  readonly worldId: number;
  /** Ephemeral process instance identifier of the requesting world. */
  readonly instanceId: string;
  /** Raw login username decoded from the Base37 login payload. */
  readonly username: string;
  /** Plaintext password decrypted from the RSA login block. */
  readonly password: string;
  /** Whether the client sent {@code RECONNECT_LOGIN (18)} instead of {@code GAMELOGIN (16)}. */
  readonly isReconnect: boolean;
  /** Remote IP address of the connecting client for audit and throttling. */
  readonly clientIp: string;
}

/** Result of an authoritative session acquisition and profile load on the Coordinator. */
export type AcquireSessionResult =
  | {
      /** Login succeeded and an exclusive lease has been granted to this world. */
      readonly ok: true;
      /** Authenticated account flags and identity. */
      readonly account: AccountSummary;
      /** Monotonic fencing epoch that must accompany all subsequent checkpoints and release. */
      readonly leaseEpoch: number;
      /** Last persisted save sequence number for this account. */
      readonly saveSeq: number;
      /** Authoritative player state snapshot loaded from SQL storage. */
      readonly snapshot: PlayerSnapshot;
    }
  | {
      /** Login rejected with a revision-592 status code. */
      readonly ok: false;
      /** Revision-592 wire login status code (e.g. 3, 4, 5, 7, 14, 21, 24). */
      readonly status: LoginStatusCode;
      /** Optional hop-block wait duration in seconds when {@link status} is 21. */
      readonly hopBlockSeconds?: number;
      /** Optional restriction sub-code byte when {@link status} is 29. */
      readonly disallowReason?: number;
    };

/** Reason explaining why a player snapshot checkpoint is being persisted. */
export type CheckpointReason = "checkpoint" | "event" | "logout" | "drain";

/** Fenced player snapshot write sent from a world server to the Coordinator. */
export interface CheckpointPlayerRequest {
  /** World id owning the session. */
  readonly worldId: number;
  /** Ephemeral process instance id owning the session. */
  readonly instanceId: string;
  /** Target account UUIDv7. */
  readonly accountId: string;
  /** Fencing epoch acquired on login; writes with stale epochs are rejected atomically. */
  readonly leaseEpoch: number;
  /** Strictly increasing per-account save sequence number. */
  readonly saveSeq: number;
  /** Trigger category recorded in {@code player_save_history}. */
  readonly reason: CheckpointReason;
  /** Complete immutable player state snapshot. */
  readonly snapshot: PlayerSnapshot;
}

/** Result of a fenced player checkpoint write. */
export type CheckpointPlayerResult =
  | {
      /** Snapshot persisted successfully. */
      readonly ok: true;
      /** Persisted save sequence number. */
      readonly saveSeq: number;
    }
  | {
      /** Write rejected because the lease was superseded or the account no longer exists. */
      readonly ok: false;
      /** Machine-readable rejection reason. */
      readonly reason: "STALE_LEASE" | "NOT_FOUND";
    };

/** Reason explaining why a world server is releasing a player session lease. */
export type SessionReleaseReason = "logout" | "drain" | "disconnect";

/** Final fenced save and lease release sent when a player leaves a world. */
export interface ReleaseSessionRequest {
  /** World id releasing the session. */
  readonly worldId: number;
  /** Ephemeral process instance id releasing the session. */
  readonly instanceId: string;
  /** Target account UUIDv7. */
  readonly accountId: string;
  /** Fencing epoch held by this world. */
  readonly leaseEpoch: number;
  /** Final save sequence number. */
  readonly saveSeq: number;
  /** Cause of session release. */
  readonly reason: SessionReleaseReason;
  /** Optional cooldown window in milliseconds before another world may acquire the lease. */
  readonly hopBlockMs?: number;
  /** Final immutable player state snapshot to commit atomically with the unlock. */
  readonly snapshot: PlayerSnapshot;
}

/** Result of a final fenced save and lease release. */
export type ReleaseSessionResult =
  | {
      /** Final snapshot committed and lease released. */
      readonly ok: true;
    }
  | {
      /** Release rejected because another world already owns a newer lease epoch. */
      readonly ok: false;
      /** Machine-readable rejection reason. */
      readonly reason: "STALE_LEASE" | "NOT_FOUND";
    };

/** Request sent for revision-592 service-24 {@code CHECK_WORLD_SUITABILITY}. */
export interface SuitabilityRequest {
  /** Decoded Base37 login username. */
  readonly username: string;
  /** Decrypted plaintext password. */
  readonly password: string;
  /** Client remote IP address. */
  readonly clientIp: string;
}

/** Result of revision-592 service-24 world suitability routing. */
export type SuitabilityResult =
  | {
      /** Credentials valid; client should redirect via status 101 to {@link worldId}. */
      readonly ok: true;
      /** Selected destination world id. */
      readonly worldId: number;
    }
  | {
      /** Suitability check rejected with a revision-592 login status code. */
      readonly ok: false;
      /** Revision-592 wire status code. */
      readonly status: LoginStatusCode;
    };

/** Request payload for revision-592 service-20 {@code CREATE_CHECK_DOB}. */
export interface CheckDobRequest {
  /** Day of month (1..31). */
  readonly day: number;
  /** Month index transmitted by the client. */
  readonly month: number;
  /** Four-digit birth year. */
  readonly year: number;
  /** Numeric country code. */
  readonly country: number;
}

/** Request payload for revision-592 service-21 {@code CREATE_CHECK_NAME}. */
export interface CheckNameRequest {
  /** Raw Base37-decoded requested username. */
  readonly username: string;
}

/** Result of revision-592 service-21 username availability check. */
export interface NameCheckResult {
  /** Revision-592 account-creation status code (2 available, 21 taken with suggestions, 22 invalid). */
  readonly status: AccountCreationStatusCode;
  /** Alternative available usernames encoded as Base37 when {@link status} is 21. */
  readonly suggestions: readonly string[];
}

/** Request payload for revision-592 service-22 {@code CREATE_ACCOUNT}. */
export interface CreateAccountRequest {
  /** Requested username. */
  readonly username: string;
  /** Requested plaintext password (hashed with scrypt inside storage). */
  readonly password: string;
  /** Optional email address decrypted from the XTEA block. */
  readonly email: string;
  /** Birth day. */
  readonly day: number;
  /** Birth month. */
  readonly month: number;
  /** Birth year. */
  readonly year: number;
  /** Country code. */
  readonly country: number;
  /** Marketing opt-in bitmask. */
  readonly marketingFlags: number;
  /** Affiliate id from applet launch config. */
  readonly affiliateId: number;
  /** Client remote IP address. */
  readonly clientIp: string;
}

/** Generic status response for account-creation validation and registration calls. */
export interface AccountCreationResult {
  /** Revision-592 account-creation status code. */
  readonly status: AccountCreationStatusCode;
}
