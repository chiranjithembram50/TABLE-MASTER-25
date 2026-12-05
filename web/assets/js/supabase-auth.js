/**
 * TABLE MASTER 25 — Account Verification website
 * Supabase Auth client (fetch based, no SDK, no server).
 *
 * Only the PUBLIC anon key is used. Every call is made directly from the
 * player's browser to the existing Supabase project, exactly like the Android
 * app does, so no secret ever reaches this site and no backend is required.
 *
 * Endpoints used (all verified against supabase/auth routes):
 *   POST /auth/v1/verify   {type, token_hash | token}  -> completes an email link
 *   GET  /auth/v1/user     Authorization: Bearer <access_token> -> validates a session
 *   PUT  /auth/v1/user     {password} -> sets the new password for a recovery session
 *   POST /auth/v1/resend   {type: 'signup' | 'email_change', email}
 *   POST /auth/v1/recover  {email} + `redirect_to` REQUEST HEADER
 *
 * `redirect_to` must be a header (or query parameter): GoTrue reads it with
 * r.Header.Get("redirect_to") and r.ParseForm(), not from the JSON body.
 */

import { authEndpoint, classifyTokenValue, mapAuthError, normalizeProjectUrl, validateConfig, withRecoveryMarker } from './auth-core.js';

/** Thrown for any failed Supabase call, already mapped to branded copy. */
export class SupabaseAuthError extends Error {
  constructor(message, { code = '', status = 0, title = '', body = '', detail = '', action = 'none', retryable = false } = {}) {
    super(message);
    this.name = 'SupabaseAuthError';
    this.code = code;
    this.status = status;
    this.title = title || message;
    this.body = body || message;
    this.detail = detail;
    this.action = action;
    this.retryable = retryable;
  }
}

function extractErrorPayload(status, payload) {
  const rawCode = payload?.error_code || payload?.code || payload?.errorCode || '';
  const rawMessage = payload?.error_description || payload?.message || payload?.msg || payload?.error || '';
  const mapped = mapAuthError(rawCode, rawMessage);
  const retryable = status === 0 || status === 429 || status >= 500;
  return new SupabaseAuthError(rawMessage || mapped.body, {
    code: String(rawCode).toLowerCase(),
    status,
    // `title` / `body` are the branded explanation; `detail` keeps the server's
    // own wording so a new or unusual Supabase error is never hidden.
    title: mapped.title,
    body: mapped.body,
    detail: rawMessage,
    action: mapped.action,
    retryable,
  });
}

function offlineError() {
  const mapped = mapAuthError('over_request_rate_limit', '');
  return new SupabaseAuthError('No internet connection. Check your network and try again.', {
    code: 'network_error',
    status: 0,
    title: 'No internet connection',
    body: 'Your device is offline. Reconnect and try again — nothing has been changed.',
    action: mapped.action,
    retryable: true,
  });
}

export function createSupabaseAuthClient({ url, anonKey, fetchImpl, timeoutMs = 20_000 } = {}) {
  const config = validateConfig({ supabaseUrl: url, supabaseAnonKey: anonKey });
  const baseUrl = config.normalized || normalizeProjectUrl(url);
  const doFetch = fetchImpl || ((...args) => fetch(...args));

  async function request(path, { method = 'GET', body, accessToken, redirectTo } = {}) {
    if (!config.ok) {
      throw new SupabaseAuthError(config.problem, {
        code: 'site_not_configured',
        status: 0,
        title: 'This page is not configured yet',
        body: config.problem,
        action: 'none',
      });
    }
    const endpoint = authEndpoint(baseUrl, path);
    const headers = {
      apikey: anonKey,
      Authorization: `Bearer ${accessToken || anonKey}`,
    };
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    if (redirectTo) headers['redirect_to'] = redirectTo;

    const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
    const timer = controller && timeoutMs > 0 ? setTimeout(() => controller.abort(), timeoutMs) : null;
    let response;
    try {
      response = await doFetch(endpoint, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: controller ? controller.signal : undefined,
      });
    } catch (error) {
      if (timer) clearTimeout(timer);
      if (error && error.name === 'AbortError') {
        throw extractErrorPayload(0, { message: 'The request timed out. Please try again.' });
      }
      throw offlineError();
    }
    if (timer) clearTimeout(timer);

    const text = await response.text();
    let payload = null;
    if (text) {
      try {
        payload = JSON.parse(text);
      } catch {
        payload = null;
      }
    }
    if (!response.ok) {
      throw extractErrorPayload(response.status, payload || {});
    }
    return payload;
  }

  return {
    baseUrl,
    isConfigured: config.ok,
    configurationProblem: config.problem,

    /**
     * Completes an email link that pointed straight at this site with a
     * token_hash (the format our custom templates use). Returns tokens for the
     * implicit flow so the page can validate the session and, for recovery,
     * change the password. Supabase rejects a reused or expired hash.
     */
    async verifyTokenHash({ type, tokenHash, token }) {
      // POST /auth/v1/verify accepts ONLY `token_hash` + `type`, or `token`
      // (a raw OTP) together with an email/phone. Email links carry the hash in
      // a `token` parameter, so classify before choosing the request body.
      const value = String(tokenHash || token || '');
      const kind = tokenHash ? 'token_hash' : classifyTokenValue(value);
      if (kind === 'otp') {
        throw new SupabaseAuthError('A one-time code needs the email address as well.', {
          code: 'validation_failed',
          status: 0,
          title: 'This link needs to be opened from your email',
          body: 'This page received a short code instead of a verification link. Please open the button in the email we sent you.',
          action: 'none',
        });
      }
      return request('/verify', { method: 'POST', body: { type, token_hash: value } });
    },

    /** Validates an access token by asking Supabase for the user it belongs to. */
    getUser(accessToken) {
      return request('/user', { method: 'GET', accessToken });
    },

    /** Sets a new password using an authenticated (recovery) session. */
    updatePassword(accessToken, password) {
      return request('/user', { method: 'PUT', accessToken, body: { password } });
    },

    /** Re-sends the account verification email. Rate limited server side too. */
    resendVerification(email) {
      return request('/resend', { method: 'POST', body: { type: 'signup', email: String(email || '').trim() } });
    },

    /**
     * Starts a password recovery. The email link lands back on this site.
     * GoTrue answers 200 {} even for unknown emails, so the caller must not
     * claim the account exists.
     *
     * `redirect_to` always carries the ?flow=recovery marker, applied here rather
     * than by the caller so it can never be forgotten: GoTrue drops `type` from
     * its error redirect, and without the marker a failed reset link is
     * indistinguishable from a failed verification link. Applying it twice is a
     * no-op, so a caller may pass an already-marked URL.
     */
    requestPasswordReset(email, redirectTo) {
      return request('/recover', {
        method: 'POST',
        body: { email: String(email || '').trim() },
        redirectTo: withRecoveryMarker(redirectTo),
      });
    },
  };
}
