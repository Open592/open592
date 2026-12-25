import { decodeBase37, encodeBase37 } from "./bitBuffer.ts";
import { PacketBuffer } from "./packetBuffer.ts";

/** Canonical revision-592 login and world-suitability wire response status codes. */
export const LOGIN_STATUS = {
  CONTINUE: 0,
  DELAY: 1,
  OK: 2,
  INVALID_CREDENTIALS: 3,
  ACCOUNT_DISABLED: 4,
  ALREADY_LOGGED_IN: 5,
  OUT_OF_DATE: 6,
  WORLD_FULL: 7,
  LOGINSERVER_OFFLINE: 8,
  LOGIN_LIMIT_EXCEEDED: 9,
  BAD_SESSION: 10,
  MEMBERS_REQUIRED: 12,
  COULD_NOT_COMPLETE: 13,
  SERVER_UPDATING: 14,
  RECONNECT_OK: 15,
  TOO_MANY_ATTEMPTS: 16,
  STANDING_IN_MEMBERS_AREA: 17,
  ACCOUNT_LOCKED: 18,
  INVALID_LOGINSERVER: 20,
  TRANSFER_WAIT: 21,
  MALFORMED_PACKET: 22,
  NO_LOGINSERVER_REPLY: 23,
  ERROR_LOADING_PROFILE: 24,
  UNEXPECTED_LOGINSERVER_RESPONSE: 25,
  DISALLOWED: 29,
  REDIRECT_WORLD: 101,
} as const;

/** Union of valid revision-592 login response status codes. */
export type LoginStatusCode = (typeof LOGIN_STATUS)[keyof typeof LOGIN_STATUS];

/** Canonical revision-592 account-creation response codes for services 20, 21, and 22. */
export const ACCOUNT_CREATION_STATUS = {
  OK: 2,
  SERVER_BUSY: 3,
  IP_LIMIT: 9,
  DOB_FUTURE: 10,
  DOB_CURRENT_YEAR: 11,
  DOB_LAST_YEAR: 12,
  DOB_INVALID: 13,
  COUNTRY_INVALID: 14,
  NAME_UNAVAILABLE: 20,
  NAME_SUGGESTIONS: 21,
  NAME_INVALID: 22,
  PASSWORD_INVALID: 30,
  PASSWORD_TOO_SIMILAR: 31,
  PASSWORD_TOO_SHORT: 32,
  EMAIL_INVALID: 38,
} as const;

/** Union of valid revision-592 account-creation response codes. */
export type AccountCreationStatusCode =
  (typeof ACCOUNT_CREATION_STATUS)[keyof typeof ACCOUNT_CREATION_STATUS];

/** Bitmask flags encoded into {@code GWCWorld.flags} for revision-592 world list entries. */
export const WORLD_FLAGS = {
  NONE: 0,
  MEMBERS: 1,
  QUICKCHAT: 2,
  PVP: 4,
  LOOTSHARE: 8,
  HIGHLIGHT: 16,
} as const;

/** Lifecycle state of a registered game world tracked by the Coordinator. */
export type WorldLifecycleState = "STARTING" | "ONLINE" | "DRAINING" | "OFFLINE";

/** Static geographic region entry advertised in {@code REQUEST_WORLDLIST} (service 23). */
export interface WorldLocation {
  /** Flag icon id matching the revision-592 client country sprite table (e.g. 77 = United States). */
  readonly flagId: number;
  /** Human-readable region name displayed in the world switcher. */
  readonly name: string;
}

/** Registration metadata describing a game world's public identity and capabilities. */
export interface WorldMetadata {
  /** Numeric game world id (1..2047). */
  readonly worldId: number;
  /** Unique ephemeral identifier for this running world process instance. */
  readonly instanceId: string;
  /** Hostname or IP advertised in {@code GWCWorld.address}. */
  readonly publicHost: string;
  /** Geographic location entry displayed in the world switcher. */
  readonly location: WorldLocation;
  /** Bitmask combining {@link WORLD_FLAGS}. */
  readonly flags: number;
  /** Activity or theme label shown in the world switcher (e.g. {@code "-"} or {@code "Trade"}). */
  readonly activity: string;
  /** Maximum concurrent player capacity (up to 2,000). */
  readonly maxPlayers: number;
}

/** Live world directory entry returned by the Coordinator for service 23 and 24. */
export interface WorldDirectoryEntry {
  /** Static world metadata supplied at registration. */
  readonly metadata: WorldMetadata;
  /** Current lifecycle state of this world. */
  readonly state: WorldLifecycleState;
  /** Current player count, or {@code -1} when offline/evicted (wire value {@code 65535}). */
  readonly playerCount: number;
}

/** Point-in-time snapshot of all registered worlds and their metadata checksum. */
export interface WorldDirectorySnapshot {
  /** Monotonic 32-bit metadata checksum bumped whenever world metadata changes. */
  readonly checksum: number;
  /** Ordered list of all worlds in the directory. */
  readonly worlds: readonly WorldDirectoryEntry[];
}

/** Normalizes a raw username string into its canonical lowercase Base37 form. */
export function normalizeUsername(raw: string): string {
  return decodeBase37(encodeBase37(raw));
}

/** Formats a canonical Base37 username into a title-cased display name. */
export function formatDisplayName(normalized: string): string {
  if (normalized.length === 0) {
    return "Player";
  }
  const words = normalized.split("_").filter((part) => part.length > 0);
  if (words.length === 0) {
    return "Player";
  }
  return words
    .map((word) => {
      const first = word.charAt(0).toUpperCase();
      return `${first}${word.slice(1)}`;
    })
    .join(" ");
}

/** Encodes a revision-592 service-23 {@code REQUEST_WORLDLIST} response from a directory snapshot. */
export function encodeWorldListResponse(
  snapshot: WorldDirectorySnapshot,
  clientChecksum: number,
): Uint8Array {
  const sorted = snapshot.worlds
    .slice()
    .toSorted((left, right) => left.metadata.worldId - right.metadata.worldId);
  const includeMetadata = clientChecksum !== snapshot.checksum || sorted.length === 0;
  const payload = new PacketBuffer(Math.max(64, sorted.length * 48));
  payload.p1(1);
  payload.p1(includeMetadata ? 1 : 0);

  if (includeMetadata) {
    const locations: WorldLocation[] = [];
    const locationIndexByKey = new Map<string, number>();
    for (const entry of sorted) {
      const key = `${entry.metadata.location.flagId}:${entry.metadata.location.name}`;
      if (!locationIndexByKey.has(key)) {
        locationIndexByKey.set(key, locations.length);
        locations.push(entry.metadata.location);
      }
    }

    payload.pSmart1Or2(locations.length);
    for (const location of locations) {
      payload.pSmart1Or2(location.flagId);
      payload.pjstr2(location.name);
    }

    const firstWorld = sorted[0];
    const lastWorld = sorted.at(-1);
    const minWorldId = firstWorld === undefined ? 0 : firstWorld.metadata.worldId;
    const maxWorldId = lastWorld === undefined ? 0 : lastWorld.metadata.worldId;
    payload.pSmart1Or2(minWorldId);
    payload.pSmart1Or2(maxWorldId);
    payload.pSmart1Or2(sorted.length);

    for (const entry of sorted) {
      const locKey = `${entry.metadata.location.flagId}:${entry.metadata.location.name}`;
      const countryIdx = locationIndexByKey.get(locKey) ?? 0;
      payload.pSmart1Or2(entry.metadata.worldId - minWorldId);
      payload.p1(countryIdx);
      payload.p4(entry.metadata.flags);
      payload.pjstr2(entry.metadata.activity);
      payload.pjstr2(entry.metadata.publicHost);
    }
    payload.p4(snapshot.checksum);
  }

  const firstWorld = sorted[0];
  const minWorldId = firstWorld === undefined ? 0 : firstWorld.metadata.worldId;
  for (const entry of sorted) {
    payload.pSmart1Or2(entry.metadata.worldId - minWorldId);
    const wirePlayers =
      entry.state === "OFFLINE" || entry.playerCount < 0 ? 0xffff : entry.playerCount & 0xffff;
    payload.p2(wirePlayers);
  }

  const body = payload.toUint8Array();
  const response = new PacketBuffer(3 + body.length);
  response.p1(0).p2(body.length).pbytes(body);
  return response.toUint8Array();
}
