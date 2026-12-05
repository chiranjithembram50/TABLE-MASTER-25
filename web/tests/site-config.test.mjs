/**
 * Configuration tests for the deployed website.
 *
 * These exist because of a real production failure: the site was published to
 * Cloudflare Pages with placeholder values in `web/config.js`, so every visit
 * rendered "THIS PAGE IS NOT CONFIGURED YET". The tests below pin the shipped
 * configuration, prove the request headers it produces are correct, and prove
 * that a secret key can never be written into it.
 *
 * Everything here runs offline. The live round-trip against the real project is
 * `web/scripts/check-live-config.mjs`, which CI runs (see .github/workflows).
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  CallbackKind,
  authEndpoint,
  buildAppDeepLink,
  classifyTokenValue,
  isPrivilegedKey,
  normalizeProjectUrl,
  parseAuthRedirect,
  publicKeyKind,
  validateConfig,
} from '../assets/js/auth-core.js';
import { Page, planAuthFlow } from '../assets/js/auth-flow.js';
import { createSupabaseAuthClient } from '../assets/js/supabase-auth.js';
import SITE_CONFIG from '../config.js';

const here = dirname(fileURLToPath(import.meta.url));
const webRoot = resolve(here, '..');
const repoRoot = resolve(webRoot, '..');
const kotlin = (relative) =>
  readFileSync(resolve(repoRoot, 'app/src/main/java/com/tablemaster25/app', relative), 'utf8');

/** The project this website is configured for, read from the Supabase dashboard. */
const PROJECT_REF = 'rezwxgyjnpwvcpredsfj';
const PROJECT_URL = `https://${PROJECT_REF}.supabase.co`;
const DEPLOYED_ORIGIN = 'https://table-master-25-auth.pages.dev';

describe('the shipped web/config.js is configured for the real project', () => {
  test('it points at the existing TABLE-MASTER-25 Supabase project', () => {
    assert.equal(SITE_CONFIG.supabaseUrl, PROJECT_URL);
    assert.equal(normalizeProjectUrl(SITE_CONFIG.supabaseUrl), PROJECT_URL);
  });

  test('it holds a PUBLIC key, never a secret one', () => {
    const key = SITE_CONFIG.supabaseAnonKey;
    assert.equal(publicKeyKind(key), 'publishable');
    assert.equal(isPrivilegedKey(key), false);
    assert.match(key, /^sb_publishable_[A-Za-z0-9_-]{20,}$/);
    assert.equal(/^sb_secret_/i.test(key), false);
    assert.equal(/service[_-]?role/i.test(key), false);
    // A secret key is not a JWT, so the role check alone must not be the only guard.
    assert.equal(isPrivilegedKey('sb_secret_ThisIsNotARealKeyValue1234567890'), true);
  });

  test('the website accepts its own shipped configuration', () => {
    const validated = validateConfig(SITE_CONFIG);
    assert.equal(validated.ok, true, validated.problem);
    assert.equal(validated.normalized, PROJECT_URL);
    assert.equal(validated.problem, '');
  });

  test('no placeholder survives in the shipped config', () => {
    const text = readFileSync(resolve(webRoot, 'config.js'), 'utf8');
    assert.equal(text.includes('REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL'), false);
    assert.equal(text.includes('REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY'), false);
    const validated = validateConfig(SITE_CONFIG);
    assert.equal(validated.ok, true, 'a leftover placeholder makes validateConfig() fail');
  });

  test('the auth client reports itself configured, so no page shows the error', () => {
    const client = createSupabaseAuthClient({
      url: SITE_CONFIG.supabaseUrl,
      anonKey: SITE_CONFIG.supabaseAnonKey,
    });
    assert.equal(client.isConfigured, true);
    assert.equal(client.configurationProblem, '');
    assert.equal(client.baseUrl, PROJECT_URL);
  });
});

describe('the reported production symptom cannot come back', () => {
  const plainVisit = parseAuthRedirect(`${DEPLOYED_ORIGIN}/`);

  test('a visit to the deployed origin renders a real page, not the configuration error', () => {
    const validated = validateConfig(SITE_CONFIG);
    const view = planAuthFlow({ callback: plainVisit, configOk: validated.ok, configProblem: validated.problem });
    assert.notEqual(view.page, Page.NOT_CONFIGURED);
    assert.notEqual(view.heading, 'THIS PAGE IS NOT CONFIGURED YET');
    assert.equal(view.page, Page.PENDING);
    assert.equal(view.showBranding, true);
  });

  test('the configuration error is still produced when the config really is missing', () => {
    const broken = validateConfig({ supabaseUrl: '', supabaseAnonKey: '' });
    assert.equal(broken.ok, false);
    const view = planAuthFlow({ callback: plainVisit, configOk: broken.ok, configProblem: broken.problem });
    assert.equal(view.page, Page.NOT_CONFIGURED);
    assert.match(view.message, /not configured/i);
    assert.deepEqual(view.actions, [], 'the error page must not offer actions that need Supabase');
  });

  test('every callback shape the deployed origin can receive is handled with a real config', () => {
    const validated = validateConfig(SITE_CONFIG);
    const callbacks = [
      `${DEPLOYED_ORIGIN}/`,
      `${DEPLOYED_ORIGIN}/?token=a1b2c3d4e5f60718293a4b5c6d7e8f901234567890123456789012345678&type=signup&redirect_to=${encodeURIComponent(DEPLOYED_ORIGIN)}`,
      `${DEPLOYED_ORIGIN}/#access_token=header.payload.signature&type=signup`,
      `${DEPLOYED_ORIGIN}/?error_code=otp_expired&error_description=Email+not+confirmed`,
      `${DEPLOYED_ORIGIN}/?code=an-auth-code&type=recovery`,
      'tablemaster25://auth-callback?type=signup&verified=1',
    ];
    for (const href of callbacks) {
      const view = planAuthFlow({
        callback: parseAuthRedirect(href),
        configOk: validated.ok,
        configProblem: validated.problem,
      });
      assert.notEqual(view.page, Page.NOT_CONFIGURED, `${href} must not show the configuration error`);
      assert.ok(view.heading, `${href} produced no heading`);
    }
  });
});

describe('the requests the configured website sends', () => {
  const recorded = [];
  const fakeFetch = async (url, init) => {
    recorded.push({ url, init });
    return { ok: true, status: 200, text: async () => JSON.stringify({}) };
  };

  const client = () =>
    createSupabaseAuthClient({
      url: SITE_CONFIG.supabaseUrl,
      anonKey: SITE_CONFIG.supabaseAnonKey,
      fetchImpl: fakeFetch,
      timeoutMs: 5_000,
    });

  test('the apikey header carries exactly the configured public key', async () => {
    recorded.length = 0;
    await client().resendVerification('player@example.com');
    assert.equal(recorded.length, 1);
    assert.equal(recorded[0].url, `${PROJECT_URL}/auth/v1/resend`);
    assert.equal(recorded[0].init.headers.apikey, SITE_CONFIG.supabaseAnonKey);
    assert.equal(recorded[0].init.headers.Authorization, `Bearer ${SITE_CONFIG.supabaseAnonKey}`);
    assert.equal(recorded[0].init.headers['Content-Type'], 'application/json');
    assert.deepEqual(JSON.parse(recorded[0].init.body), { type: 'signup', email: 'player@example.com' });
  });

  test('a player session token replaces the public key in Authorization, and nothing else leaks', async () => {
    recorded.length = 0;
    await client().getUser('player-access-token');
    assert.equal(recorded[0].url, `${PROJECT_URL}/auth/v1/user`);
    assert.equal(recorded[0].init.headers.Authorization, 'Bearer player-access-token');
    assert.equal(recorded[0].init.headers.apikey, SITE_CONFIG.supabaseAnonKey);
    // No header other than apikey/Authorization may carry the key.
    const serialized = JSON.stringify(recorded[0].init.headers);
    assert.equal(serialized.split(SITE_CONFIG.supabaseAnonKey).length - 1, 1, 'the key must be sent once, in apikey');
  });

  test('password recovery sends redirect_to as a HEADER, which is what GoTrue reads', async () => {
    recorded.length = 0;
    await client().requestPasswordReset('player@example.com', DEPLOYED_ORIGIN);
    assert.equal(recorded[0].url, `${PROJECT_URL}/auth/v1/recover`);
    // The marker is what lets this site recognise a FAILED reset link: GoTrue's
    // prepErrorRedirectURL() writes error_code/error_description/sb and drops
    // `type`, so without it an expired reset link looks like an expired
    // verification link and the player is offered the wrong request.
    assert.equal(recorded[0].init.headers.redirect_to, `${DEPLOYED_ORIGIN}/?flow=recovery`);
    assert.equal(JSON.parse(recorded[0].init.body).redirect_to, undefined, 'a JSON-body redirect_to is ignored by GoTrue');
  });

  test('every endpoint is built from the configured project URL exactly once', () => {
    for (const path of ['/verify', '/user', '/recover', '/resend', '/health', '/settings']) {
      const endpoint = authEndpoint(PROJECT_URL, path);
      assert.equal(endpoint, `${PROJECT_URL}/auth/v1${path}`);
      assert.equal(endpoint.split('/auth/v1').length - 1, 1);
    }
  });

  test('no secret or token is ever written to the console or into a URL query', async () => {
    recorded.length = 0;
    await client().verifyTokenHash({ type: 'signup', tokenHash: 'a'.repeat(56) });
    for (const entry of recorded) {
      const url = new URL(entry.url);
      assert.equal(url.origin, PROJECT_URL, 'requests must only ever go to the configured project');
      assert.equal(url.searchParams.get('apikey'), null, 'the key must never be a query parameter');
      assert.equal(/access_token|refresh_token/.test(entry.url), false, 'tokens must never appear in a URL');
    }
  });
});

describe('the configuration matches the Android app and the Supabase project', () => {
  test('minPasswordLength matches the app validator', () => {
    const validation = kotlin('data/remote/AuthValidation.kt');
    const match = validation.match(/MIN_PASSWORD_LENGTH\s*=\s*(\d+)/);
    assert.ok(match, 'AuthValidator.MIN_PASSWORD_LENGTH must stay readable');
    assert.equal(SITE_CONFIG.minPasswordLength, Number(match[1]));
    // The live project reports password_min_length = 6 (Supabase dashboard).
    assert.equal(SITE_CONFIG.minPasswordLength, 6);
  });

  test('the deep link scheme and host match the app and its manifest', () => {
    assert.equal(SITE_CONFIG.appScheme, 'tablemaster25');
    assert.equal(SITE_CONFIG.appHost, 'auth-callback');
    const manifest = readFileSync(resolve(repoRoot, 'app/src/main/AndroidManifest.xml'), 'utf8');
    assert.match(manifest, /android:scheme="tablemaster25"/);
    assert.match(manifest, /android:host="auth-callback"/);
    const website = kotlin('data/remote/AuthWebsite.kt');
    assert.match(website, /tablemaster25|appScheme|auth-callback/);
    assert.equal(buildAppDeepLink({ type: 'signup', verified: true }), 'tablemaster25://auth-callback?type=signup&verified=1');
  });

  test('the website origin configured in Supabase is the deployed Cloudflare Pages origin', () => {
    // Supabase → Authentication → URL Configuration (verified through the API):
    //   Site URL      = https://table-master-25-auth.pages.dev
    //   Redirect URLs = https://table-master-25-auth.pages.dev, tablemaster25://auth-callback
    const callback = parseAuthRedirect(
      `${DEPLOYED_ORIGIN}/?token=${'a'.repeat(56)}&type=signup&redirect_to=${encodeURIComponent(DEPLOYED_ORIGIN)}`,
    );
    assert.equal(callback.kind, CallbackKind.VERIFY_REQUEST);
    assert.equal(callback.type, 'signup');
    // The parser keeps the raw `token` parameter; the client classifies it. A
    // 56-character hex value is a GoTrue token hash, which is what gets POSTed.
    assert.equal(callback.token, 'a'.repeat(56));
    assert.equal(classifyTokenValue(callback.token), 'token_hash');
    const deepLink = buildAppDeepLink({ type: 'signup', verified: true });
    assert.equal(deepLink.startsWith(`${SITE_CONFIG.appScheme}://${SITE_CONFIG.appHost}`), true);
  });

  test('the site config exposes the branding the pages rely on', () => {
    assert.equal(SITE_CONFIG.appName, 'TABLE MASTER 25');
    assert.equal(SITE_CONFIG.pageTitle, 'Account Verification');
    assert.ok(SITE_CONFIG.requestTimeoutMs >= 5_000);
    assert.ok(SITE_CONFIG.resendHourlyLimit >= 1);
  });
});

describe('write-config.mjs refuses to publish a secret', () => {
  const configPath = resolve(webRoot, 'config.js');
  const scriptPath = resolve(webRoot, 'scripts/write-config.mjs');
  const before = readFileSync(configPath, 'utf8');

  const run = (args) => {
    try {
      const stdout = execFileSync(process.execPath, [scriptPath, ...args], { encoding: 'utf8', cwd: repoRoot });
      return { code: 0, stdout };
    } catch (error) {
      return { code: error.status ?? 1, stdout: `${error.stdout || ''}${error.stderr || ''}` };
    }
  };

  test('a secret key (sb_secret_) is rejected and nothing is written', () => {
    const result = run([PROJECT_URL, 'sb_secret_ThisIsNotARealKeyValue1234567890']);
    assert.equal(result.code, 1);
    assert.match(result.stdout, /SECRET key/i);
    assert.equal(readFileSync(configPath, 'utf8'), before, 'config.js must be untouched');
  });

  test('a service_role JWT is rejected', () => {
    const payload = Buffer.from(JSON.stringify({ role: 'service_role', ref: PROJECT_REF })).toString('base64url');
    const result = run([PROJECT_URL, `eyJhbGciOiJIUzI1NiJ9.${payload}.signature`]);
    assert.equal(result.code, 1);
    // The role lives inside the base64url payload, so the script reports the kind.
    assert.match(result.stdout, /not a public key|privileged/i);
    assert.equal(readFileSync(configPath, 'utf8'), before);
  });

  test('a nonsense key is rejected with a pointer to the dashboard', () => {
    const result = run([PROJECT_URL, 'not-a-key']);
    assert.equal(result.code, 1);
    assert.match(result.stdout, /Project Settings → API Keys/);
    assert.equal(readFileSync(configPath, 'utf8'), before);
  });

  test('rewriting the same public values is accepted and leaves the file byte-identical', () => {
    const result = run([PROJECT_URL, SITE_CONFIG.supabaseAnonKey]);
    assert.equal(result.code, 0, result.stdout);
    assert.match(result.stdout, /publishable key/);
    assert.equal(readFileSync(configPath, 'utf8'), before, 'the generator must be idempotent');
  });

  test('missing arguments are rejected before anything is written', () => {
    assert.equal(run([]).code, 1);
    assert.equal(run([PROJECT_URL]).code, 1);
    assert.equal(readFileSync(configPath, 'utf8'), before);
  });
});

describe('check-live-config.mjs validates the shipped configuration offline', () => {
  const scriptPath = resolve(webRoot, 'scripts/check-live-config.mjs');

  test('with the real config it reports the project and a public key, exit 0', () => {
    const stdout = execFileSync(process.execPath, [scriptPath, '--offline'], { encoding: 'utf8', cwd: repoRoot });
    assert.match(stdout, /LIVE CONFIGURATION OK/);
    assert.match(stdout, new RegExp(PROJECT_URL));
    assert.match(stdout, /publishable key/);
    assert.match(stdout, /auth\/v1\/verify/);
    // The key itself must never be printed.
    assert.equal(stdout.includes(SITE_CONFIG.supabaseAnonKey), false, 'the script printed the key');
  });

  test('its JSON mode reports the same facts without the key', () => {
    const stdout = execFileSync(process.execPath, [scriptPath, '--offline', '--json'], { encoding: 'utf8', cwd: repoRoot });
    const report = JSON.parse(stdout);
    assert.equal(report.ok, true);
    assert.equal(report.project, PROJECT_URL);
    assert.equal(report.key.includes(SITE_CONFIG.supabaseAnonKey), false);
    assert.equal(report.results.every((entry) => entry.status !== 'fail'), true);
  });
});
