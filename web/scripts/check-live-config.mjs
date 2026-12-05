#!/usr/bin/env node
/**
 * Verifies the PUBLIC website configuration against the live Supabase project.
 *
 *   node web/scripts/check-live-config.mjs [--offline] [--json]
 *
 * What it does, in order:
 *   1. Local validation — the shipped `web/config.js` is well formed, holds a
 *      real project URL and a PUBLIC key, and passes the website's own
 *      `validateConfig()` (this is the check that catches the reported
 *      "THIS PAGE IS NOT CONFIGURED YET" bug). Always runs, needs no network.
 *   2. Live read-only probes — three requests that cannot change anything:
 *        GET  /auth/v1/health    project reachable (no key required)
 *        GET  /auth/v1/settings  the configured public key is ACCEPTED
 *        POST /auth/v1/verify    with an obviously invalid token hash: GoTrue must
 *                                refuse it. It answers HTTP 403 + error_code
 *                                "otp_expired" (verify.go NewForbiddenError), which
 *                                is the same reply a player gets for an expired or
 *                                already-used link. Only a 401 means the key itself
 *                                was rejected.
 *      No user is created, no email is sent, no password is touched.
 *
 * Exit codes:
 *   0  configuration is valid and (unless --offline) the live project accepted it
 *   1  definitive failure — invalid/placeholder config, or the project rejected
 *      the key (401/403), or an endpoint behaved unexpectedly
 *   2  the project could not be reached from here (network/DNS/proxy). The local
 *      validation still passed; CI reports this as a warning, not a failure.
 *
 * SECURITY: this script never prints the key, never reads or sends a secret key,
 * and refuses to run if the configured key is not public.
 */

import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { authEndpoint, publicKeyKind, validateConfig } from '../assets/js/auth-core.js';
import SITE_CONFIG from '../config.js';

const here = dirname(fileURLToPath(import.meta.url));
const webRoot = resolve(here, '..');

const argv = process.argv.slice(2);
const OFFLINE = argv.includes('--offline');
const AS_JSON = argv.includes('--json');
const TIMEOUT_MS = 15_000;

/** Deliberately invalid: 56 hex characters that cannot match a real token hash. */
const BOGUS_TOKEN_HASH = '0'.repeat(56);

const results = [];
let exitCode = 0;

function record(name, status, detail) {
  results.push({ name, status, detail });
  if (status === 'fail') exitCode = 1;
  else if (status === 'unreachable' && exitCode === 0) exitCode = 2;
}

/** Short, key-free excerpt of a response body, for diagnosing unexpected statuses. */
function excerpt(payload) {
  if (!payload) return '(empty body)';
  const text = typeof payload === 'string' ? payload : JSON.stringify(payload);
  return text.length > 160 ? `${text.slice(0, 160)}…` : text;
}

/** Describes a key without revealing it. */
function describeKey(key) {
  return `${publicKeyKind(key)} key, ${String(key || '').length} characters`;
}

async function probe(name, url, { method = 'GET', headers = {}, body, expect } = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
  try {
    const response = await fetch(url, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: controller.signal,
    });
    const text = await response.text();
    let payload = null;
    try {
      payload = text ? JSON.parse(text) : null;
    } catch {
      payload = null;
    }
    const verdict = expect(response.status, payload);
    record(name, verdict.status, verdict.detail);
    return { status: response.status, payload };
  } catch (error) {
    const reason = error && error.name === 'AbortError' ? `timed out after ${TIMEOUT_MS}ms` : String(error?.message || error);
    record(name, 'unreachable', `could not reach the project: ${reason}`);
    return { status: 0, payload: null };
  } finally {
    clearTimeout(timer);
  }
}

/* ------------------------------------------------------------------ *
 * 1. Local validation — no network needed
 * ------------------------------------------------------------------ */

const url = String(SITE_CONFIG.supabaseUrl || '');
const key = String(SITE_CONFIG.supabaseAnonKey || '');
const validated = validateConfig({ supabaseUrl: url, supabaseAnonKey: key });
const kind = publicKeyKind(key);

if (!validated.ok) {
  record(
    'local configuration',
    'fail',
    `web/config.js is not usable by the website: ${validated.problem} ` +
      '(fix it with: node web/scripts/write-config.mjs "<project url>" "<public key>")',
  );
} else if (kind !== 'publishable' && kind !== 'legacy-anon') {
  record('local configuration', 'fail', `the configured key is "${kind}" — only a public key may be shipped`);
} else {
  record(
    'local configuration',
    'pass',
    `project ${validated.normalized}, ${describeKey(key)}, minPasswordLength ${SITE_CONFIG.minPasswordLength}, ` +
      `deep link ${SITE_CONFIG.appScheme}://${SITE_CONFIG.appHost}`,
  );
}

// The endpoints the website will call must be built from that URL.
if (validated.ok) {
  const endpoints = ['/verify', '/user', '/recover', '/resend'].map((path) => authEndpoint(validated.normalized, path));
  const allSingle = endpoints.every((value) => value.split('/auth/v1').length - 1 === 1 && value.startsWith('https://'));
  record(
    'endpoint construction',
    allSingle ? 'pass' : 'fail',
    allSingle ? endpoints.join(', ') : `a malformed endpoint was produced: ${endpoints.join(', ')}`,
  );
}

/* ------------------------------------------------------------------ *
 * 2. Live read-only probes
 * ------------------------------------------------------------------ */

/** The exact headers the website sends: the public key in apikey and Authorization. */
const keyHeaders = { apikey: key, Authorization: `Bearer ${key}` };

async function runLiveChecks() {
  // Hosted Supabase answers 401 on /auth/v1/* when the apikey header is absent,
  // so the health probe sends the same public headers the website sends.
  const health = await probe('live: GET /auth/v1/health', authEndpoint(validated.normalized, '/health'), {
    headers: keyHeaders,
    expect: (status, payload) => {
      if (status === 200) {
        const version = payload?.version ? `, GoTrue ${payload.version}` : '';
        return { status: 'pass', detail: `the Supabase project is reachable and healthy${version}` };
      }
      if (status === 401 || status === 403) {
        return { status: 'fail', detail: `the project rejected the configured public key (HTTP ${status})` };
      }
      return { status: 'fail', detail: `unexpected health status ${status}: ${excerpt(payload)}` };
    },
  });
  if (health.status === 0) return; // unreachable: already recorded

  const settings = await probe('live: GET /auth/v1/settings', authEndpoint(validated.normalized, '/settings'), {
    headers: keyHeaders,
    expect: (status) => {
      if (status === 401 || status === 403) {
        return {
          status: 'fail',
          detail: `the project REJECTED the configured public key (HTTP ${status}) — replace it in web/config.js`,
        };
      }
      if (status !== 200) return { status: 'fail', detail: `unexpected settings status ${status}` };
      return { status: 'pass', detail: 'the configured public key is accepted by the project' };
    },
  });

  if (settings.payload && settings.status === 200) {
    const external = settings.payload.external || {};
    const enabledProviders = Object.keys(external).filter((provider) => external[provider] === true);
    record(
      'live: auth settings',
      settings.payload.disable_signup === true ? 'fail' : 'pass',
      `signup ${settings.payload.disable_signup ? 'DISABLED' : 'enabled'}; ` +
        `email provider ${external.email ? 'enabled' : 'DISABLED'}; ` +
        `providers on: ${enabledProviders.length ? enabledProviders.join(', ') : '(email only)'}; ` +
        `autoconfirm ${settings.payload.autoconfirm || settings.payload.mailer_autoconfirm ? 'ON (no email sent!)' : 'off (confirmation email required)'}`,
    );
  }

  // A bogus token hash must be refused — this proves the verify endpoint the
  // website posts to is live and answering, without creating anything.
  await probe('live: POST /auth/v1/verify (invalid token, must be refused)', authEndpoint(validated.normalized, '/verify'), {
    method: 'POST',
    headers: { ...keyHeaders, 'Content-Type': 'application/json' },
    body: { type: 'signup', token_hash: BOGUS_TOKEN_HASH },
    expect: (status, payload) => {
      // 401 = the gateway rejected our key. 403/400/404 = GoTrue refused the token,
      // which is the correct answer: verify.go returns
      // NewForbiddenError(ErrorCodeOTPExpired, "Email link is invalid or has expired").
      if (status === 401) {
        return { status: 'fail', detail: `the public key was rejected by /verify (HTTP 401)` };
      }
      if (status === 403 || status === 400 || status === 404 || status === 422) {
        const code = payload?.error_code || payload?.code || payload?.msg || 'rejected';
        return {
          status: 'pass',
          detail: `correctly refused an invalid token (HTTP ${status}, ${code}) — this is the same ` +
            'answer a player gets for an expired or already-used link',
        };
      }
      if (status >= 200 && status < 300) {
        return { status: 'fail', detail: 'an invalid token hash was ACCEPTED — the project is misconfigured' };
      }
      return { status: 'fail', detail: `unexpected status ${status}: ${excerpt(payload)}` };
    },
  });
}

if (OFFLINE) {
  record('live probes', 'skipped', '--offline was given: only local validation ran');
} else if (!validated.ok) {
  record('live probes', 'skipped', 'skipped because the local configuration is invalid');
} else {
  await runLiveChecks();
}

/* ------------------------------------------------------------------ *
 * Report
 * ------------------------------------------------------------------ */

if (AS_JSON) {
  console.log(JSON.stringify({ ok: exitCode === 0, exitCode, project: validated.normalized || url, key: describeKey(key), results }, null, 2));
} else {
  const title = exitCode === 0 ? 'LIVE CONFIGURATION OK' : exitCode === 2 ? 'LIVE CONFIGURATION UNREACHABLE (local config valid)' : 'LIVE CONFIGURATION FAILED';
  console.log(`${title} — ${webRoot}`);
  for (const entry of results) {
    const mark = entry.status === 'pass' ? '✓' : entry.status === 'fail' ? '✗' : entry.status === 'skipped' ? '·' : '!';
    console.log(`  ${mark} ${entry.name}: ${entry.detail}`);
  }
  if (exitCode === 2) {
    console.log('  (the project could not be reached from this machine; run this in CI or on a network with access)');
  }
}

process.exit(exitCode);
