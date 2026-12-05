/**
 * TABLE MASTER 25 — Account Verification website
 * Core authentication-redirect logic (pure functions, no DOM).
 *
 * Everything here is derived from the actual Supabase Auth (GoTrue) server
 * behaviour, verified against supabase/auth source:
 *
 *  - After a player clicks an email link, GoTrue's GET /auth/v1/verify performs
 *    the verification and then HTTP 303-redirects to `redirect_to` (or the
 *    project Site URL). With the implicit flow the session is returned in the
 *    URL FRAGMENT:  #access_token=...&refresh_token=...&expires_in=...&type=signup
 *    With the PKCE flow it returns  ?code=...  (only the client that generated the
 *    code_challenge can exchange it).
 *  - On failure GoTrue redirects with `error_code` and `error_description`
 *    (in the fragment, and in the query for PKCE), plus an `sb` marker.
 *  - `redirect_to` is read from a request header or from query/form data — never
 *    from a JSON body.
 *  - POST /auth/v1/resend supports only `signup` and `email_change`; a password
 *    recovery email must be requested again through POST /auth/v1/recover.
 *  - PUT /auth/v1/user updates the password for an authenticated (recovery) session.
 *
 * SECURITY RULES enforced by this module:
 *  - tokens are never placed in a deep link, a log line, or a URL we generate;
 *  - the fragment/query is scrubbed so tokens do not linger in the address bar,
 *    browser history or a Referer header;
 *  - a callback token can only be consumed once per page session;
 *  - only the public anon key is ever used — a service_role key would be a leak.
 */

/** Kinds of authentication callback this site can receive. */
export const CallbackKind = Object.freeze({
  NONE: 'none',
  /** Email address verified (implicit flow returned a session for type=signup). */
  VERIFIED_SESSION: 'verified_session',
  /** Email verified, reported token-free by the Android app or by this site. */
  VERIFIED_NOTICE: 'verified_notice',
  /** Password-recovery session: the player may now set a new password. */
  RECOVERY_SESSION: 'recovery_session',
  /** Password already changed on this site; token-free confirmation. */
  RECOVERY_COMPLETED: 'recovery_completed',
  /** OAuth (Google / Facebook) session. */
  OAUTH_SESSION: 'oauth_session',
  /**
   * An email link that points straight at this site with a `token_hash`
   * (or legacy `token`). The site must POST /auth/v1/verify to complete it.
   */
  VERIFY_REQUEST: 'verify_request',
  /** PKCE authorization code that only the originating app can exchange. */
  PKCE_CODE: 'pkce_code',
  /** GoTrue reported an error (expired / used / invalid link). */
  ERROR: 'error',
  /** Informational message from GoTrue. */
  MESSAGE: 'message',
});

/** Values GoTrue puts in the `type` parameter. */
export const AuthActionType = Object.freeze({
  SIGNUP: 'signup',
  RECOVERY: 'recovery',
  INVITE: 'invite',
  MAGICLINK: 'magiclink',
  EMAIL_CHANGE: 'email_change',
  EMAIL_CHANGE_NEW: 'emailchange',
});

const SENSITIVE_PARAMS = Object.freeze([
  'access_token',
  'refresh_token',
  'id_token',
  'code',
  'code_verifier',
  'token_hash',
  'token',
  'otp',
  'error_code',
  'error_description',
]);

const DEFAULT_MIN_PASSWORD_LENGTH = 6;

/* ------------------------------------------------------------------ *
 * The recovery flow marker
 *
 * GoTrue's GET /auth/v1/verify answers an email link with a 303 redirect.
 * On SUCCESS it puts the session in the fragment together with `type`, so a
 * reset link is self-identifying:  #type=recovery&access_token=...
 * On FAILURE `prepErrorRedirectURL()` writes ONLY error_code, error_description
 * and sb — `type` is dropped. A failed reset link therefore looks exactly like
 * a failed verification link, which is why this site used to answer an expired
 * RESET link with "request a new VERIFICATION email" (and /auth/v1/resend with
 * type=signup silently sends nothing for an already-confirmed address).
 *
 * The marker below is appended to `redirect_to` for recovery requests only.
 * It is safe because:
 *   • utilities.IsRedirectURLValid() accepts any path/query whose scheme, host
 *     and port match the project Site URL, so it is still allow-listed;
 *   • prepErrorRedirectURL() only rewrites RawQuery for the PKCE flow, so the
 *     marker survives the error redirect on the implicit flow this project uses;
 *   • it carries no token, no code and no personal data, so it is deliberately
 *     NOT in SENSITIVE_PARAMS and survives scrubSensitiveUrl() — a refresh keeps
 *     the context.
 * ------------------------------------------------------------------ */

/** Query parameter that marks a `redirect_to` as belonging to a password reset. */
export const RECOVERY_FLOW_PARAM = 'flow';
/** Value of that parameter. Matches GoTrue's `type=recovery`. */
export const RECOVERY_FLOW_VALUE = 'recovery';

/**
 * Returns the website origin with the recovery marker attached, e.g.
 * `https://site.example/?flow=recovery`. Used as the `redirect_to` of a
 * password-recovery request so a failed reset link can be recognised.
 */
export function withRecoveryMarker(originUrl) {
  const base = String(originUrl || '').trim();
  if (!base) return '';
  const [beforeFragment] = splitOnce(base, '#');
  const [beforeQuery] = splitOnce(beforeFragment, '?');
  const clean = beforeQuery.replace(/\/+$/, '');
  if (!clean) return '';
  // A bare origin gets the root path; an existing path is kept exactly as it is,
  // so the redirect lands on the page the player was already on.
  const hasPath = (splitOnce(clean, '://')[1] || '').includes('/');
  return `${clean}${hasPath ? '' : '/'}?${RECOVERY_FLOW_PARAM}=${RECOVERY_FLOW_VALUE}`;
}

/* ------------------------------------------------------------------ *
 * Small URL helpers (string based, so they work in Node and browsers
 * without a base URL, and never throw on malformed input)
 * ------------------------------------------------------------------ */

function splitOnce(value, separator) {
  const index = value.indexOf(separator);
  if (index < 0) return [value, ''];
  return [value.slice(0, index), value.slice(index + separator.length)];
}

/** Parses `a=1&b=2` into a lower-cased-key object, decoding percent escapes. */
export function parseParams(search) {
  const out = {};
  if (!search) return out;
  for (const pair of search.split('&')) {
    if (!pair) continue;
    const [rawKey, rawValue = ''] = splitOnce(pair, '=');
    const key = safeDecode(rawKey).toLowerCase();
    if (!key) continue;
    out[key] = safeDecode(rawValue.replace(/\+/g, ' '));
  }
  return out;
}

function safeDecode(value) {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

/** Percent-encodes a value for use in a query string. */
export function encodeQueryValue(value) {
  return encodeURIComponent(String(value));
}

/**
 * Normalizes a Supabase project URL to its origin.
 *
 * Mirrors the Android fix: a Data API URL ending in /rest/v1 (or /auth/v1) makes
 * every auth request hit PostgREST, which answers with
 * "Invalid path specified in request URL" (PGRST125).
 */
export function normalizeProjectUrl(raw) {
  const apiSuffixes = ['rest/v1', 'auth/v1', 'auth/v2', 'storage/v1', 'realtime/v1', 'functions/v1', 'graphql/v1'];
  let value = String(raw || '').replace(/[\u200B\uFEFF]/g, '').trim().replace(/^["']|["']$/g, '');
  value = value.replace(/\s+/g, '');
  value = splitOnce(value, '?')[0];
  value = splitOnce(value, '#')[0];
  if (!value) return '';
  if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(value)) value = `https://${value}`;
  const [schemeRaw, rest] = splitOnce(value, '://');
  const scheme = schemeRaw.toLowerCase();
  if (scheme !== 'https' && scheme !== 'http') return '';
  const slashIndex = rest.indexOf('/');
  const host = (slashIndex < 0 ? rest : rest.slice(0, slashIndex)).toLowerCase();
  let path = slashIndex < 0 ? '' : rest.slice(slashIndex).toLowerCase();
  if (!host) return '';
  path = path.replace(/\/+$/, '');
  let changed = true;
  while (changed && path) {
    changed = false;
    for (const suffix of apiSuffixes) {
      const withSlash = `/${suffix}`;
      if (path === withSlash || path.endsWith(withSlash)) {
        path = path.slice(0, path.length - withSlash.length).replace(/\/+$/, '');
        changed = true;
      }
    }
  }
  return `${scheme}://${host}${path}`;
}

/* ------------------------------------------------------------------ *
 * Callback parsing
 * ------------------------------------------------------------------ */

/**
 * Parses any Supabase Auth redirect (or app deep link) into a typed result.
 * Accepts an absolute URL or just the `#fragment` / `?query` portion.
 */
export function parseAuthRedirect(rawUrl) {
  const input = String(rawUrl || '').trim();
  const empty = {
    kind: CallbackKind.NONE,
    type: '',
    flow: '',
    tokens: null,
    code: '',
    tokenHash: '',
    token: '',
    errorCode: '',
    errorDescription: '',
    message: '',
    fromSupabaseAuth: false,
    raw: input,
  };
  if (!input) return empty;

  const [beforeFragment, fragment = ''] = splitOnce(input, '#');
  const [, queryRaw = ''] = splitOnce(beforeFragment, '?');
  const fragmentParams = parseParams(fragment);
  const queryParams = parseParams(queryRaw);
  // GoTrue writes errors to both places; tokens only ever arrive in the fragment
  // (implicit flow) or as `code` in the query (PKCE flow).
  const params = { ...queryParams, ...fragmentParams };

  const type = (params.type || '').toLowerCase();
  // Our own marker (see RECOVERY_FLOW_PARAM): the only way to recognise a failed
  // reset link, because GoTrue drops `type` from its error redirect.
  const flow = (params[RECOVERY_FLOW_PARAM] || '').toLowerCase();
  const errorCode = params.error_code || params.errorcode || '';
  const errorDescription = params.error_description || params.errordescription || '';
  const accessToken = params.access_token || '';
  const refreshToken = params.refresh_token || '';
  const code = params.code || '';
  const message = params.message || '';
  // `token_hash` arrives when the email template points directly at this site
  // instead of at Supabase's /auth/v1/verify endpoint.
  const tokenHash = params.token_hash || '';
  const token = params.token || params.otp || '';
  const fromSupabaseAuth = Object.prototype.hasOwnProperty.call(params, 'sb') || Boolean(params.error_code);

  const tokens = accessToken
    ? {
        accessToken,
        refreshToken,
        expiresIn: Number(params.expires_in || 0) || 0,
        expiresAt: Number(params.expires_at || 0) || 0,
        tokenType: params.token_type || 'bearer',
      }
    : null;

  const verifiedFlag = /^(1|true|yes)$/i.test(params.verified || '');
  const completedFlag = /^(1|true|yes)$/i.test(params.completed || '');

  let kind = CallbackKind.NONE;
  if (errorCode) {
    kind = CallbackKind.ERROR;
  } else if (tokens) {
    if (type === AuthActionType.RECOVERY) kind = CallbackKind.RECOVERY_SESSION;
    else if (type === AuthActionType.SIGNUP || type === AuthActionType.INVITE || type === AuthActionType.EMAIL_CHANGE_NEW || type === AuthActionType.EMAIL_CHANGE) {
      kind = CallbackKind.VERIFIED_SESSION;
    } else kind = CallbackKind.OAUTH_SESSION;
  } else if (code) {
    kind = CallbackKind.PKCE_CODE;
  } else if (tokenHash || token) {
    kind = CallbackKind.VERIFY_REQUEST;
  } else if (type === AuthActionType.RECOVERY && completedFlag) {
    kind = CallbackKind.RECOVERY_COMPLETED;
  } else if (verifiedFlag) {
    kind = CallbackKind.VERIFIED_NOTICE;
  } else if (message) {
    kind = CallbackKind.MESSAGE;
  }

  return {
    kind,
    type,
    flow,
    tokens,
    code,
    tokenHash,
    token,
    errorCode,
    errorDescription,
    message,
    fromSupabaseAuth,
    raw: input,
  };
}

/* ------------------------------------------------------------------ *
 * Error mapping (codes come from supabase/auth internal/api/apierrors)
 * ------------------------------------------------------------------ */

export const ErrorAction = Object.freeze({
  RESEND_VERIFICATION: 'resend_verification',
  REQUEST_NEW_RESET: 'request_new_reset',
  SIGN_IN: 'sign_in',
  OPEN_APP: 'open_app',
  RETRY: 'retry',
  NONE: 'none',
});

const ERROR_COPY = {
  otp_expired: {
    title: 'This link has expired',
    body: 'Verification and reset links are single-use and expire after a short time. Request a new one below and open the newest email.',
    action: ErrorAction.RESEND_VERIFICATION,
  },
  otp_disabled: {
    title: 'Email links are disabled for this project',
    body: 'The Supabase project does not accept email link verification right now. Please contact the app administrator.',
    action: ErrorAction.NONE,
  },
  flow_state_expired: {
    title: 'This sign-in attempt expired',
    body: 'The request took too long to complete. Start again from the TABLE MASTER 25 app.',
    action: ErrorAction.RETRY,
  },
  flow_state_not_found: {
    title: 'Sign-in attempt not recognised',
    body: 'This link was opened in a different browser or session than the one that started it. Start again from the TABLE MASTER 25 app.',
    action: ErrorAction.RETRY,
  },
  flow_state_already_used: {
    title: 'This link has already been used',
    body: 'Each link works once only. If you still need access, request a new link.',
    action: ErrorAction.RESEND_VERIFICATION,
  },
  session_expired: {
    title: 'Your reset session expired',
    body: 'For security the reset session is short-lived. Request a new password reset email and try again.',
    action: ErrorAction.REQUEST_NEW_RESET,
  },
  session_not_found: {
    title: 'Session no longer available',
    body: 'Please request a new password reset email from the app or below.',
    action: ErrorAction.REQUEST_NEW_RESET,
  },
  refresh_token_not_found: {
    title: 'This link has already been used',
    body: 'Password reset and verification links can only be used once. Request a new link if you need to continue.',
    action: ErrorAction.REQUEST_NEW_RESET,
  },
  refresh_token_already_used: {
    title: 'This link has already been used',
    body: 'For your security a used link cannot be reused. Request a new one below.',
    action: ErrorAction.REQUEST_NEW_RESET,
  },
  bad_code_verifier: {
    title: 'Sign-in could not be completed in this browser',
    body: 'This link belongs to a sign-in that started inside the TABLE MASTER 25 app. Please continue there.',
    action: ErrorAction.OPEN_APP,
  },
  bad_jwt: {
    title: 'This link is invalid',
    body: 'The link is incomplete or was copied incorrectly. Open it from the original email, or request a new one.',
    action: ErrorAction.RESEND_VERIFICATION,
  },
  email_not_confirmed: {
    title: 'Email not verified yet',
    body: 'Please open the verification link in the email we sent you, then sign in.',
    action: ErrorAction.RESEND_VERIFICATION,
  },
  provider_email_needs_verification: {
    title: 'Email verification required',
    body: 'Verify your email address before signing in with this provider.',
    action: ErrorAction.RESEND_VERIFICATION,
  },
  user_already_exists: {
    title: 'Account already registered',
    body: 'That email address already has a TABLE MASTER 25 account. Use Sign In, or reset your password.',
    action: ErrorAction.SIGN_IN,
  },
  email_exists: {
    title: 'Account already registered',
    body: 'That email address already has a TABLE MASTER 25 account. Use Sign In, or reset your password.',
    action: ErrorAction.SIGN_IN,
  },
  user_not_found: {
    title: 'No account found for this link',
    body: 'We could not match this link to a TABLE MASTER 25 account. Check the email address you registered with.',
    action: ErrorAction.SIGN_IN,
  },
  invalid_credentials: {
    title: 'Incorrect email or password',
    body: 'Please try signing in again with your email and password.',
    action: ErrorAction.SIGN_IN,
  },
  weak_password: {
    title: 'Password is too weak',
    body: 'Choose a longer, stronger password and try again.',
    action: ErrorAction.RETRY,
  },
  same_password: {
    title: 'Choose a different password',
    body: 'Your new password must be different from the current one.',
    action: ErrorAction.RETRY,
  },
  reauthentication_needed: {
    title: 'Sign in again to change your password',
    body: 'This project requires a recent sign-in before a password can be changed. Sign in inside the app first.',
    action: ErrorAction.SIGN_IN,
  },
  current_password_required: {
    title: 'Current password required',
    body: 'This project requires your current password to set a new one. Change it inside the TABLE MASTER 25 app after signing in.',
    action: ErrorAction.OPEN_APP,
  },
  current_password_invalid: {
    title: 'Current password incorrect',
    body: 'The current password you entered does not match our records.',
    action: ErrorAction.RETRY,
  },
  over_email_send_rate_limit: {
    title: 'Too many emails requested',
    body: 'Supabase limits how many emails can be sent. Please wait a few minutes and try again.',
    action: ErrorAction.NONE,
  },
  over_request_rate_limit: {
    title: 'Too many attempts',
    body: 'Please wait about a minute before trying again.',
    action: ErrorAction.NONE,
  },
  validation_failed: {
    title: 'That request was not valid',
    body: 'Check the email address and try again.',
    action: ErrorAction.RETRY,
  },
  email_address_invalid: {
    title: 'Email address looks invalid',
    body: 'Please check the spelling of the email address.',
    action: ErrorAction.RETRY,
  },
  signup_disabled: {
    title: 'Registrations are closed',
    body: 'New sign-ups are disabled for this project. Please contact the app administrator.',
    action: ErrorAction.NONE,
  },
  user_banned: {
    title: 'This account cannot sign in',
    body: 'The account has been blocked. Please contact the app administrator.',
    action: ErrorAction.NONE,
  },
  captcha_failed: {
    title: 'Human verification failed',
    body: 'Please try again.',
    action: ErrorAction.RETRY,
  },
  unexpected_failure: {
    title: 'Something went wrong on the server',
    body: 'Your account data is safe. Please try again in a few minutes.',
    action: ErrorAction.RETRY,
  },
};

const MESSAGE_BASED_FALLBACKS = [
  [/expired/i, ERROR_COPY.otp_expired],
  [/already (been )?(used|redeemed)/i, ERROR_COPY.refresh_token_already_used],
  [/invalid (link|token|otp)/i, ERROR_COPY.bad_jwt],
  [/not confirmed/i, ERROR_COPY.email_not_confirmed],
  [/already registered|already exists/i, ERROR_COPY.user_already_exists],
  [/rate limit|too many/i, ERROR_COPY.over_request_rate_limit],
];

/**
 * Maps a GoTrue error code (or raw message) onto branded, child-friendly copy.
 * Never invents a success: unknown errors keep the server description visible.
 */
export function mapAuthError(errorCode, errorDescription = '') {
  const code = String(errorCode || '').trim().toLowerCase();
  const description = String(errorDescription || '').trim();

  if (code && ERROR_COPY[code]) {
    const copy = ERROR_COPY[code];
    return { code, title: copy.title, body: copy.body, action: copy.action, detail: description };
  }

  for (const [pattern, copy] of MESSAGE_BASED_FALLBACKS) {
    if (pattern.test(description)) {
      return { code, title: copy.title, body: copy.body, action: copy.action, detail: description };
    }
  }

  return {
    code,
    title: 'We could not complete that request',
    body: description || 'Please try again, or request a new link from the TABLE MASTER 25 app.',
    action: description ? ErrorAction.NONE : ErrorAction.RETRY,
    detail: description,
  };
}

/* ------------------------------------------------------------------ *
 * URL scrubbing + one-time-use guard
 * ------------------------------------------------------------------ */

/**
 * Returns the same URL with the fragment removed and sensitive query parameters
 * stripped, so tokens never stay in the address bar, browser history or a
 * Referer header. Pure string handling: safe for relative URLs too.
 */
export function scrubSensitiveUrl(rawUrl) {
  const input = String(rawUrl || '');
  const [beforeFragment] = splitOnce(input, '#');
  const [pathPart, queryRaw] = splitOnce(beforeFragment, '?');
  if (!queryRaw) return pathPart;
  const kept = queryRaw
    .split('&')
    .filter((pair) => pair && !SENSITIVE_PARAMS.includes(splitOnce(pair, '=')[0].toLowerCase()));
  return kept.length ? `${pathPart}?${kept.join('&')}` : pathPart;
}

/** True when a URL (or fragment/query) carries anything worth scrubbing. */
export function hasSensitiveParams(rawUrl) {
  const input = String(rawUrl || '');
  const [, fragment = ''] = splitOnce(input, '#');
  const [beforeFragment] = splitOnce(input, '#');
  const [, queryRaw = ''] = splitOnce(beforeFragment, '?');
  const params = { ...parseParams(queryRaw), ...parseParams(fragment) };
  return SENSITIVE_PARAMS.some((key) => Boolean(params[key]));
}

/**
 * Short, non-reversible fingerprint of a token, used only to remember that a
 * callback was already consumed. Single-use is enforced by Supabase itself; this
 * stops the page from re-submitting the same token after a refresh or a
 * re-delivered deep link.
 */
export function tokenFingerprint(value) {
  const input = String(value || '');
  if (!input) return '';
  let hash = 0x811c9dc5;
  for (let i = 0; i < input.length; i += 1) {
    hash ^= input.charCodeAt(i);
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return `tm25-${hash.toString(36)}-${input.length.toString(36)}`;
}

/**
 * Creates a consumed-callback registry. `storage` may be sessionStorage, an
 * in-memory Map-like object (tests) or omitted.
 */
export function createCallbackGuard(storage) {
  const KEY = 'tm25_consumed_callbacks';

  const read = () => {
    if (!storage) return [];
    try {
      const raw = storage.getItem(KEY);
      const parsed = raw ? JSON.parse(raw) : [];
      return Array.isArray(parsed) ? parsed : [];
    } catch {
      return [];
    }
  };

  const write = (list) => {
    if (!storage) return;
    try {
      // Keep the list tiny; only the most recent fingerprints matter.
      storage.setItem(KEY, JSON.stringify(list.slice(-25)));
    } catch {
      /* storage may be unavailable (private mode) - the guard still works in memory */
    }
  };

  const consumed = new Set(read());

  return {
    /** Returns true the first time a token/code is seen, false on any replay. */
    consume(value) {
      const fingerprint = tokenFingerprint(value);
      if (!fingerprint) return false;
      if (consumed.has(fingerprint)) return false;
      consumed.add(fingerprint);
      const list = read();
      if (!list.includes(fingerprint)) write([...list, fingerprint]);
      return true;
    },
    isConsumed(value) {
      return consumed.has(tokenFingerprint(value));
    },
  };
}

/* ------------------------------------------------------------------ *
 * Validation + rate limiting
 * ------------------------------------------------------------------ */

export function isValidEmail(email) {
  const value = String(email || '').trim();
  return value.length > 0 && value.length <= 254 && !/\s/.test(value) && /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/.test(value);
}

/**
 * Validates a new password + confirmation. `minLength` should match the Supabase
 * project's configured minimum (GoTrue default: 6).
 */
export function validateNewPassword(password, confirmPassword, minLength = DEFAULT_MIN_PASSWORD_LENGTH) {
  const pw = String(password || '');
  const confirm = String(confirmPassword || '');
  const passwordError = !pw
    ? 'Enter a new password.'
    : pw.length < minLength
      ? `Password must be at least ${minLength} characters (currently ${pw.length}).`
      : pw.length > 72
        ? 'Password is too long.'
        : '';
  const confirmError = !confirm
    ? 'Please confirm your new password.'
    : confirm !== pw
      ? 'Passwords do not match.'
      : '';
  return { valid: !passwordError && !confirmError, passwordError, confirmError };
}

/**
 * Client-side anti-spam guard for "resend" actions. Supabase also rate limits
 * email sends server-side (default 30 emails/hour), so this only improves the
 * player experience and stops accidental double taps.
 */
export function createRateLimiter({
  cooldownMs = 60_000,
  windowMs = 3_600_000,
  maxAttempts = 5,
  now = () => Date.now(),
} = {}) {
  let attempts = [];
  let lastAttemptAt = 0;

  return {
    state() {
      const current = now();
      attempts = attempts.filter((at) => current - at < windowMs);
      const waitMs = Math.max(0, cooldownMs - (current - lastAttemptAt));
      return {
        allowed: waitMs === 0 && attempts.length < maxAttempts,
        waitMs,
        attemptsUsed: attempts.length,
        attemptsLeft: Math.max(0, maxAttempts - attempts.length),
        blockedByHourlyLimit: attempts.length >= maxAttempts,
      };
    },
    record() {
      const current = now();
      attempts = attempts.filter((at) => current - at < windowMs);
      attempts.push(current);
      lastAttemptAt = current;
      return this.state();
    },
  };
}

/**
 * Classifies a value that arrived as a `token` query parameter.
 *
 * GoTrue's email links use `?token=<token_hash>` (getPath() in
 * templatemailer.go), and GET /auth/v1/verify treats that parameter as a token
 * hash. POST /auth/v1/verify, however, treats `token` as a raw OTP and then
 * requires an email/phone as well. A token hash is `sha256.Sum224` rendered as
 * hex (56 characters), an OTP is 6-10 digits, so the two are unambiguous.
 */
export function classifyTokenValue(value) {
  const raw = String(value || '');
  if (!raw) return 'none';
  if (/^[0-9]{6,10}$/.test(raw)) return 'otp';
  if (/^[0-9a-f]{40,128}$/i.test(raw)) return 'token_hash';
  return raw.length > 20 ? 'token_hash' : 'otp';
}

/* ------------------------------------------------------------------ *
 * Deep links back into the Android app (never carry tokens)
 * ------------------------------------------------------------------ */

/**
 * Builds the token-free deep link that returns the player to the app.
 * Tokens are deliberately excluded: the app must not receive secrets through a
 * custom-scheme URL that other apps could also register.
 */
export function buildAppDeepLink({ scheme = 'tablemaster25', host = 'auth-callback', type = '', verified = false, completed = false } = {}) {
  const params = [];
  if (type) params.push(`type=${encodeQueryValue(type)}`);
  if (verified) params.push('verified=1');
  if (completed) params.push('completed=1');
  return `${scheme}://${host}${params.length ? `?${params.join('&')}` : ''}`;
}

/* ------------------------------------------------------------------ *
 * Configuration validation (public values only)
 * ------------------------------------------------------------------ */

const PLACEHOLDER_PATTERN = /^(replace_me|replace_with|changeme|your[-_]?project|xxxx|tm25_replace)/i;

/**
 * Reads the `role` claim out of a Supabase JWT without any library.
 * A public anon key carries role "anon"; anything else (e.g. a privileged key)
 * must never be shipped in a static website.
 */
export function jwtRoleClaim(key) {
  const parts = String(key || '').split('.');
  if (parts.length < 2) return '';
  try {
    const normalized = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
    const decoded =
      typeof atob === 'function'
        ? atob(padded)
        : typeof Buffer !== 'undefined'
          ? Buffer.from(padded, 'base64').toString('utf8')
          : '';
    if (!decoded) return '';
    return String(JSON.parse(decoded).role || '');
  } catch {
    return '';
  }
}

/**
 * True when a key is anything other than a PUBLIC key.
 *
 * Supabase projects can carry two key styles, and both must be classified:
 *   • new style — `sb_publishable_...` (public) and `sb_secret_...` (privileged)
 *   • legacy    — JWTs, whose `role` claim is `anon` (public) or `service_role`
 * The legacy check alone cannot catch a secret key from the new system, because
 * those are not JWTs, so the shape is inspected first.
 */
export function isPrivilegedKey(key) {
  const value = String(key || '').trim();
  if (/^sb_secret_/i.test(value)) return true;
  if (/service[_-]?role/i.test(value)) return true;
  const role = jwtRoleClaim(value);
  return Boolean(role) && role !== 'anon' && role !== 'authenticated';
}

/**
 * Names the kind of key a value is, so configuration errors can be explained and
 * so the static gate can prove only public keys are ever committed.
 * @returns {'publishable'|'legacy-anon'|'secret'|'privileged-jwt'|'opaque'|'missing'}
 */
export function publicKeyKind(key) {
  const value = String(key || '').trim();
  if (!value) return 'missing';
  if (/^sb_publishable_/i.test(value)) return 'publishable';
  if (/^sb_secret_/i.test(value)) return 'secret';
  if (value.startsWith('eyJ')) {
    const role = jwtRoleClaim(value);
    if (role === 'anon' || role === 'authenticated') return 'legacy-anon';
    return role ? 'privileged-jwt' : 'opaque';
  }
  return 'opaque';
}

/**
 * Validates the site configuration. Only the project URL and the PUBLIC anon key
 * belong here; a service_role key must never be configured in a static site.
 */
export function validateConfig(config) {
  const rawUrl = String(config?.supabaseUrl || '').trim();
  const anonKey = String(config?.supabaseAnonKey || '').trim();
  const normalized = normalizeProjectUrl(rawUrl);

  if (!rawUrl || PLACEHOLDER_PATTERN.test(rawUrl)) {
    return { ok: false, normalized: '', problem: 'The Supabase project URL is not configured on this site yet.' };
  }
  if (!normalized) {
    return {
      ok: false,
      normalized: '',
      problem: 'The Supabase project URL is invalid. It must look like https://PROJECT_REF.supabase.co',
    };
  }
  if (!anonKey || PLACEHOLDER_PATTERN.test(anonKey)) {
    return { ok: false, normalized, problem: 'The Supabase anon (public) key is not configured on this site yet.' };
  }
  if (isPrivilegedKey(anonKey)) {
    const role = jwtRoleClaim(anonKey);
    return {
      ok: false,
      normalized,
      problem: role
        ? `Refusing to start: that key has the privileged role "${role}". A static website may only ever hold the public anon key.`
        : 'Refusing to start: that is a privileged secret key, not a public one. A static website may only ever hold the publishable or anon key.',
    };
  }
  if (anonKey.length < 20) {
    return { ok: false, normalized, problem: 'That anon key looks incomplete. Copy the full public key from the Supabase Dashboard.' };
  }
  return { ok: true, normalized, problem: '' };
}

/** Auth endpoint URL builder — appends /auth/v1 exactly once. */
export function authEndpoint(normalizedUrl, path) {
  if (!path.startsWith('/')) throw new Error(`Auth path must start with "/": ${path}`);
  const url = `${String(normalizedUrl).replace(/\/+$/, '')}/auth/v1${path}`;
  const occurrences = url.split('/auth/v1').length - 1;
  if (occurrences !== 1) {
    throw new Error(`Invalid Supabase auth endpoint: "/auth/v1" appears ${occurrences} times in ${url}`);
  }
  return url;
}
