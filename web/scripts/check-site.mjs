#!/usr/bin/env node
/**
 * Static security & consistency gate for the TABLE MASTER 25 account
 * verification website. Run with:  node web/scripts/check-site.mjs
 * Exits non-zero on any violation so CI fails the build.
 */

import { readFileSync, readdirSync, statSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { publicKeyKind, validateConfig } from '../assets/js/auth-core.js';

const here = dirname(fileURLToPath(import.meta.url));
const webRoot = resolve(here, '..');
const repoRoot = resolve(webRoot, '..');

const failures = [];
const checks = [];

function check(name, fn) {
  try {
    fn();
    checks.push(name);
  } catch (error) {
    failures.push(`${name}: ${error.message}`);
  }
}

function assert(condition, message) {
  if (!condition) throw new Error(message);
}

function walk(dir, out = []) {
  for (const entry of readdirSync(dir)) {
    if (entry === 'node_modules' || entry.startsWith('.')) continue;
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) walk(full, out);
    else out.push(full);
  }
  return out;
}

const files = walk(webRoot).map((file) => ({ file, rel: relative(repoRoot, file), text: readFileSync(file, 'utf8') }));
const byName = (suffix) => files.find((entry) => entry.rel.endsWith(suffix));

/**
 * Files that are actually published to players. Build scripts, unit tests and
 * documentation are not deployed, so they are scanned by their own checks only.
 */
const shipped = files.filter(
  (entry) => !entry.rel.includes('/scripts/') && !entry.rel.includes('/tests/') && !entry.rel.endsWith('.md'),
);

/**
 * Executable content only: comment lines are dropped so that documentation which
 * warns about secrets ("never place a privileged key here") is not itself
 * reported as a leaked secret.
 */
function codeOnly(text) {
  let inBlock = false;
  return text
    .split('\n')
    .filter((line) => {
      const trimmed = line.trim();
      if (inBlock) {
        if (trimmed.includes('*/') || trimmed.includes('-->')) inBlock = false;
        return false;
      }
      if (trimmed.startsWith('/*') || trimmed.startsWith('<!--')) {
        if (!trimmed.includes('*/') && !trimmed.includes('-->')) inBlock = true;
        return false;
      }
      return !trimmed.startsWith('*') && !trimmed.startsWith('//') && !trimmed.startsWith('#');
    })
    .join('\n');
}

/* 1. No privileged credentials anywhere in the shipped website. */
check('no secret credentials in the published website', () => {
  const patterns = [
    /service[_-]?role/i,
    /sb_secret_[A-Za-z0-9_-]{20,}/i,
    /smtp[_-]?pass/i,
    /client[_-]?secret/i,
    /api[_-]?secret/i,
    /BEGIN (RSA |EC )?PRIVATE KEY/,
    /sk-[A-Za-z0-9]{20,}/,
  ];
  for (const entry of shipped) {
    const code = codeOnly(entry.text);
    for (const pattern of patterns) {
      assert(!pattern.test(code), `${entry.rel} matches forbidden pattern ${pattern} in executable code`);
    }
  }
});

/* 2. No real-looking JWT baked into the site (only the documented placeholder). */
check('no hard-coded JWT tokens', () => {
  for (const entry of shipped) {
    const matches = codeOnly(entry.text).match(/eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{5,}/g) || [];
    assert(matches.length === 0, `${entry.rel} contains ${matches.length} JWT-looking string(s)`);
  }
});

/* 3. The shipped configuration is either (a) both documented placeholders, which
      makes the site honestly report "not configured", or (b) a real project URL
      plus a PUBLIC key. A secret/service_role key must never be committed, and a
      half-configured file (URL without key) is rejected too. */
check('config.js is configured with public values only', () => {
  const config = byName('web/config.js');
  assert(config, 'web/config.js is missing');
  const valueOf = (field) => {
    const match = config.text.match(new RegExp(`${field}:\\s*'([^']*)'`));
    return match ? match[1] : null;
  };
  const url = valueOf('supabaseUrl');
  const key = valueOf('supabaseAnonKey');
  assert(url !== null, 'config.js must define supabaseUrl');
  assert(key !== null, 'config.js must define supabaseAnonKey');

  const placeholderUrl = url === 'REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL';
  const placeholderKey = key === 'REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY';
  assert(
    placeholderUrl === placeholderKey,
    'config.js must hold BOTH real values or BOTH placeholders — a half-configured site fails at runtime',
  );
  if (placeholderUrl) return; // unconfigured fork: the site shows the "not configured" page

  assert(
    /^https:\/\/[a-z0-9]{20}\.supabase\.co$/.test(url),
    `supabaseUrl must be https://<20-character project ref>.supabase.co — got "${url}"`,
  );

  const kind = publicKeyKind(key);
  assert(
    kind === 'publishable' || kind === 'legacy-anon',
    `supabaseAnonKey must be a PUBLIC key ("sb_publishable_..." or an anon-role JWT) — this one is "${kind}"`,
  );
  assert(!/sb_secret_[A-Za-z0-9_-]{20,}/i.test(key), 'a secret key must never be committed to a public website');

  const validated = validateConfig({ supabaseUrl: url, supabaseAnonKey: key });
  assert(validated.ok, `the shipped config must pass the website's own validateConfig(): ${validated.problem}`);
  assert(
    validated.normalized === url,
    `validateConfig() normalizes "${url}" to "${validated.normalized}" — the site would call the wrong host`,
  );

  // A legacy anon JWT carries the project ref it belongs to: it must match the URL,
  // otherwise the site would send one project's key to another project.
  if (kind === 'legacy-anon') {
    const ref = url.replace(/^https:\/\//, '').replace(/\.supabase\.co$/, '');
    const payload = key.split('.')[1] || '';
    const decoded = JSON.parse(Buffer.from(payload.replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString('utf8'));
    assert(decoded.ref === ref, `that anon key belongs to project "${decoded.ref}", not "${ref}"`);
    assert(decoded.role === 'anon', `that JWT has role "${decoded.role}" — only "anon" may be published`);
  }
});

/* 3b. The public key in config.js is the one the site actually sends, and the
      request headers never carry anything but that public key. */
check('the website only ever sends the configured public key', () => {
  const auth = byName('web/assets/js/supabase-auth.js');
  const site = byName('web/assets/js/site.js');
  assert(auth && site, 'supabase-auth.js and site.js must exist');
  assert(/apikey:\s*anonKey/.test(auth.text), 'the client must send the public key in the apikey header');
  assert(
    /Authorization:\s*`Bearer \$\{accessToken \|\| anonKey\}`/.test(auth.text),
    'Authorization must carry the player session token when there is one, else the public key',
  );
  assert(
    /SITE_CONFIG\.supabaseAnonKey/.test(site.text),
    'site.js must read the key from config.js rather than hard-coding one',
  );
  assert(!/['"`]sb_secret_/.test(site.text + auth.text), 'no secret key literal may appear in shipped code');
});

/* 4. Email templates use only variables Supabase Auth actually provides. */
check('email templates use only supported Supabase variables', () => {
  const supported = new Set([
    'ConfirmationURL',
    'Data',
    'Email',
    'NewEmail',
    'RedirectTo',
    'SendingTo',
    'SiteURL',
    'Token',
    'TokenHash',
  ]);
  const templates = files.filter((entry) => entry.rel.includes('email-templates') && entry.rel.endsWith('.html'));
  assert(templates.length >= 3, `expected at least 3 email templates, found ${templates.length}`);
  for (const entry of templates) {
    // Documentation comments may name any variable; only what actually renders matters.
    const rendered = entry.text.replace(/<!--[\s\S]*?-->/g, '');
    const used = new Set();
    for (const match of rendered.matchAll(/{{\s*\.([A-Za-z0-9_]+)\s*}}/g)) used.add(match[1]);
    assert(used.size > 0, `${entry.rel} uses no Supabase variables at all`);
    for (const name of used) {
      assert(supported.has(name), `${entry.rel} uses unsupported variable {{ .${name} }}`);
    }
    assert(used.has('ConfirmationURL'), `${entry.rel} must use {{ .ConfirmationURL }} for its button`);
    // SiteURL is the Supabase external URL: it must never appear in player-visible text.
    assert(!used.has('SiteURL'), `${entry.rel} exposes {{ .SiteURL }} (the Supabase project URL) to players`);
    assert(!/supabase\.co/i.test(rendered), `${entry.rel} mentions supabase.co in visible HTML`);
  }
});

/* 5. index.html uses relative asset paths so the site works on any host/path. */
check('index.html uses relative asset paths that exist', () => {
  const index = byName('web/index.html');
  assert(index, 'web/index.html is missing');
  const references = [
    ...index.text.matchAll(/(?:href|src)="([^"]+)"/g),
  ]
    .map((match) => match[1])
    .filter((value) => !value.startsWith('http') && !value.startsWith('mailto:') && !value.startsWith('#'));
  assert(references.length >= 3, 'expected the page to reference the stylesheet, logo and module script');
  for (const ref of references) {
    assert(!ref.startsWith('/'), `absolute path "${ref}" breaks hosting under a sub-path (e.g. GitHub Pages projects)`);
    const target = resolve(webRoot, ref);
    assert(statSync(target).isFile(), `referenced asset is missing: ${ref}`);
  }
  assert(/type="module"/.test(index.text), 'the controller must be loaded as an ES module');
  assert(/<noscript>/.test(index.text), 'a no-JavaScript fallback is required');
});

/* 6. No logging at all in shipped JS, and no dynamic HTML injection. */
check('shipped JavaScript never logs and never injects dynamic HTML', () => {
  const scripts = shipped.filter((entry) => entry.rel.endsWith('.js'));
  assert(scripts.length >= 3, `expected the website modules, found ${scripts.length}`);
  assert(scripts.length >= 3, 'expected the website modules to be present');
  for (const entry of scripts) {
    assert(!/console\.(log|info|warn|error|debug)/.test(entry.text), `${entry.rel} logs to the console`);
    for (const match of entry.text.matchAll(/html:\s*([^,}\n]+)/g)) {
      assert(!match[1].includes('${'), `${entry.rel} passes a dynamic string to innerHTML`);
    }
    assert(!/document\.write/.test(entry.text), `${entry.rel} uses document.write`);
    assert(!/eval\(/.test(entry.text), `${entry.rel} uses eval`);
  }
});

/* 7. The deep link back into the app must never carry a token. */
check('app deep links carry no tokens', () => {
  const core = byName('web/assets/js/auth-core.js');
  const site = byName('web/assets/js/site.js');
  assert(core && site, 'auth-core.js and site.js must exist');
  const fn = core.text.slice(core.text.indexOf('export function buildAppDeepLink'));
  const body = fn.slice(0, fn.indexOf('\n}\n') + 3);
  assert(!/access_token|refresh_token|token_hash|code_verifier/.test(body), 'buildAppDeepLink must not embed tokens');
});

/* 8. Sensitive URL parameters are scrubbed before anything else runs. */
check('sensitive parameters are scrubbed', () => {
  const core = byName('web/assets/js/auth-core.js');
  const site = byName('web/assets/js/site.js');
  for (const param of ['access_token', 'refresh_token', 'token_hash', 'code_verifier']) {
    assert(core.text.includes(`'${param}'`), `scrub list is missing ${param}`);
  }
  assert(/history\.replaceState/.test(site.text), 'site.js must scrub the address bar with history.replaceState');
});

if (failures.length) {
  console.error('WEBSITE CHECKS FAILED');
  for (const failure of failures) console.error(`  ✗ ${failure}`);
  process.exit(1);
}

console.log(`WEBSITE CHECKS PASSED (${checks.length} checks, ${files.length} files scanned)`);
for (const name of checks) console.log(`  ✓ ${name}`);
