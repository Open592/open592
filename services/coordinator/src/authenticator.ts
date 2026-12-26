import { LOGIN_STATUS, STAFF_RIGHTS, normalizeUsername } from "@open592/protocol";
import type { LoginStatusCode, StaffRights } from "@open592/protocol";
import { verifyPassword } from "@open592/storage";
import type { AccountRecord, Open592Storage } from "@open592/storage";

const DEV_MEMBERSHIP_DURATION_MS = 10 * 365 * 24 * 60 * 60 * 1000;

/** Result of authenticating a username/password pair against {@link Open592Storage}. */
export type AuthenticateOutcome =
  | {
      /** Account authenticated and not banned. */
      readonly ok: true;
      /** Authenticated account record. */
      readonly account: AccountRecord;
    }
  | {
      /** Authentication rejected with a revision-592 login status code. */
      readonly ok: false;
      /** Revision-592 status code ({@code 3}, {@code 4}, or {@code 13}). */
      readonly status: LoginStatusCode;
    };

/** Strategy interface decoupling credential verification and account provisioning from Coordinator core logic. */
export interface AccountAuthenticator {
  /** Authenticates {@code rawUsername} and {@code password} against {@code storage}. */
  authenticate(
    storage: Open592Storage,
    rawUsername: string,
    password: string,
    nowMs: number,
  ): Promise<AuthenticateOutcome>;
}

/** Options configuring {@link DevAutoCreateAuthenticator} for local development and QA clusters. */
export interface DevAutoCreateAuthenticatorOptions {
  /** Staff rights granted to newly auto-provisioned accounts (defaults to {@link STAFF_RIGHTS.PLAYER}). */
  readonly defaultRights?: StaffRights;
  /** Whether newly auto-provisioned accounts receive long-lived dev membership (defaults to {@code true}). */
  readonly grantMembership?: boolean;
}

/** Computes a long-lived dev membership deadline when enabled, or {@code 0} for free-to-play accounts. */
export function membershipDeadlineMs(grantMembership: boolean, nowMs: number): number {
  return grantMembership ? nowMs + DEV_MEMBERSHIP_DURATION_MS : 0;
}

/** Production authenticator enforcing existing account lookup, password hash verification, and ban checks. */
export class StrictAuthenticator implements AccountAuthenticator {
  /** Verifies credentials against an existing persisted account; never auto-provisions missing users. */
  async authenticate(
    storage: Open592Storage,
    rawUsername: string,
    password: string,
    nowMs: number,
  ): Promise<AuthenticateOutcome> {
    const normalized = normalizeUsername(rawUsername);
    if (normalized.length === 0 || normalized.length > 12) {
      return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
    }
    const account = await storage.accounts.findByUsername(normalized);
    if (account === undefined) {
      return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
    }
    const valid = await verifyPassword(password, account.passwordHash);
    if (!valid) {
      return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
    }
    if (account.bannedUntilMs > nowMs) {
      return { ok: false, status: LOGIN_STATUS.ACCOUNT_DISABLED };
    }
    return { ok: true, account };
  }
}

/** Development authenticator that auto-provisions missing usernames with configured rights and membership. */
export class DevAutoCreateAuthenticator implements AccountAuthenticator {
  readonly #defaultRights: StaffRights;
  readonly #grantMembership: boolean;

  /** Constructs a development authenticator with optional default staff rights and membership flags. */
  constructor(options: DevAutoCreateAuthenticatorOptions = {}) {
    this.#defaultRights = options.defaultRights ?? STAFF_RIGHTS.PLAYER;
    this.#grantMembership = options.grantMembership ?? true;
  }

  /** Finds an existing account or auto-provisions a new one, enforcing ban status on every login. */
  async authenticate(
    storage: Open592Storage,
    rawUsername: string,
    password: string,
    nowMs: number,
  ): Promise<AuthenticateOutcome> {
    const normalized = normalizeUsername(rawUsername);
    if (normalized.length === 0 || normalized.length > 12) {
      return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
    }
    let account = await storage.accounts.findByUsername(normalized);
    if (account === undefined) {
      const created = await storage.accounts.createAccount({
        username: normalized,
        password: password.length > 0 ? password : "dev-password",
        rights: this.#defaultRights,
        memberUntilMs: membershipDeadlineMs(this.#grantMembership, nowMs),
        nowMs,
      });
      if (created.ok) {
        account = created.account;
      } else {
        const raced = await storage.accounts.findByUsername(normalized);
        if (raced === undefined) {
          return { ok: false, status: LOGIN_STATUS.COULD_NOT_COMPLETE };
        }
        account = raced;
      }
    }
    if (account.bannedUntilMs > nowMs) {
      return { ok: false, status: LOGIN_STATUS.ACCOUNT_DISABLED };
    }
    return { ok: true, account };
  }
}
