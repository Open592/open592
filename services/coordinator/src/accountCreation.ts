import type {
  AccountCreationResult,
  CheckDobRequest,
  CheckNameRequest,
  CreateAccountRequest,
  NameCheckResult,
} from "@open592/coordinator-api";
import { ACCOUNT_CREATION_STATUS, normalizeUsername } from "@open592/protocol";
import type { Open592Storage } from "@open592/storage";

const MIN_PASSWORD_LENGTH = 5;
const MAX_PASSWORD_LENGTH = 20;
const MIN_BIRTH_YEAR = 1900;
const MAX_SUGGESTIONS = 5;

function normalizeMonth1Based(rawMonth: number): number {
  if (rawMonth >= 1 && rawMonth <= 12) {
    return rawMonth;
  }
  if (rawMonth === 0) {
    return 1;
  }
  return -1;
}

function isValidCalendarDate(year: number, month1Based: number, day: number): boolean {
  if (
    !Number.isInteger(year) ||
    !Number.isInteger(month1Based) ||
    !Number.isInteger(day) ||
    year < MIN_BIRTH_YEAR ||
    month1Based < 1 ||
    month1Based > 12 ||
    day < 1 ||
    day > 31
  ) {
    return false;
  }
  const probe = new Date(Date.UTC(year, month1Based - 1, day));
  return (
    probe.getUTCFullYear() === year &&
    probe.getUTCMonth() === month1Based - 1 &&
    probe.getUTCDate() === day
  );
}

/** Validates birth date and country for revision-592 service-20 {@code CREATE_CHECK_DOB}. */
export function validateDobAndCountry(
  request: CheckDobRequest,
  nowMs: number = Date.now(),
): AccountCreationResult {
  if (!Number.isInteger(request.country) || request.country < 0 || request.country > 255) {
    return { status: ACCOUNT_CREATION_STATUS.COUNTRY_INVALID };
  }

  const month = normalizeMonth1Based(request.month);
  if (!isValidCalendarDate(request.year, month, request.day)) {
    return { status: ACCOUNT_CREATION_STATUS.DOB_INVALID };
  }

  const now = new Date(nowMs);
  const currentYear = now.getUTCFullYear();
  const dobUtc = Date.UTC(request.year, month - 1, request.day);
  const todayUtc = Date.UTC(currentYear, now.getUTCMonth(), now.getUTCDate());

  if (dobUtc > todayUtc) {
    return { status: ACCOUNT_CREATION_STATUS.DOB_FUTURE };
  }
  if (request.year === currentYear) {
    return { status: ACCOUNT_CREATION_STATUS.DOB_CURRENT_YEAR };
  }
  if (request.year === currentYear - 1) {
    return { status: ACCOUNT_CREATION_STATUS.DOB_LAST_YEAR };
  }

  return { status: ACCOUNT_CREATION_STATUS.OK };
}

/** Returns {@code true} when a user born on {@code (year, month, day)} is under 13 years old at {@code nowMs}. */
export function isDobUnder13(
  year: number,
  month: number,
  day: number,
  nowMs: number = Date.now(),
): boolean {
  const month1Based = normalizeMonth1Based(month);
  if (!isValidCalendarDate(year, month1Based, day)) {
    return false;
  }
  const now = new Date(nowMs);
  const cutoffYear = now.getUTCFullYear() - 13;
  const cutoffMonth = now.getUTCMonth() + 1;
  const cutoffDay = now.getUTCDate();
  if (year > cutoffYear) {
    return true;
  }
  if (year < cutoffYear) {
    return false;
  }
  if (month1Based > cutoffMonth) {
    return true;
  }
  if (month1Based < cutoffMonth) {
    return false;
  }
  return day > cutoffDay;
}

/** Checks username availability for revision-592 service-21 {@code CREATE_CHECK_NAME}. */
export async function handleCheckAccountName(
  storage: Open592Storage,
  request: CheckNameRequest,
): Promise<NameCheckResult> {
  const normalized = normalizeUsername(request.username);
  if (normalized.length === 0 || normalized.length > 12) {
    return { status: ACCOUNT_CREATION_STATUS.NAME_INVALID, suggestions: [] };
  }

  const available = await storage.accounts.isUsernameAvailable(normalized);
  if (available) {
    return { status: ACCOUNT_CREATION_STATUS.OK, suggestions: [] };
  }

  const suggestions = await storage.accounts.suggestAvailableUsernames(normalized, MAX_SUGGESTIONS);
  if (suggestions.length > 0) {
    return { status: ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS, suggestions };
  }
  return { status: ACCOUNT_CREATION_STATUS.NAME_UNAVAILABLE, suggestions: [] };
}

function validatePassword(password: string, normalizedUsername: string): AccountCreationResult {
  if (password.length < MIN_PASSWORD_LENGTH) {
    return { status: ACCOUNT_CREATION_STATUS.PASSWORD_TOO_SHORT };
  }
  if (password.length > MAX_PASSWORD_LENGTH) {
    return { status: ACCOUNT_CREATION_STATUS.PASSWORD_INVALID };
  }
  const lowered = password.toLowerCase();
  if (
    lowered === normalizedUsername ||
    (normalizedUsername.length >= 4 && lowered.includes(normalizedUsername))
  ) {
    return { status: ACCOUNT_CREATION_STATUS.PASSWORD_TOO_SIMILAR };
  }
  return { status: ACCOUNT_CREATION_STATUS.OK };
}

/** Validates and provisions a new account for revision-592 service-22 {@code CREATE_ACCOUNT}. */
export async function handleCreateAccount(
  storage: Open592Storage,
  request: CreateAccountRequest,
  defaultMemberUntilMs: number,
  nowMs: number = Date.now(),
): Promise<AccountCreationResult> {
  const dobCheck = validateDobAndCountry(
    {
      day: request.day,
      month: request.month,
      year: request.year,
      country: request.country,
    },
    nowMs,
  );
  if (dobCheck.status !== ACCOUNT_CREATION_STATUS.OK) {
    return dobCheck;
  }

  const normalized = normalizeUsername(request.username);
  if (normalized.length === 0 || normalized.length > 12) {
    return { status: ACCOUNT_CREATION_STATUS.NAME_INVALID };
  }

  const passwordCheck = validatePassword(request.password, normalized);
  if (passwordCheck.status !== ACCOUNT_CREATION_STATUS.OK) {
    return passwordCheck;
  }

  const trimmedEmail = request.email.trim();
  if (trimmedEmail.length > 0 && !trimmedEmail.includes("@")) {
    return { status: ACCOUNT_CREATION_STATUS.EMAIL_INVALID };
  }

  const month = normalizeMonth1Based(request.month);
  const outcome = await storage.accounts.createAccount({
    username: normalized,
    password: request.password,
    email: trimmedEmail,
    dobYear: request.year,
    dobMonth: month,
    dobDay: request.day,
    countryCode: request.country,
    marketingFlags: request.marketingFlags,
    isUnder13: isDobUnder13(request.year, month, request.day, nowMs),
    memberUntilMs: defaultMemberUntilMs,
    nowMs,
  });

  if (!outcome.ok) {
    return {
      status:
        outcome.reason === "INVALID_USERNAME"
          ? ACCOUNT_CREATION_STATUS.NAME_INVALID
          : ACCOUNT_CREATION_STATUS.NAME_UNAVAILABLE,
    };
  }

  return { status: ACCOUNT_CREATION_STATUS.OK };
}
