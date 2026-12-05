#!/usr/bin/env node
/**
 * Generates the public site configuration for a deployment.
 *
 *   node web/scripts/write-config.mjs "$SUPABASE_URL" "$SUPABASE_ANON_KEY" [siteUrlOverride]
 *
 * Only PUBLIC values are written: the Supabase project URL and the anon (public)
 * key. Never pass a service_role key, an SMTP password or an OAuth client secret
 * to this script — this website is static and everything in it is public.
 *
 * The script refuses to write a value that looks like a secret key.
 */

import { readFileSync, writeFileSync } from 'node:fs';

import { publicKeyKind } from '../assets/js/auth-core.js';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const configFile = resolve(here, '..', 'config.js');

const [supabaseUrl = '', supabaseAnonKey = '', minPasswordLength = ''] = process.argv.slice(2);

function fail(message) {
  console.error(`write-config: ${message}`);
  process.exit(1);
}

if (!supabaseUrl.trim() || !supabaseAnonKey.trim()) {
  fail('usage: node web/scripts/write-config.mjs "<supabase project url>" "<supabase anon public key>" [minPasswordLength]');
}

const key = supabaseAnonKey.trim();
if (/service_role|service-role/i.test(key) || /^sb_secret_/i.test(key)) {
  fail('that is a SECRET key (service_role / sb_secret_). A secret key must never be placed in a public website.');
}
const kind = publicKeyKind(key);
if (kind !== 'publishable' && kind !== 'legacy-anon') {
  fail(
    `that value is not a public key (detected: "${kind}"). Copy the "publishable" key ` +
      '(sb_publishable_...) or the legacy anon JWT from Supabase Dashboard → Project Settings → API Keys.',
  );
}

const original = readFileSync(configFile, 'utf8');
let updated = original
  .replace(/supabaseUrl:\s*'[^']*'/, `supabaseUrl: '${supabaseUrl.trim()}'`)
  .replace(/supabaseAnonKey:\s*'[^']*'/, `supabaseAnonKey: '${key}'`);

if (minPasswordLength.trim() && /^\d+$/.test(minPasswordLength.trim())) {
  updated = updated.replace(/minPasswordLength:\s*\d+/, `minPasswordLength: ${Number(minPasswordLength.trim())}`);
}

const hasExpectedFields =
  /supabaseUrl:\s*'[^']*'/.test(original) && /supabaseAnonKey:\s*'[^']*'/.test(original);
if (!hasExpectedFields) {
  fail('config.js does not contain the expected supabaseUrl / supabaseAnonKey fields.');
}

if (updated === original) {
  console.log('write-config: config.js already holds exactly these values — nothing to change.');
} else {
  writeFileSync(configFile, updated, 'utf8');
}
console.log(
  `write-config: project URL ${supabaseUrl.trim()} with a public ${publicKeyKind(key)} key ` +
    `(${key.length} chars) is now in web/config.js`,
);
