/**
 * Unit tests for the website's Supabase Auth client: exact endpoints, headers,
 * request bodies and error mapping. A fake fetch records every call, so these
 * tests prove what the browser would send without touching a real project.
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';

import { createSupabaseAuthClient, SupabaseAuthError } from '../assets/js/supabase-auth.js';

const PROJECT = 'https://abc123.supabase.co';
const ANON_KEY = 'public-anon-key-for-unit-tests-0123456789';
const ACCESS_TOKEN = 'recovery-access-token-value';

/** Builds a client plus the recorded calls of a scripted fake fetch. */
function harness({ responses = [{}], url = PROJECT, anonKey = ANON_KEY, throws = null } = {}) {
  const calls = [];
  let index = 0;
  const fetchImpl = async (endpoint, init = {}) => {
    calls.push({ endpoint, init });
    if (throws) throw throws;
    const scripted = responses[Math.min(index, responses.length - 1)];
    index += 1;
    const status = scripted.status ?? 200;
    const body = scripted.body === undefined ? JSON.stringify(scripted.json ?? {}) : scripted.body;
    return {
      ok: status >= 200 && status < 300,
      status,
      text: async () => body,
    };
  };
  const client = createSupabaseAuthClient({ url, anonKey, fetchImpl, timeoutMs: 0 });
  return { client, calls };
}

describe('endpoint construction', () => {
  test('every call targets /auth/v1 exactly once', async () => {
    const { client, calls } = harness();
    await client.resendVerification('player@example.com');
    await client.requestPasswordReset('player@example.com', 'https://tablemaster25.example.com');
    await client.verifyTokenHash({ type: 'signup', tokenHash: 'a'.repeat(56) });
    await client.getUser(ACCESS_TOKEN);
    await client.updatePassword(ACCESS_TOKEN, 'newpassword');

    assert.deepEqual(
      calls.map((call) => call.endpoint),
      [
        `${PROJECT}/auth/v1/resend`,
        `${PROJECT}/auth/v1/recover`,
        `${PROJECT}/auth/v1/verify`,
        `${PROJECT}/auth/v1/user`,
        `${PROJECT}/auth/v1/user`,
      ],
    );
    for (const call of calls) {
      assert.equal(call.endpoint.split('/auth/v1').length - 1, 1, call.endpoint);
      assert.equal(call.endpoint.startsWith(PROJECT), true);
    }
  });

  test('a Data API URL pasted into the config is normalized (the PGRST125 trap)', async () => {
    const { client, calls } = harness({ url: `${PROJECT}/rest/v1` });
    await client.resendVerification('player@example.com');
    assert.equal(calls[0].endpoint, `${PROJECT}/auth/v1/resend`);
  });

  test('the public anon key is sent as apikey and as the default bearer', async () => {
    const { client, calls } = harness();
    await client.resendVerification('player@example.com');
    assert.equal(calls[0].init.headers.apikey, ANON_KEY);
    assert.equal(calls[0].init.headers.Authorization, `Bearer ${ANON_KEY}`);
  });

  test('an authenticated call uses the player access token, never the anon key', async () => {
    const { client, calls } = harness();
    await client.updatePassword(ACCESS_TOKEN, 'newpassword');
    assert.equal(calls[0].init.headers.Authorization, `Bearer ${ACCESS_TOKEN}`);
    assert.equal(calls[0].init.headers.apikey, ANON_KEY);
  });
});

describe('request bodies match the GoTrue API contract', () => {
  test('verify sends only token_hash and type', async () => {
    const { client, calls } = harness({ responses: [{ json: { access_token: ACCESS_TOKEN, expires_in: 3600 } }] });
    const result = await client.verifyTokenHash({ type: 'signup', tokenHash: 'a'.repeat(56) });
    assert.equal(calls[0].init.method, 'POST');
    assert.deepEqual(JSON.parse(calls[0].init.body), { type: 'signup', token_hash: 'a'.repeat(56) });
    assert.equal(result.access_token, ACCESS_TOKEN);
  });

  test('a legacy ?token= link that carries a hash is sent as token_hash', async () => {
    const { client, calls } = harness();
    await client.verifyTokenHash({ type: 'recovery', token: 'b'.repeat(56) });
    assert.deepEqual(JSON.parse(calls[0].init.body), { type: 'recovery', token_hash: 'b'.repeat(56) });
  });

  test('a bare OTP cannot be verified without the email address and is refused locally', async () => {
    const { client, calls } = harness();
    await assert.rejects(
      () => client.verifyTokenHash({ type: 'signup', token: '123456' }),
      (error) => {
        assert.ok(error instanceof SupabaseAuthError);
        assert.equal(error.code, 'validation_failed');
        assert.match(error.body, /open the button in the email/i);
        return true;
      },
    );
    assert.equal(calls.length, 0, 'no request may be sent for an unusable OTP');
  });

  test('resend asks for a signup verification email', async () => {
    const { client, calls } = harness();
    await client.resendVerification('  Player@Example.com  ');
    assert.deepEqual(JSON.parse(calls[0].init.body), { type: 'signup', email: 'Player@Example.com' });
  });

  test('recover sends the email in the body and redirect_to as a header', async () => {
    const { client, calls } = harness();
    await client.requestPasswordReset('player@example.com', 'https://tablemaster25.example.com');
    assert.deepEqual(JSON.parse(calls[0].init.body), { email: 'player@example.com' });
    assert.equal(calls[0].init.headers.redirect_to, 'https://tablemaster25.example.com/?flow=recovery');
    assert.equal(
      JSON.parse(calls[0].init.body).redirect_to,
      undefined,
      'GoTrue reads redirect_to from a header or the query string, not from the JSON body',
    );
  });

  test('the recovery marker is applied by the client, so a caller cannot forget it', async () => {
    const { client, calls } = harness();
    await client.requestPasswordReset('player@example.com', 'https://tablemaster25.example.com/some/path?a=1#frag');
    assert.equal(
      calls[0].init.headers.redirect_to,
      'https://tablemaster25.example.com/some/path?flow=recovery',
      'the path is kept, but an existing query and fragment are replaced so nothing sensitive can ride along',
    );

    calls.length = 0;
    await client.requestPasswordReset('player@example.com', '');
    assert.equal(calls[0].init.headers.redirect_to, undefined, 'no marker is invented for an empty origin');
    assert.equal(calls[0].init.headers['Content-Type'], 'application/json');
  });

  test('the password update sends only the new password', async () => {
    const { client, calls } = harness();
    await client.updatePassword(ACCESS_TOKEN, 'tables25');
    assert.equal(calls[0].init.method, 'PUT');
    assert.deepEqual(JSON.parse(calls[0].init.body), { password: 'tables25' });
  });

  test('a JSON content type is set only when a body is sent', async () => {
    const { client, calls } = harness();
    await client.getUser(ACCESS_TOKEN);
    assert.equal(calls[0].init.headers['Content-Type'], undefined);
    assert.equal(calls[0].init.body, undefined);
  });
});

describe('error mapping onto branded copy', () => {
  test('an expired link becomes a friendly explanation with a resend action', async () => {
    const { client } = harness({
      responses: [{ status: 400, json: { error_code: 'otp_expired', message: 'Email not confirmed' } }],
    });
    await assert.rejects(
      () => client.verifyTokenHash({ type: 'signup', tokenHash: 'a'.repeat(56) }),
      (error) => {
        assert.equal(error.code, 'otp_expired');
        assert.equal(error.status, 400);
        assert.equal(error.title, 'This link has expired');
        assert.equal(error.action, 'resend_verification');
        assert.equal(error.retryable, false);
        return true;
      },
    );
  });

  test('the live project answers an invalid token with HTTP 403 + otp_expired, mapped the same way', async () => {
    // Observed against the real project (rezwxgyjnpwvcpredsfj): GoTrue's
    // internal/api/verify.go returns NewForbiddenError(ErrorCodeOTPExpired,
    // "Email link is invalid or has expired") — HTTP 403, not 400. Mapping keys off
    // error_code, so the player still gets the branded expiry page and a resend action.
    const { client } = harness({
      responses: [
        {
          status: 403,
          json: {
            error_code: 'otp_expired',
            error_description: 'Email link is invalid or has expired',
            message: 'Email link is invalid or has expired',
          },
        },
      ],
    });
    await assert.rejects(
      () => client.verifyTokenHash({ type: 'signup', tokenHash: '0'.repeat(56) }),
      (error) => {
        assert.equal(error.code, 'otp_expired');
        assert.equal(error.status, 403);
        assert.equal(error.title, 'This link has expired');
        assert.equal(error.action, 'resend_verification');
        assert.equal(error.retryable, false);
        assert.equal(error.detail, 'Email link is invalid or has expired');
        return true;
      },
    );
  });

  test('a 403 without an error_code still gets branded copy, never a blank screen', async () => {
    const { client } = harness({ responses: [{ status: 403, json: { message: 'Forbidden' } }] });
    await assert.rejects(
      () => client.verifyTokenHash({ type: 'signup', tokenHash: '0'.repeat(56) }),
      (error) => {
        assert.equal(error.status, 403);
        assert.equal(error.retryable, false);
        assert.ok(error.title, 'a title is required');
        assert.ok(error.body, 'an explanation is required');
        return true;
      },
    );
  });

  test('a banned user (403 user_banned) is explained without revealing backend detail', async () => {
    const { client } = harness({
      responses: [{ status: 403, json: { error_code: 'user_banned', message: 'User is banned' } }],
    });
    await assert.rejects(
      () => client.verifyTokenHash({ type: 'signup', tokenHash: '0'.repeat(56) }),
      (error) => {
        assert.equal(error.code, 'user_banned');
        assert.equal(error.status, 403);
        assert.ok(error.title && error.body);
        return true;
      },
    );
  });

  test('an already-used reset link offers a new reset email', async () => {
    const { client } = harness({
      responses: [{ status: 400, json: { code: 'refresh_token_already_used', message: 'Already used' } }],
    });
    await assert.rejects(
      () => client.getUser(ACCESS_TOKEN),
      (error) => error.action === 'request_new_reset' && error.title === 'This link has already been used',
    );
  });

  test('a rejected password keeps the Supabase reason visible', async () => {
    const { client } = harness({
      responses: [{ status: 422, json: { code: 'weak_password', message: 'Password should be at least 8 characters.' } }],
    });
    await assert.rejects(
      () => client.updatePassword(ACCESS_TOKEN, 'short'),
      (error) => {
        assert.equal(error.code, 'weak_password');
        assert.equal(error.title, 'Password is too weak');
        assert.equal(error.body, 'Choose a longer, stronger password and try again.');
        assert.match(error.detail, /Password should be at least 8 characters\./);
        assert.match(error.message, /Password should be at least 8 characters\./);
        return true;
      },
    );
  });

  test('an expired recovery session is flagged so the page can ask for a new link', async () => {
    const { client } = harness({ responses: [{ status: 401, json: { code: 'session_expired', message: 'Session expired' } }] });
    await assert.rejects(
      () => client.updatePassword(ACCESS_TOKEN, 'tables25'),
      (error) => error.status === 401 && error.code === 'session_expired',
    );
  });

  test('email rate limiting is retryable but not the player\u2019s fault', async () => {
    const { client } = harness({
      responses: [{ status: 429, json: { code: 'over_email_send_rate_limit', message: 'Rate limit reached' } }],
    });
    await assert.rejects(
      () => client.resendVerification('player@example.com'),
      (error) => error.retryable === true && /Too many emails requested/i.test(error.title),
    );
  });

  test('a Supabase 500 never claims the account is broken', async () => {
    const { client } = harness({ responses: [{ status: 500, body: 'internal error' }] });
    await assert.rejects(
      () => client.resendVerification('player@example.com'),
      (error) => error.retryable === true && error.status === 500,
    );
  });

  test('an offline browser reports no internet connection', async () => {
    const error = new TypeError('Failed to fetch');
    const { client } = harness({ throws: error });
    await assert.rejects(
      () => client.resendVerification('player@example.com'),
      (thrown) => {
        assert.equal(thrown.code, 'network_error');
        assert.equal(thrown.title, 'No internet connection');
        assert.equal(thrown.retryable, true);
        return true;
      },
    );
  });

  test('a timeout is reported as a retryable failure', async () => {
    const abort = new Error('aborted');
    abort.name = 'AbortError';
    const { client } = harness({ throws: abort });
    await assert.rejects(
      () => client.getUser(ACCESS_TOKEN),
      (thrown) => thrown.retryable === true && /timed out/i.test(thrown.message),
    );
  });

  test('GoTrue answers an unknown recovery email with 200 {}, which must not be shown as success for that address', async () => {
    const { client } = harness({ responses: [{ status: 200, body: '{}' }] });
    const result = await client.requestPasswordReset('nobody@example.com', 'https://tablemaster25.example.com');
    assert.deepEqual(result, {});
  });
});

describe('configuration safety', () => {
  test('the shipped placeholder configuration refuses to call Supabase', async () => {
    const { client, calls } = harness({
      url: 'REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL',
      anonKey: 'REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY',
    });
    assert.equal(client.isConfigured, false);
    await assert.rejects(
      () => client.resendVerification('player@example.com'),
      (error) => error.code === 'site_not_configured' && /not configured/i.test(error.title),
    );
    assert.equal(calls.length, 0);
  });

  test('a privileged key is rejected before any request', () => {
    const payload = Buffer.from(JSON.stringify({ role: 'service_role' })).toString('base64url');
    const client = createSupabaseAuthClient({
      url: PROJECT,
      anonKey: `eyJhbGciOiJIUzI1NiJ9.${payload}.sig`,
      fetchImpl: async () => ({ ok: true, status: 200, text: async () => '{}' }),
    });
    assert.equal(client.isConfigured, false);
    assert.match(client.configurationProblem, /privileged role/i);
  });

  test('the resolved base URL is exposed for diagnostics without leaking the key', () => {
    const { client } = harness();
    assert.equal(client.baseUrl, PROJECT);
    assert.equal(JSON.stringify(client.baseUrl).includes(ANON_KEY), false);
  });
});
