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

if (/service_role|service-role/i.test(supabaseAnonKey)) {
  fail('that value looks like a service_role key. A secret key must never be placed in a public website.');
}
if (!supabaseAnonKey.trim().startsWith('eyJ')) {
  fail('the anon public key should be a JWT starting with "eyJ". Check Supabase Dashboard → Project Settings → API.');
}

const original = readFileSync(configFile, 'utf8');
let updated = original
  .replace(/supabaseUrl:\s*'[^']*'/, `supabaseUrl: '${supabaseUrl.trim()}'`)
  .replace(/supabaseAnonKey:\s*'[^']*'/, `supabaseAnonKey: '${supabaseAnonKey.trim()}'`);

if (minPasswordLength.trim() && /^\d+$/.test(minPasswordLength.trim())) {
  updated = updated.replace(/minPasswordLength:\s*\d+/, `minPasswordLength: ${Number(minPasswordLength.trim())}`);
}

if (updated === original) {
  fail('config.js does not contain the expected supabaseUrl / supabaseAnonKey fields.');
}

writeFileSync(configFile, updated, 'utf8');
console.log(`write-config: wrote project URL ${supabaseUrl.trim()} and anon key (${supabaseAnonKey.trim().length} chars) to web/config.js`);
