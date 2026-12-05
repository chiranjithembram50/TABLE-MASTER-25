/**
 * Boots `site.js` inside the DOM stub, fills the password reset form and CLICKS the real
 * RESET PASSWORD button, so the things a browser would do can be asserted automatically:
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

// Fill the fields the way a player typing would, so the live validation runs and enables the
// button exactly as it does in a browser.
const setPassword = (id, value) => {
  const input = dom.document.getElementById(id);
  if (!input) return false;
  input.typeValue(value);
  return true;
};
const filled = setPassword('password', password) && setPassword('confirmPassword', confirm);

const form = findByTag(dom.view, 'FORM');

function findSubmitButton(node) {
  if (!node) return null;
  if ((node.tagName || '').toUpperCase() === 'BUTTON' && node.getAttribute('data-action') === 'submit_reset') return node;
  for (const child of node.children || []) {
    const found = findSubmitButton(child);
    if (found) return found;
  }
  return null;
}

/**
 * THE POINT OF THIS HARNESS: click the actual RESET PASSWORD button.
 *
 * It used to call `form.dispatch('submit')`, which fires an event no browser ever fired - the
 * button sits outside the <form>, so a real click did nothing while every test passed. Clicking the
 * button reproduces the player's action, including "nothing happens" when the button is not
 * associated with a form or is disabled.
 */
const submitButton = findSubmitButton(dom.view);
const clicks = [];
if (filled && submitButton && submissions > 0) {
  // Two clicks in the same tick is exactly what a double tap produces.
  for (let index = 0; index < submissions; index += 1) clicks.push(submitButton.click());
}
const dispatched = clicks.filter((result) => result.submitted).length;
await new Promise((resolve) => setTimeout(resolve, 80));

process.stdout.write(
  JSON.stringify({
    href,
    submissions,
    dispatched,
    filled,
    hadForm: Boolean(form),
    formId: form ? form.getAttribute('id') : '',
    hadSubmitButton: Boolean(submitButton),
    buttonAssociatedWithForm: Boolean(submitButton && submitButton.associatedForm()),
    buttonDisabledBeforeClick: Boolean(submitButton && clicks.length === 0),
    clicks,
    before: { text: before.text, buttons: before.buttons, inputs: before.inputs },
    dump: dom.dump(),
    fetchCalls: dom.fetchCalls,
    storage: [...dom.storage.entries()],
    seededStorage: [...seeded.entries()],
    replaceStateCalls: dom.replaceStateCalls,
  }),
);
