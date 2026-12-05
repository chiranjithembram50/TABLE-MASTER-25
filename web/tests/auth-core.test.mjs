/**
 * Unit tests for the pure authentication-redirect core of the
 * TABLE MASTER 25 account verification website.
 * Run: cd web && npm test     (or: node --test web/tests)
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';

import {
  AuthActionType,
  CallbackKind,
  ErrorAction,
  buildAppDeepLink,
  classifyTokenValue,
  createCallbackGuard,
  createRateLimiter,
  encodeQueryValue,
  hasSensitiveParams,
  isPrivilegedKey,
  isValidEmail,
  jwtRoleClaim,
  mapAuthError,
  normalizeProjectUrl,
  parseAuthRedirect,
  parseParams,
  scrubSensitiveUrl,
  tokenFingerprint,
  validateConfig,
  validateNewPassword,
  withRecoveryMarker,
  RECOVERY_FLOW_PARAM,
  RECOVERY_FLOW_VALUE,
} from '../assets/js/auth-core.js';

const SITE = 'https://tablemaster25.example.com';

describe('parseAuthRedirect — real Supabase Auth (GoTrue) callback shapes', () => {
  test('implicit-flow signup verification arrives with the session in the fragment', () => {
    const parsed = parseAuthRedirect(
      `${SITE}/#access_token=eyJhbGci.eyJyb2xl.sig&refresh_token=rf_abc123&expires_in=3600&expires_at=1893456000&token_type=bearer&type=signup&sb=`,
    );
    assert.equal(parsed.kind, CallbackKind.VERIFIED_SESSION);
    assert.equal(parsed.type, AuthActionType.SIGNUP);
    assert.equal(parsed.tokens.accessToken, 'eyJhbGci.eyJyb2xl.sig');
    assert.equal(parsed.tokens.refreshToken, 'rf_abc123');
    assert.equal(parsed.tokens.expiresIn, 3600);
    assert.equal(parsed.fromSupabaseAuth, true);
  });

  test('implicit-flow password recovery arrives as a recovery session', () => {
    const parsed = parseAuthRedirect(`${SITE}/?type=recovery#access_token=rec.token.here&refresh_token=rf_9&type=recovery`);
    assert.equal(parsed.kind, CallbackKind.RECOVERY_SESSION);
    assert.equal(parsed.type, AuthActionType.RECOVERY);
    assert.equal(parsed.tokens.accessToken, 'rec.token.here');
  });

  test('GoTrue error redirects expose error_code and error_description', () => {
    const parsed = parseAuthRedirect(
      `${SITE}/?error_code=otp_expired&error_description=Email+not+confirmed#error_code=otp_expired&error_description=Email%20not%20confirmed&sb=`,
    );
    assert.equal(parsed.kind, CallbackKind.ERROR);
    assert.equal(parsed.errorCode, 'otp_expired');
    assert.equal(parsed.errorDescription, 'Email not confirmed');
  });

  test('a PKCE authorization code is recognised and never treated as a session', () => {
    const parsed = parseAuthRedirect(`${SITE}/?code=auth-code-xyz&type=recovery`);
    assert.equal(parsed.kind, CallbackKind.PKCE_CODE);
    assert.equal(parsed.code, 'auth-code-xyz');
    assert.equal(parsed.tokens, null);
  });

  test('an email link pointing straight at the site with a token hash is a verify request', () => {
    const parsed = parseAuthRedirect(`${SITE}/?token=v1-2f9c1a4b7d8e&type=signup&redirect_to=${encodeQueryValue(SITE)}`);
    assert.equal(parsed.kind, CallbackKind.VERIFY_REQUEST);
    assert.equal(parsed.token, 'v1-2f9c1a4b7d8e');
    assert.equal(parsed.type, AuthActionType.SIGNUP);
  });

  test('the token-free deep link back from the app is a verified notice', () => {
    const parsed = parseAuthRedirect('tablemaster25://auth-callback?type=signup&verified=1');
    assert.equal(parsed.kind, CallbackKind.VERIFIED_NOTICE);
    assert.equal(parsed.tokens, null);
  });

  test('a completed password reset notice is recognised', () => {
    const parsed = parseAuthRedirect('tablemaster25://auth-callback?type=recovery&completed=1');
    assert.equal(parsed.kind, CallbackKind.RECOVERY_COMPLETED);
  });

  test('a bare site visit has no callback at all', () => {
    assert.equal(parseAuthRedirect(`${SITE}/`).kind, CallbackKind.NONE);
    assert.equal(parseAuthRedirect('').kind, CallbackKind.NONE);
    assert.equal(parseAuthRedirect(undefined).kind, CallbackKind.NONE);
  });

  test('a GoTrue informational message keeps the player on the pending page', () => {
    const parsed = parseAuthRedirect(`${SITE}/?message=Confirmation+link+sent#message=Confirmation%20link%20sent&sb=`);
    assert.equal(parsed.kind, CallbackKind.MESSAGE);
    assert.equal(parsed.message, 'Confirmation link sent');
  });

  test('parameters are decoded and keys are case-insensitive', () => {
    const parsed = parseAuthRedirect(`${SITE}/#ACCESS_TOKEN=abc&type=SIGNUP`);
    assert.equal(parsed.tokens.accessToken, 'abc');
    assert.equal(parsed.type, 'signup');
  });

  test('malformed percent-escapes never throw', () => {
    const parsed = parseAuthRedirect(`${SITE}/#error_description=%E0%A4%A&error_code=bad_jwt`);
    assert.equal(parsed.kind, CallbackKind.ERROR);
    assert.equal(parsed.errorCode, 'bad_jwt');
  });
});

describe('mapAuthError — branded copy for real GoTrue error codes', () => {
  test('an expired verification link explains itself and offers a new email', () => {
    const mapped = mapAuthError('otp_expired', 'Email link expired');
    assert.equal(mapped.title, 'This link has expired');
    assert.equal(mapped.action, ErrorAction.RESEND_VERIFICATION);
    assert.match(mapped.body, /single-use/i);
  });

  test('an already-used refresh token offers a new reset link', () => {
    const mapped = mapAuthError('refresh_token_already_used');
    assert.equal(mapped.title, 'This link has already been used');
    assert.equal(mapped.action, ErrorAction.REQUEST_NEW_RESET);
  });

  test('a used flow state explains single-use links', () => {
    assert.equal(mapAuthError('flow_state_already_used').action, ErrorAction.RESEND_VERIFICATION);
  });

  test('an expired session offers a new password reset', () => {
    const mapped = mapAuthError('session_expired');
    assert.equal(mapped.action, ErrorAction.REQUEST_NEW_RESET);
    assert.match(mapped.title, /reset session expired/i);
  });

  test('a PKCE verifier mismatch tells the player to continue in the app', () => {
    const mapped = mapAuthError('bad_code_verifier');
    assert.equal(mapped.action, ErrorAction.OPEN_APP);
  });

  test('a weak or identical password is explained without blaming the player', () => {
    assert.equal(mapAuthError('weak_password').title, 'Password is too weak');
    assert.equal(mapAuthError('same_password').title, 'Choose a different password');
  });

  test('reauthentication requirements point at the app, not at a dead end', () => {
    assert.equal(mapAuthError('reauthentication_needed').action, ErrorAction.SIGN_IN);
    assert.equal(mapAuthError('current_password_required').action, ErrorAction.OPEN_APP);
  });

  test('email rate limiting is reported as too many attempts', () => {
    const mapped = mapAuthError('over_email_send_rate_limit');
    assert.equal(mapped.action, ErrorAction.NONE);
    assert.match(mapped.title, /too many emails/i);
  });

  test('unknown codes keep the server description visible instead of inventing success', () => {
    const mapped = mapAuthError('some_future_code', 'Supabase said something new');
    assert.equal(mapped.title, 'We could not complete that request');
    assert.equal(mapped.body, 'Supabase said something new');
  });

  test('unknown codes without a description fall back to a message-based guess', () => {
    assert.equal(mapAuthError('', 'Token has expired or already been used').title, 'This link has expired');
  });
});

describe('scrubSensitiveUrl — tokens must not linger in the address bar', () => {
  test('removes the fragment and every sensitive query parameter', () => {
    const dirty = `${SITE}/?type=recovery&code=abc#access_token=eyJhbGci.sig.sig&refresh_token=rf&type=recovery`;
    const clean = scrubSensitiveUrl(dirty);
    assert.equal(clean, `${SITE}/?type=recovery`);
    assert.equal(hasSensitiveParams(clean), false);
  });

  test('keeps harmless parameters such as page', () => {
    assert.equal(scrubSensitiveUrl(`${SITE}/?page=pending&utm=x#token_hash=abc`), `${SITE}/?page=pending&utm=x`);
  });

  test('a clean URL is returned unchanged', () => {
    assert.equal(scrubSensitiveUrl(`${SITE}/?page=pending`), `${SITE}/?page=pending`);
  });

  test('detects sensitive parameters in query and fragment', () => {
    assert.equal(hasSensitiveParams(`${SITE}/?token_hash=abc`), true);
    assert.equal(hasSensitiveParams(`${SITE}/#access_token=abc`), true);
    assert.equal(hasSensitiveParams(`${SITE}/?page=pending`), false);
  });
});

describe('createCallbackGuard — one-time use of a link', () => {
  test('a token can only be consumed once per browser session', () => {
    const store = new Map();
    const storage = {
      getItem: (key) => (store.has(key) ? store.get(key) : null),
      setItem: (key, value) => store.set(key, value),
    };
    const first = createCallbackGuard(storage);
    assert.equal(first.consume('hash-123'), true);
    assert.equal(first.consume('hash-123'), false);
    assert.equal(first.isConsumed('hash-123'), true);

    // A reload re-reads the stored fingerprints, so a replayed link still fails.
    const second = createCallbackGuard(storage);
    assert.equal(second.consume('hash-123'), false);
    assert.equal(second.consume('hash-456'), true);
  });

  test('fingerprints are stable but do not reveal the token', () => {
    const fingerprint = tokenFingerprint('super-secret-token-hash');
    assert.equal(fingerprint, tokenFingerprint('super-secret-token-hash'));
    assert.notEqual(fingerprint, tokenFingerprint('another-token'));
    assert.equal(fingerprint.includes('super-secret'), false);
    assert.match(fingerprint, /^tm25-[a-z0-9]+-[a-z0-9]+$/);
  });

  test('an empty value is never recorded', () => {
    const guard = createCallbackGuard(null);
    assert.equal(guard.consume(''), false);
  });

  test('broken storage does not break the guard', () => {
    const broken = {
      getItem: () => {
        throw new Error('denied');
      },
      setItem: () => {
        throw new Error('denied');
      },
    };
    const guard = createCallbackGuard(broken);
    assert.equal(guard.consume('abc'), true);
    assert.equal(guard.consume('abc'), false);
  });
});

describe('createRateLimiter — anti-spam for resend actions', () => {
  test('blocks a second request inside the cooldown and allows it afterwards', () => {
    let now = 1_000_000;
    const limiter = createRateLimiter({ cooldownMs: 60_000, maxAttempts: 5, now: () => now });
    assert.equal(limiter.state().allowed, true);
    limiter.record();
    assert.equal(limiter.state().allowed, false);
    assert.equal(limiter.state().waitMs, 60_000);
    now += 61_000;
    assert.equal(limiter.state().allowed, true);
  });

  test('enforces the hourly cap', () => {
    let now = 0;
    const limiter = createRateLimiter({ cooldownMs: 1_000, windowMs: 3_600_000, maxAttempts: 3, now: () => now });
    for (let i = 0; i < 3; i += 1) {
      now += 2_000;
      limiter.record();
    }
    now += 2_000;
    const state = limiter.state();
    assert.equal(state.allowed, false);
    assert.equal(state.blockedByHourlyLimit, true);
    assert.equal(state.attemptsLeft, 0);
    now += 3_600_001;
    assert.equal(limiter.state().allowed, true);
  });
});

describe('validateNewPassword — matches the app rules', () => {
  test('accepts a matching pair at or above the minimum length', () => {
    assert.deepEqual(validateNewPassword('tables25', 'tables25', 6), {
      valid: true,
      passwordError: '',
      confirmError: '',
    });
  });

  test('reports the exact short-password message used by the Android app', () => {
    const result = validateNewPassword('abc', 'abc', 6);
    assert.equal(result.valid, false);
    assert.equal(result.passwordError, 'Password must be at least 6 characters (currently 3).');
  });

  test('reports a mismatch', () => {
    const result = validateNewPassword('tables25', 'tables26', 6);
    assert.equal(result.valid, false);
    assert.equal(result.confirmError, 'Passwords do not match.');
  });

  test('reports an empty confirmation', () => {
    assert.equal(validateNewPassword('tables25', '', 6).confirmError, 'Please confirm your new password.');
  });

  test('respects a project minimum above the default', () => {
    assert.equal(validateNewPassword('tables25', 'tables25', 10).passwordError, 'Password must be at least 10 characters (currently 8).');
  });
});

describe('normalizeProjectUrl — the PGRST125 fix, shared with the Android app', () => {
  test('strips a Data API suffix that would break every auth request', () => {
    assert.equal(normalizeProjectUrl('https://abc123.supabase.co/rest/v1'), 'https://abc123.supabase.co');
    assert.equal(normalizeProjectUrl('https://abc123.supabase.co/auth/v1'), 'https://abc123.supabase.co');
    assert.equal(normalizeProjectUrl('https://abc123.supabase.co/rest/v1/'), 'https://abc123.supabase.co');
  });

  test('cleans whitespace, quotes and a missing scheme', () => {
    assert.equal(normalizeProjectUrl('  "abc123.supabase.co" \n'), 'https://abc123.supabase.co');
  });

  test('drops query strings and fragments', () => {
    assert.equal(normalizeProjectUrl('https://abc123.supabase.co?x=1#y'), 'https://abc123.supabase.co');
  });

  test('rejects a non-http scheme', () => {
    assert.equal(normalizeProjectUrl('ftp://abc123.supabase.co'), '');
    assert.equal(normalizeProjectUrl(''), '');
  });
});

describe('validateConfig — the site refuses to run misconfigured', () => {
  // Deliberately not JWT-shaped: the static checks forbid JWT-looking strings in the repo.
  const anonKey = 'public-anon-key-for-unit-tests-0123456789';

  test('accepts a project URL plus a long public key', () => {
    const result = validateConfig({ supabaseUrl: 'https://abc123.supabase.co', supabaseAnonKey: anonKey });
    assert.equal(result.ok, true);
    assert.equal(result.normalized, 'https://abc123.supabase.co');
  });

  test('rejects the shipped placeholder', () => {
    const result = validateConfig({
      supabaseUrl: 'REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL',
      supabaseAnonKey: 'REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY',
    });
    assert.equal(result.ok, false);
    assert.match(result.problem, /not configured/i);
  });

  test('rejects a blank anon key', () => {
    assert.equal(validateConfig({ supabaseUrl: 'https://abc123.supabase.co', supabaseAnonKey: '' }).ok, false);
  });

  test('rejects a privileged key by reading its role claim', () => {
    const payload = Buffer.from(JSON.stringify({ role: 'service_role' })).toString('base64url');
    const privileged = `eyJhbGciOiJIUzI1NiJ9.${payload}.sig`;
    assert.equal(jwtRoleClaim(privileged), 'service_role');
    assert.equal(isPrivilegedKey(privileged), true);
    const result = validateConfig({ supabaseUrl: 'https://abc123.supabase.co', supabaseAnonKey: privileged });
    assert.equal(result.ok, false);
    assert.match(result.problem, /privileged role/i);
  });

  test('accepts a real anon-key role claim', () => {
    const payload = Buffer.from(JSON.stringify({ role: 'anon', iss: 'supabase' })).toString('base64url');
    assert.equal(isPrivilegedKey(`eyJhbGciOiJIUzI1NiJ9.${payload}.sig`), false);
  });
});

describe('buildAppDeepLink — the callback into the Android app', () => {
  test('reuses the existing scheme and host', () => {
    assert.equal(buildAppDeepLink({ type: 'signup', verified: true }), 'tablemaster25://auth-callback?type=signup&verified=1');
  });

  test('a completed reset is signalled without any token', () => {
    const link = buildAppDeepLink({ type: 'recovery', completed: true });
    assert.equal(link, 'tablemaster25://auth-callback?type=recovery&completed=1');
    assert.equal(/token|code|secret/i.test(link), false);
  });

  test('the plain link carries no parameters at all', () => {
    assert.equal(buildAppDeepLink({}), 'tablemaster25://auth-callback');
  });
});

describe('classifyTokenValue — legacy token vs token hash', () => {
  test('a 56-character sha224 hex digest is a token hash', () => {
    const hash = 'a'.repeat(56);
    assert.equal(classifyTokenValue(hash), 'token_hash');
  });

  test('a 6-digit code is an OTP', () => {
    assert.equal(classifyTokenValue('123456'), 'otp');
  });

  test('empty input is classified as none', () => {
    assert.equal(classifyTokenValue(''), 'none');
  });
});

describe('parseParams / encodeQueryValue helpers', () => {
  test('parses plus-encoded spaces and drops empty pairs', () => {
    assert.deepEqual(parseParams('a=hello+world&&b=2'), { a: 'hello world', b: '2' });
  });

  test('encodes a redirect URL safely', () => {
    assert.equal(encodeQueryValue('tablemaster25://auth-callback'), 'tablemaster25%3A%2F%2Fauth-callback');
  });
});

describe('the ?flow=recovery marker — GoTrue drops `type` from its error redirect', () => {
  test('attaches the marker to an origin without changing the origin', () => {
    assert.equal(RECOVERY_FLOW_PARAM, 'flow');
    assert.equal(RECOVERY_FLOW_VALUE, 'recovery');
    assert.equal(
      withRecoveryMarker('https://table-master-25-auth.pages.dev'),
      'https://table-master-25-auth.pages.dev/?flow=recovery',
    );
    assert.equal(withRecoveryMarker('https://site.example/'), 'https://site.example/?flow=recovery');
  });

  test('drops any existing query and fragment, so no token can ride along', () => {
    assert.equal(
      withRecoveryMarker('https://site.example/?access_token=secret#refresh_token=also-secret'),
      'https://site.example/?flow=recovery',
    );
  });

  test('applying it twice is a no-op', () => {
    const once = withRecoveryMarker('https://site.example');
    assert.equal(withRecoveryMarker(once), once);
  });

  test('an empty origin produces no marker at all', () => {
    assert.equal(withRecoveryMarker(''), '');
    assert.equal(withRecoveryMarker('   '), '');
  });

  test('the marker is read back from a real GoTrue error redirect', () => {
    const parsed = parseAuthRedirect(
      'https://site.example/?flow=recovery#error_code=otp_expired&error_description=Email+link+is+invalid+or+has+expired&sb=',
    );
    assert.equal(parsed.kind, CallbackKind.ERROR);
    assert.equal(parsed.flow, RECOVERY_FLOW_VALUE);
    assert.equal(parsed.errorCode, 'otp_expired');
    assert.equal(parsed.errorDescription, 'Email link is invalid or has expired');
    assert.equal(parsed.type, '', 'prepErrorRedirectURL() writes no `type`, which is why the marker exists');
  });

  test('a successful implicit-flow recovery redirect keeps both type and the marker', () => {
    const parsed = parseAuthRedirect(
      'https://site.example/?flow=recovery#access_token=rec.token.here&refresh_token=rf_1&expires_in=3600&token_type=bearer&type=recovery&sb=',
    );
    assert.equal(parsed.kind, CallbackKind.RECOVERY_SESSION);
    assert.equal(parsed.flow, RECOVERY_FLOW_VALUE);
    assert.equal(parsed.tokens.accessToken, 'rec.token.here');
    assert.equal(parsed.tokens.expiresIn, 3600);
  });

  test('scrubbing removes the tokens but keeps the marker, so a refresh still knows the flow', () => {
    const url = 'https://site.example/?flow=recovery#access_token=rec.token.here&type=recovery&sb=';
    assert.equal(hasSensitiveParams(url), true);
    assert.equal(scrubSensitiveUrl(url), 'https://site.example/?flow=recovery');
    assert.equal(parseAuthRedirect(scrubSensitiveUrl(url)).flow, RECOVERY_FLOW_VALUE);
  });

  test('the marker alone is not sensitive and never triggers a scrub', () => {
    assert.equal(hasSensitiveParams('https://site.example/?flow=recovery'), false);
    assert.equal(scrubSensitiveUrl('https://site.example/?flow=recovery'), 'https://site.example/?flow=recovery');
  });

  test('a verification link is never marked as recovery', () => {
    assert.equal(parseAuthRedirect(`${SITE}/?error_code=otp_expired&type=signup`).flow, '');
    assert.equal(parseAuthRedirect(`${SITE}/`).flow, '');
  });
});
