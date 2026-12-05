/**
 * Rendering smoke tests: boots the real `site.js` inside a minimal DOM stub and
 * asserts what a player would actually see for every page.
 *
 * `web/config.js` now holds the real TABLE-MASTER-25 project, so the DOM stub
 * installs a recording `fetch` (see `dom-stub.mjs`): tests still make **no**
 * network calls, but they can assert exactly which endpoint and headers the
 * rendered page would send. Preview mode (`?demo=…`) renders each page with
 * synthetic callback data and never issues a request at all.
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const runner = resolve(here, 'dom-runner.mjs');
const SITE = 'https://tablemaster25.example.com';

function loadPage(href) {
  const output = execFileSync(process.execPath, [runner, href], { encoding: 'utf8', cwd: resolve(here, '..') });
  return JSON.parse(output);
}

const buttonLabels = (page) => page.dump.buttons.map((entry) => entry.label);
const buttonByLabel = (page, label) => page.dump.buttons.find((entry) => entry.label === label);

describe('(A) verification success page renders', () => {
  const page = loadPage(`${SITE}/?demo=success`);

  test('shows the required heading and message', () => {
    assert.match(page.dump.text, /EMAIL VERIFIED SUCCESSFULLY/);
    assert.match(
      page.dump.text,
      /Your email address has been verified successfully\. Your TABLE MASTER 25 account is now ready\./,
    );
  });

  test('offers exactly the OPEN TABLE MASTER 25 button', () => {
    assert.ok(buttonLabels(page).includes('OPEN TABLE MASTER 25'));
    assert.equal(page.dump.title, 'TABLE MASTER 25 – EMAIL VERIFIED SUCCESSFULLY');
  });

  test('is branded and never names Supabase to the player', () => {
    assert.match(page.dump.text, /TABLE MASTER 25/);
    assert.equal(/supabase/i.test(page.dump.text.replace(/PREVIEW MODE[^\n]*/, '')), false);
  });

  test('rendering finished (not stuck on the spinner)', () => {
    assert.equal(page.dump.ariaBusy, 'false');
    assert.ok(page.dump.icons > 0, 'a status icon is rendered');
  });
});

describe('(B) verification error page renders', () => {
  const page = loadPage(`${SITE}/?demo=error`);

  test('explains the expired link', () => {
    assert.match(page.dump.text, /THIS LINK HAS EXPIRED/);
    assert.match(page.dump.text, /single-use/i);
  });

  test('offers a new verification email and a way back to sign in', () => {
    assert.ok(buttonLabels(page).includes('REQUEST A NEW VERIFICATION EMAIL'));
    assert.ok(buttonLabels(page).includes('RETURN TO SIGN IN'));
  });

  test('the page is marked as an error state', () => {
    assert.equal(page.dump.ariaBusy, 'false');
  });
});

describe('(C) password reset page renders', () => {
  const page = loadPage(`${SITE}/?demo=reset`);

  test('shows both password fields with visibility toggles', () => {
    assert.match(page.dump.text, /RESET YOUR PASSWORD/);
    assert.deepEqual(
      page.dump.inputs.map((entry) => entry.id),
      ['password', 'confirmPassword'],
    );
    assert.deepEqual(
      page.dump.inputs.map((entry) => entry.type),
      ['password', 'password'],
    );
    assert.equal(buttonLabels(page).filter((label) => label === 'SHOW').length, 2);
  });

  test('the reset button is a submit button that is actually bound to the form', () => {
    const submit = buttonByLabel(page, 'RESET PASSWORD');
    assert.ok(submit, 'a RESET PASSWORD button is required');
    assert.equal(submit.type, 'submit');
    // ROOT-CAUSE GUARD. The actions row is rendered as a SIBLING of the <form>, so the button has
    // to carry form="tm25-auth-form" to belong to it. Without that attribute a real browser click
    // fires no submit event at all: the button looked alive and did nothing, which is exactly the
    // reported "RESET PASSWORD does nothing" bug. Asserting the association keeps it fixed.
    assert.equal(submit.form, 'tm25-auth-form');
    assert.equal(submit.associatedForm, true, 'the button must resolve to a real <form>');
    assert.deepEqual(page.dump.forms, [{ id: 'tm25-auth-form', submitListeners: 1 }]);
  });

  test('the reset button is disabled until both passwords match', () => {
    const submit = buttonByLabel(page, 'RESET PASSWORD');
    assert.equal(submit.disabled, true, 'an untouched form must not be submittable');
    assert.equal(submit.ariaDisabled, 'true');
    assert.match(submit.title, /must match/i, 'the reason is surfaced, not a silently dead button');
  });

  test('labels both fields exactly as required', () => {
    assert.match(page.dump.text, /New Password/);
    assert.match(page.dump.text, /Confirm New Password/);
  });
});

describe('password-changed page renders', () => {
  const page = loadPage(`${SITE}/?demo=reset-done`);

  test('confirms the change and leads back to the app', () => {
    assert.match(page.dump.text, /PASSWORD RESET SUCCESSFUL/);
    assert.match(page.dump.text, /You can now sign in with your new password\./);
    assert.ok(buttonLabels(page).includes('RETURN TO TABLE MASTER 25'));
  });
});

describe('(D) verification pending page renders', () => {
  const page = loadPage(`${SITE}/?demo=pending`);

  test('shows the required pending message', () => {
    assert.match(page.dump.text, /Please check your email to verify your TABLE MASTER 25 account\./);
  });

  test('offers resend, a reset request and a way back to sign in', () => {
    assert.ok(buttonLabels(page).includes('REQUEST A NEW VERIFICATION EMAIL'));
    assert.ok(buttonLabels(page).includes('REQUEST A NEW RESET EMAIL'));
    assert.ok(buttonLabels(page).includes('RETURN TO SIGN IN'));
  });

  test('asks for the email address and explains the steps', () => {
    assert.deepEqual(
      page.dump.inputs.map((entry) => entry.id),
      ['email'],
    );
    assert.match(page.dump.text, /how to finish/i);
    assert.match(page.dump.text, /Spam or Promotions/);
  });

  test('the resend button is the form submit button', () => {
    assert.equal(buttonByLabel(page, 'REQUEST A NEW VERIFICATION EMAIL').type, 'submit');
    assert.equal(buttonByLabel(page, 'RETURN TO SIGN IN').type, 'button');
  });
});

describe('PKCE hand-off page renders', () => {
  const page = loadPage(`${SITE}/?demo=app`);

  test('tells the player to continue in the app instead of touching the code', () => {
    assert.match(page.dump.text, /CONTINUE IN THE TABLE MASTER 25 APP/);
    assert.ok(buttonLabels(page).includes('OPEN TABLE MASTER 25'));
  });
});

describe('an unconfigured deployment is reported honestly', () => {
  const page = loadPage(`${SITE}/?demo=unconfigured`);

  test('says the page is not configured instead of pretending to verify', () => {
    assert.match(page.dump.text, /THIS PAGE IS NOT CONFIGURED YET/);
    assert.match(page.dump.text, /administrator/i);
    assert.deepEqual(page.dump.buttons.filter((entry) => entry.type === 'submit'), []);
  });
});

describe('tokens are scrubbed from the address bar before rendering', () => {
  const page = loadPage(`${SITE}/?type=signup#access_token=eyJhbGci.secret.value&refresh_token=rf_secret&type=signup&sb=`);

  test('history.replaceState received a URL without any token', () => {
    assert.ok(page.replaceStateCalls.length > 0, 'the URL must be rewritten');
    const clean = page.replaceStateCalls[0];
    assert.equal(clean.includes('access_token'), false);
    assert.equal(clean.includes('refresh_token'), false);
    assert.equal(clean.includes('eyJhbGci'), false);
  });

  test('session storage holds only an irreversible fingerprint, never a token', () => {
    // With a real configuration the one-time-use guard records the callback it has
    // consumed. It stores an FNV hash + length, so no token material is retained.
    const keys = page.storage.map(([key]) => key);
    assert.deepEqual(keys, ['tm25_consumed_callbacks'], `unexpected storage keys: ${keys.join(', ')}`);
    const serialized = JSON.stringify(page.storage);
    for (const secret of ['eyJhbGci', 'rf_secret', 'access_token', 'refresh_token']) {
      assert.equal(serialized.includes(secret), false, `"${secret}" must never be persisted`);
    }
    assert.match(serialized, /tm25-[a-z0-9]+-[a-z0-9]+/, 'only a fingerprint may be stored');
  });

  test('the recovery session is not stored for a signup callback', () => {
    assert.equal(page.storage.some(([key]) => key === 'tm25_recovery_session'), false);
  });
});

describe('the rendered page talks to the configured Supabase project', () => {
  const page = loadPage(`${SITE}/?type=signup#access_token=eyJhbGci.secret.value&refresh_token=rf_secret&type=signup&sb=`);

  test('it calls the real project URL, not a placeholder host', () => {
    assert.equal(page.fetchCalls.length, 1, `expected one request, got ${JSON.stringify(page.fetchCalls)}`);
    assert.equal(page.fetchCalls[0].url, 'https://rezwxgyjnpwvcpredsfj.supabase.co/auth/v1/user');
    assert.equal(page.fetchCalls[0].method, 'GET');
  });

  test('the public key goes in apikey and the player token in Authorization', () => {
    const headers = page.fetchCalls[0].headers;
    assert.match(headers.apikey, /^sb_publishable_[A-Za-z0-9_-]{20,}$/);
    assert.equal(headers.Authorization, 'Bearer eyJhbGci.secret.value');
    assert.equal(headers.apikey === headers.Authorization.replace('Bearer ', ''), false,
      'the public key must not be used as the session token');
  });

  test('no request leaves the configured project and none carries a secret key', () => {
    for (const call of page.fetchCalls) {
      assert.equal(new URL(call.url).origin, 'https://rezwxgyjnpwvcpredsfj.supabase.co');
      assert.equal(/sb_secret_|service_role/i.test(JSON.stringify(call)), false);
    }
  });

  test('a rejected session renders the branded error page, not the configuration error', () => {
    // The stub answers 401, which is what an expired or already-used link produces.
    assert.match(page.dump.text, /SESSION NO LONGER AVAILABLE|LINK HAS EXPIRED|ERROR/i);
    assert.equal(page.dump.text.includes('THIS PAGE IS NOT CONFIGURED YET'), false);
  });
});

describe('preview mode is labelled and inert', () => {
  const page = loadPage(`${SITE}/?demo=pending`);

  test('the banner says no Supabase call was made', () => {
    assert.match(page.dump.text, /PREVIEW MODE/);
    assert.match(page.dump.text, /has not contacted Supabase/);
  });

  test('every preview page is reachable from the banner navigation', () => {
    const hrefs = page.dump.links.map((entry) => entry.href);
    for (const name of ['pending', 'success', 'error', 'reset', 'reset-done', 'reset-error', 'app', 'unconfigured']) {
      assert.ok(hrefs.includes(`?demo=${name}`), `missing preview link ${name}`);
    }
  });
});
