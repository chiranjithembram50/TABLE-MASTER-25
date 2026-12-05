/**
 * Boots `site.js` inside the DOM stub, fills the password reset form and
 * submits it, so the things a browser would do can be asserted automatically:
 * the double-submit guard, the single real `PUT /auth/v1/user`, what is written
 * to sessionStorage, and which page the player ends up on.
 *
 * No network access happens: `installDom` supplies a scripted `fetch`.
 *
 *   node web/tests/dom-interact.mjs "<url>" [submits] [password] [confirm] [status] [seed]
 *
 * `seed` is `key=value[,key=value]` written to sessionStorage BEFORE site.js
 * boots, which is how a refresh is simulated: the storage of a real browser
 * survives, the script does not.
 */

import { installDom } from './dom-stub.mjs';

const href = process.argv[2] || 'https://tablemaster25.example.com/';
const submissions = Number(process.argv[3] ?? 1);
const password = process.argv[4] ?? 'tables25';
const confirm = process.argv[5] ?? 'tables25';
const status = Number(process.argv[6] ?? 200);
const seed = String(process.argv[7] ?? '');

const seeded = new Map(
  seed
    .split(',')
    .filter(Boolean)
    .map((pair) => {
      const at = pair.indexOf('=');
      return at === -1 ? [pair, '1'] : [pair.slice(0, at), pair.slice(at + 1)];
    }),
);

const dom = installDom(href, {
  initialStorage: seeded,
  respond: () =>
    status >= 200 && status < 300
      ? { status, body: { user: { email: 'player@example.com' } } }
      : {
          status,
          body: {
            error_code: status === 422 ? 'weak_password' : 'session_expired',
            message:
              status === 422
                ? 'Password should be at least 6 characters.'
                : 'stubbed response: tests make no network calls',
          },
        },
});

await import('../assets/js/site.js');
await new Promise((resolve) => setTimeout(resolve, 20));

function findByTag(node, tag) {
  if (!node) return null;
  if ((node.tagName || '').toUpperCase() === tag) return node;
  for (const child of node.children || []) {
    const found = findByTag(child, tag);
    if (found) return found;
  }
  return null;
}

const before = dom.dump();

const setPassword = (id, value) => {
  const input = dom.document.getElementById(id);
  if (!input) return false;
  input.value = value;
  return true;
};
const filled = setPassword('password', password) && setPassword('confirmPassword', confirm);

const form = findByTag(dom.view, 'FORM');
let dispatched = 0;
if (form && filled && submissions > 0) {
  // Two dispatches in the same tick is exactly what a double tap produces.
  for (let index = 0; index < submissions; index += 1) dispatched += form.dispatch('submit');
}
await new Promise((resolve) => setTimeout(resolve, 80));

process.stdout.write(
  JSON.stringify({
    href,
    submissions,
    dispatched,
    filled,
    hadForm: Boolean(form),
    before: { text: before.text, buttons: before.buttons, inputs: before.inputs },
    dump: dom.dump(),
    fetchCalls: dom.fetchCalls,
    storage: [...dom.storage.entries()],
    seededStorage: [...seeded.entries()],
    replaceStateCalls: dom.replaceStateCalls,
  }),
);
