import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import path from 'node:path';

const here = path.dirname(fileURLToPath(import.meta.url));
const runner = path.join(here, 'dom-interact.mjs');

/**
 * Boots the real site inside the DOM stub, fills the reset form and submits it.
 * Returns the recorded fetch calls, the rendered page and sessionStorage, so a
 * browser-level behaviour (double submits, token lifetime, post-success refresh)
 * can be asserted instead of only being checked by hand.
 */
function interact(url, options = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(
      process.execPath,
      [
        runner,
        url,
        String(options.submissions ?? 1),
        options.password ?? 'tables25',
        options.confirm ?? 'tables25',
        String(options.status ?? 200),
        options.seed ?? '',
      ],
      { stdio: ['ignore', 'pipe', 'pipe'] },
    );
    let stdout = '';
    let stderr = '';
    child.stdout.on('data', (chunk) => {
      stdout += chunk;
    });
    child.stderr.on('data', (chunk) => {
      stderr += chunk;
    });
    child.on('error', reject);
    child.on('close', (code) => {
      if (code !== 0) {
        reject(new Error(`dom-interact exited ${code}\n${stderr || stdout}`));
        return;
      }
      resolve(JSON.parse(stdout));
    });
  });
}

const SITE = 'https://table-master-25-auth.pages.dev';
const TOKEN = 'eyJhbGciOiJIUzI1NiJ9.recovery-session-token.signature';
const VALID_RESET_LINK = `${SITE}/?flow=recovery#access_token=${TOKEN}&refresh_token=rf-1&expires_in=3600&token_type=bearer&type=recovery&sb=`;

function actionIds(result) {
  return result.dump.buttons.map((button) => button.action).filter(Boolean);
}

function submitButton(result) {
  return result.dump.buttons.find((button) => button.action === 'submit_reset');
}

describe('the reset form a player actually submits', () => {
  test('a recovery link renders only NEW PASSWORD, CONFIRM NEW PASSWORD and RESET PASSWORD', async () => {
    const result = await interact(VALID_RESET_LINK, { submissions: 0 });

    assert.equal(result.hadForm, true, 'the fields are inside a real <form>');
    assert.deepEqual(
      result.dump.inputs.map((input) => input.id),
      ['password', 'confirmPassword'],
      'exactly two fields and no email input',
    );
    assert.match(result.dump.text, /NEW PASSWORD/i);
    assert.match(result.dump.text, /CONFIRM NEW PASSWORD/i);
    assert.deepEqual(actionIds(result), ['submit_reset']);
    assert.equal(submitButton(result).label, 'RESET PASSWORD');
    assert.equal(submitButton(result).type, 'submit');
    assert.deepEqual(result.fetchCalls, [], 'opening the link makes no network call');
    assert.deepEqual(
      result.replaceStateCalls,
      [`${SITE}/?flow=recovery`],
      'tokens are wiped from the address bar while the recovery marker stays, so a refresh is still recognised',
    );
    assert.equal(
      result.storage.some(([key]) => key === 'tm25_recovery_session'),
      true,
      'the recovery session is kept until the password is changed',
    );
    assert.equal(
      result.storage.some(([, value]) => value.includes(TOKEN)),
      true,
      'sessionStorage holds the recovery token so a refresh does not lose the flow',
    );
  });

  test('a triple submit changes the password exactly once', async () => {
    const result = await interact(VALID_RESET_LINK, { submissions: 3 });

    // The harness now clicks the real button, so taps 2 and 3 hit a disabled button and cannot
    // even reach the handler - a stronger guarantee than the old in-flight flag alone.
    assert.equal(result.dispatched, 1, 'only the first tap can submit');
    assert.equal(result.clicks[0].submitted, true, 'the first tap really submitted the form');
    assert.equal(result.clicks[1].reason, 'disabled', 'the second tap is refused while submitting');
    assert.equal(result.clicks[2].reason, 'disabled', 'the third tap is refused while submitting');
    assert.equal(result.fetchCalls.length, 1, 'only one request was sent');
    assert.equal(result.fetchCalls[0].method, 'PUT');
    assert.equal(result.fetchCalls[0].url, 'https://rezwxgyjnpwvcpredsfj.supabase.co/auth/v1/user');
    assert.deepEqual(JSON.parse(result.fetchCalls[0].body), { password: 'tables25' }, 'only the password is sent');
    assert.equal(result.fetchCalls[0].headers.Authorization, `Bearer ${TOKEN}`);
    assert.equal(result.dump.buttons.find((button) => button.action === 'open_app_reset_done').label, 'RETURN TO TABLE MASTER 25');
    assert.match(result.dump.text, /PASSWORD RESET SUCCESSFUL/);
    assert.equal(
      result.storage.some(([key]) => key === 'tm25_recovery'),
      false,
      'the token is discarded only after the server confirmed the change',
    );
    const doneAt = Number(result.storage.find(([key]) => key === 'tm25_reset_completed')?.[1]);
    assert.ok(Math.abs(Date.now() - doneAt) < 60_000, 'the success timestamp is recorded, not a bare flag');
  });

  test('mismatched passwords are flagged red, block the button and never reach Supabase', async () => {
    const result = await interact(VALID_RESET_LINK, { password: 'tables25', confirm: 'different9' });

    assert.deepEqual(result.fetchCalls, [], 'no request is sent when the passwords differ');
    assert.equal(result.clicks[0].reason, 'disabled', 'the click cannot submit a disabled button');
    assert.deepEqual(result.dump.errors, ['', 'Passwords do not match.'], 'the required message, in the confirm field');

    const [password, confirm] = result.dump.inputs;
    assert.match(confirm.fieldClass, /field--invalid/, 'the confirmation field gets the red border');
    assert.equal(confirm.ariaInvalid, 'true');
    assert.doesNotMatch(password.fieldClass, /field--invalid/, 'the first field is not blamed for the mismatch');
    assert.equal(result.dump.matchText, '', 'no green confirmation while they differ');
    assert.equal(submitButton(result).disabled, true);
    assert.equal(result.dump.title, 'TABLE MASTER 25 \u2013 RESET YOUR PASSWORD', 'still on the reset page');
  });

  test('matching passwords clear the error, turn green and enable the button', async () => {
    // submissions: 0 - inspect the form as the player sees it BEFORE clicking, because a successful
    // submit replaces the page with the success view and the fields disappear with it.
    const typed = await interact(VALID_RESET_LINK, { submissions: 0, password: 'tables25', confirm: 'tables25' });

    assert.deepEqual(typed.dump.errors.filter(Boolean), [], 'no error text remains');
    assert.equal(typed.dump.matchText, 'Passwords match', 'the green confirmation is shown');
    for (const input of typed.dump.inputs) {
      assert.match(input.fieldClass, /field--valid/, `${input.id} gets the green border`);
      assert.doesNotMatch(input.fieldClass, /field--invalid/);
      assert.equal(input.ariaInvalid, 'false');
    }
    assert.equal(submitButton(typed).disabled, false, 'the button is enabled once the pair matches');
    assert.deepEqual(typed.fetchCalls, [], 'typing alone contacts nobody');

    // And clicking that enabled button really does change the password.
    const submitted = await interact(VALID_RESET_LINK, { password: 'tables25', confirm: 'tables25' });
    assert.equal(submitted.clicks[0].submitted, true, 'the button was clickable and submitted');
    assert.equal(submitted.fetchCalls.length, 1);
    assert.equal(submitted.fetchCalls[0].method, 'PUT');
    assert.match(submitted.dump.text, /PASSWORD RESET SUCCESSFUL/);
  });

  test('a password below the minimum length is refused before any request', async () => {
    const result = await interact(VALID_RESET_LINK, { password: 'abc', confirm: 'abc' });

    assert.deepEqual(result.fetchCalls, [], 'nothing is sent');
    assert.equal(result.clicks[0].reason, 'disabled');
    assert.match(result.dump.errors[0], /at least 6 characters \(currently 3\)/);
    assert.match(result.dump.inputs[0].fieldClass, /field--invalid/);
    assert.equal(result.dump.matchText, '', 'matching but too short is not shown as accepted');
    assert.equal(submitButton(result).disabled, true);
  });

  test('a refresh after success still shows the success page and never restarts the flow', async () => {
    const first = await interact(VALID_RESET_LINK);
    const flag = first.storage.find(([key]) => key === 'tm25_reset_completed')?.[1];
    assert.ok(Number(flag) > 0);

    // A browser refresh keeps sessionStorage but reruns every script, so the
    // flag is what stops the site from falling back to the plain sign-in page.
    const refreshed = await interact(`${SITE}/`, { submissions: 0, seed: `tm25_reset_completed=${flag}` });
    assert.match(refreshed.dump.text, /PASSWORD RESET SUCCESSFUL/);
    assert.deepEqual(actionIds(refreshed), ['open_app_reset_done']);
    assert.deepEqual(refreshed.fetchCalls, [], 'the success page makes no network call');
  });

  test('a server rejection is reported, the token is kept and no success is shown', async () => {
    // A long enough password, so this exercises the SERVER's refusal and not the
    // client-side length check.
    const result = await interact(VALID_RESET_LINK, { password: 'weakpassword1', confirm: 'weakpassword1', status: 422 });

    assert.equal(result.fetchCalls.length, 1);
    // Better than a dead-end error page: the form comes back with the reason
    // inline, because the reset link itself is still valid.
    assert.match(result.dump.text, /Your reset link is still valid\. Fix the password below and try again\./);
    assert.match(result.dump.text, /Password is too weak/i);
    assert.doesNotMatch(result.dump.text, /PASSWORD RESET SUCCESSFUL/i);
    assert.deepEqual(result.dump.inputs.map((input) => input.id), ['password', 'confirmPassword']);
    // The password fields are never re-filled after a failure (a password is not kept in the DOM),
    // so the button correctly waits for a fresh matching pair instead of looking clickable.
    assert.equal(submitButton(result).disabled, true, 'the button waits for a matching pair again');
    assert.match(submitButton(result).title, /must match/i);
    assert.equal(
      result.storage.some(([key]) => key === 'tm25_recovery_session'),
      true,
      'the session survives a failed attempt so the player can correct the password',
    );
    assert.equal(result.storage.some(([key]) => key === 'tm25_reset_completed'), false);
    assert.match(result.dump.text, /Choose a longer, stronger password and try again\./);
    assert.match(result.dump.text, /Minimum 6 characters\./);
    assert.deepEqual(
      actionIds(result),
      ['submit_reset'],
      'the retry is the only action, so nothing extra can restart the flow',
    );
  });

  test('a server-expired session is explained as a new-link problem, not a password problem', async () => {
    const result = await interact(VALID_RESET_LINK, { status: 403 });

    assert.equal(result.fetchCalls.length, 1, 'the update really was attempted');
    assert.match(result.dump.text, /THIS RESET LINK HAS EXPIRED/);
    assert.doesNotMatch(result.dump.text, /PASSWORD RESET SUCCESSFUL/i);
    assert.equal(
      result.storage.some(([key]) => key === 'tm25_recovery_session'),
      false,
      'a session the server has rejected is dropped, so a retry cannot reuse it',
    );
    assert.equal(result.storage.some(([key]) => key === 'tm25_reset_completed'), false);
    assert.deepEqual(actionIds(result), ['request_new_reset', 'sign_in_help']);
  });

  test('mismatched or too-short passwords never reach Supabase', async () => {
    const mismatch = await interact(VALID_RESET_LINK, { password: 'tables25', confirm: 'tables26' });
    assert.deepEqual(mismatch.fetchCalls, [], 'no request is sent for a mismatch');
    assert.match(mismatch.dump.text, /Passwords do not match/i);

    const tooShort = await interact(VALID_RESET_LINK, { password: 'abc', confirm: 'abc' });
    assert.deepEqual(tooShort.fetchCalls, []);
    assert.match(tooShort.dump.text, /at least 6 characters/i);
    assert.equal(actionIds(tooShort)[0], 'submit_reset', 'the form stays usable');
  });

  test('an expired reset link offers only a new reset email', async () => {
    const result = await interact(
      `${SITE}/?flow=recovery#error_code=otp_expired&error_description=Email+link+is+invalid+or+has+expired&sb=`,
      { submissions: 0 },
    );
    assert.match(result.dump.text, /THIS LINK HAS EXPIRED/);
    assert.deepEqual(result.dump.inputs, [], 'the error page collects no email address');
    assert.deepEqual(actionIds(result), ['request_new_reset', 'sign_in_help']);
    assert.match(result.dump.text, /open the newest email/i);
    assert.match(result.dump.text, /expire one hour after they are sent/i);
    assert.deepEqual(result.fetchCalls, [], 'no email is sent automatically');
  });

  test('the demo of that failure renders the same page in preview', async () => {
    const result = await interact(`${SITE}/?demo=reset-error`, { submissions: 0 });
    assert.match(result.dump.text, /THIS LINK HAS EXPIRED/);
    assert.deepEqual(actionIds(result), ['request_new_reset', 'sign_in_help']);
    assert.equal(result.replaceStateCalls.length, 0, 'the demo marker is not treated as a callback');
  });

  test('a recovery link whose session lives in another browser says so', async () => {
    const result = await interact(`${SITE}/?flow=recovery`, { submissions: 0 });
    assert.match(result.dump.text, /THIS TAB HAS NO ACTIVE RESET SESSION/);
    assert.match(result.dump.text, /was not changed/i);
    assert.deepEqual(actionIds(result), ['request_new_reset', 'sign_in_help']);
    assert.deepEqual(result.fetchCalls, []);
  });
});
