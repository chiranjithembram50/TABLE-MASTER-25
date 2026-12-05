/**
 * Unit tests for the page-planning layer of the TABLE MASTER 25 account
 * verification website: the exact page, heading, copy and actions a player sees
 * for every real Supabase Auth callback.
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';

import { parseAuthRedirect } from '../assets/js/auth-core.js';
import {
  ActionId,
  Page,
  REQUIRED_COPY,
  linkFlowContext,
  planAfterPasswordUpdate,
  planAfterTokenVerification,
  planAuthFlow,
  planPendingAfterRequest,
  planRecoverySessionLost,
  rateLimitReason,
} from '../assets/js/auth-flow.js';

const SITE = 'https://tablemaster25.example.com';
const plan = (url, options = {}) => planAuthFlow({ callback: parseAuthRedirect(url), configOk: true, ...options });
const actionIds = (view) => view.actions.map((entry) => entry.id);

describe('(A) verification success page', () => {
  test('a verified signup session leads to the required success copy', () => {
    const view = plan(`${SITE}/#access_token=eyJhbGci.sig.sig&type=signup&sb=`);
    assert.equal(view.page, Page.WORKING, 'the session is validated with Supabase before success is claimed');
    assert.ok(view.validateSession);
  });

  test('the token-free notice from the app shows the exact required wording', () => {
    const view = plan('tablemaster25://auth-callback?type=signup&verified=1');
    assert.equal(view.page, Page.SUCCESS);
    assert.equal(view.heading, 'EMAIL VERIFIED SUCCESSFULLY');
    assert.equal(view.message, 'Your email address has been verified successfully. Your TABLE MASTER 25 account is now ready.');
    assert.deepEqual(actionIds(view), [ActionId.OPEN_APP_VERIFIED]);
    assert.equal(view.actions[0].label, 'OPEN TABLE MASTER 25');
  });

  test('a site-verified token hash ends on the success page with the player email', () => {
    const view = planAfterTokenVerification({
      type: 'signup',
      tokens: { accessToken: 'abc' },
      user: { email: 'player@example.com' },
    });
    assert.equal(view.page, Page.SUCCESS);
    assert.equal(view.heading, REQUIRED_COPY.successHeading);
    assert.match(view.detail, /player@example\.com/);
  });

  test('the required copy constants match the brief verbatim', () => {
    assert.equal(REQUIRED_COPY.successHeading, 'EMAIL VERIFIED SUCCESSFULLY');
    assert.equal(
      REQUIRED_COPY.successMessage,
      'Your email address has been verified successfully. Your TABLE MASTER 25 account is now ready.',
    );
    assert.equal(REQUIRED_COPY.pendingMessage, 'Please check your email to verify your TABLE MASTER 25 account.');
  });
});

describe('(B) verification error page', () => {
  test('an expired link explains itself and offers a new verification email', () => {
    const view = plan(`${SITE}/?error_code=otp_expired&error_description=Token+has+expired`);
    assert.equal(view.page, Page.ERROR);
    assert.equal(view.tone, 'error');
    assert.equal(view.heading, 'THIS LINK HAS EXPIRED');
    assert.ok(actionIds(view).includes(ActionId.RESEND_VERIFICATION));
    assert.match(view.detail, /single-use/i);
  });

  test('an already-used reset link offers a new reset email, not a dead end', () => {
    const view = plan(`${SITE}/?error_code=refresh_token_already_used&type=recovery`);
    assert.equal(view.page, Page.ERROR);
    assert.ok(actionIds(view).includes(ActionId.REQUEST_NEW_RESET));
    assert.ok(actionIds(view).includes(ActionId.SIGN_IN_HELP));
  });

  test('a replayed link in the same browser is refused before any request', () => {
    const view = plan(`${SITE}/?token_hash=abc123&type=signup`, { alreadyConsumed: true });
    assert.equal(view.page, Page.ERROR);
    assert.equal(view.heading, 'THIS LINK HAS ALREADY BEEN USED');
  });

  test('an unknown server error still shows the server description', () => {
    const view = plan(`${SITE}/?error_code=weird_new_code&error_description=Database+connection+lost`);
    assert.equal(view.page, Page.ERROR);
    assert.match(view.message, /Database connection lost/);
  });

  test('a failed site-side verification maps onto the error page', () => {
    const view = planAfterTokenVerification({ type: 'signup', failure: { code: 'otp_expired', message: 'expired' } });
    assert.equal(view.page, Page.ERROR);
    assert.deepEqual(actionIds(view), [ActionId.RESEND_VERIFICATION, ActionId.SIGN_IN_HELP]);
  });

  test('a failed recovery verification offers a new reset email', () => {
    const view = planAfterTokenVerification({ type: 'recovery', failure: { code: 'session_expired', message: '' } });
    assert.equal(view.page, Page.ERROR);
    assert.equal(view.actions[0].id, ActionId.REQUEST_NEW_RESET);
  });
});

describe('(C) password reset page', () => {
  test('a recovery session opens the reset form with both password fields', () => {
    const view = plan(`${SITE}/#access_token=rec.token.here&type=recovery`);
    assert.equal(view.page, Page.RESET);
    assert.equal(view.heading, REQUIRED_COPY.resetHeading);
    assert.deepEqual(
      view.fields.map((field) => field.id),
      ['password', 'confirmPassword'],
    );
    assert.deepEqual(
      view.fields.map((field) => field.label),
      ['New Password', 'Confirm New Password'],
    );
    assert.equal(view.fields.every((field) => field.toggle === true), true, 'both fields need a visibility toggle');
    assert.deepEqual(actionIds(view), [ActionId.SUBMIT_RESET]);
    assert.equal(view.actions[0].label, 'RESET PASSWORD');
    assert.ok(view.recoverySession, 'the session must be attached so PUT /auth/v1/user can use it');
  });

  test('a recovery token hash first verifies, then opens the reset form', () => {
    const working = plan(`${SITE}/?token_hash=a1b2c3d4&type=recovery`);
    assert.equal(working.page, Page.WORKING);
    assert.equal(working.verify.type, 'recovery');

    const form = planAfterTokenVerification({ type: 'recovery', tokens: { accessToken: 'rec' }, user: null });
    assert.equal(form.page, Page.RESET);
    assert.deepEqual(form.recoverySession, { accessToken: 'rec' });
  });

  test('a wrong password keeps the player on the form with a clear error', () => {
    const session = { accessToken: 'still-valid-recovery-token' };
    const view = planAfterPasswordUpdate({
      failure: { code: 'weak_password', message: 'Password should be at least 6 characters.', session },
    });
    assert.equal(view.page, Page.RESET);
    assert.equal(view.tone, 'error');
    assert.match(view.error, /Password is too weak/);
    assert.deepEqual(view.recoverySession, session, 'the still-valid session must be reused for the retry');
  });

  test('a retry without a usable session falls back to a fresh reset email', () => {
    const view = planAfterPasswordUpdate({ failure: { code: 'weak_password', message: '' } });
    assert.equal(view.page, Page.RESET);
    assert.equal(view.recoverySession, null);
  });

  test('a successful password change ends on the branded confirmation page', () => {
    const view = planAfterPasswordUpdate({});
    assert.equal(view.page, Page.RESET_DONE);
    assert.equal(view.heading, REQUIRED_COPY.resetDoneHeading);
    assert.equal(view.message, REQUIRED_COPY.resetDoneMessage);
    assert.deepEqual(actionIds(view), [ActionId.OPEN_APP_RESET_DONE]);
    assert.equal(view.actions[0].label, 'RETURN TO TABLE MASTER 25');
  });

  test('a completed reset reported by the app shows the same confirmation', () => {
    const view = plan('tablemaster25://auth-callback?type=recovery&completed=1');
    assert.equal(view.page, Page.RESET_DONE);
  });
});

describe('(D) verification pending page', () => {
  test('a plain visit shows the required pending message and both actions', () => {
    const view = plan(`${SITE}/`);
    assert.equal(view.page, Page.PENDING);
    assert.equal(view.message, 'Please check your email to verify your TABLE MASTER 25 account.');
    assert.ok(actionIds(view).includes(ActionId.RESEND_VERIFICATION));
    assert.ok(actionIds(view).includes(ActionId.SIGN_IN_HELP));
    assert.deepEqual(
      view.fields.map((field) => field.id),
      ['email'],
    );
  });

  test('a GoTrue informational message keeps the player on the pending page', () => {
    const view = plan(`${SITE}/?message=Confirmation+link+sent`);
    assert.equal(view.page, Page.PENDING);
    assert.equal(view.message, 'Confirmation link sent');
  });

  test('resend success is reported with the address and the rate-limit state', () => {
    const view = planPendingAfterRequest({
      kind: 'resend',
      email: 'player@example.com',
      notice: 'A new verification email is on its way to player@example.com.',
      rateLimit: { allowed: false, waitMs: 45_000, attemptsUsed: 1, attemptsLeft: 4, blockedByHourlyLimit: false },
    });
    assert.equal(view.page, Page.PENDING);
    assert.match(view.notice, /player@example\.com/);
    assert.equal(view.fields[0].value, 'player@example.com');
    const resend = view.actions.find((entry) => entry.id === ActionId.RESEND_VERIFICATION);
    assert.equal(resend.disabled, true);
    assert.equal(resend.disabledReason, 'Please wait 45 seconds before requesting another email.');
  });

  test('the hourly limit produces its own reason', () => {
    const reason = rateLimitReason({ allowed: false, waitMs: 0, blockedByHourlyLimit: true });
    assert.match(reason, /Hourly email limit reached/);
  });

  test('a recovery request from the pending page is labelled as such', () => {
    const view = planPendingAfterRequest({ kind: 'recover', email: '', notice: 'sent', rateLimit: { allowed: true, waitMs: 0 } });
    assert.equal(view.requestKind, 'recover');
    assert.equal(view.actions.every((entry) => entry.disabled !== true), true);
  });
});

describe('website configuration and app hand-off', () => {
  test('a missing public configuration is reported honestly, never faked', () => {
    const view = planAuthFlow({
      callback: parseAuthRedirect(`${SITE}/?token_hash=abc&type=signup`),
      configOk: false,
      configProblem: 'The Supabase anon (public) key is not configured on this site yet.',
    });
    assert.equal(view.page, Page.NOT_CONFIGURED);
    assert.match(view.message, /anon \(public\) key is not configured/i);
    assert.deepEqual(view.actions, []);
  });

  test('a PKCE code is handed back to the app instead of being exchanged here', () => {
    const view = plan(`${SITE}/?code=pkce-code-value&type=recovery`);
    assert.equal(view.page, Page.CONTINUE_IN_APP);
    assert.match(view.message, /only the app can finish it/i);
    assert.deepEqual(actionIds(view), [ActionId.OPEN_APP]);
  });

  test('an OAuth (Google / Facebook) session is validated and confirmed', () => {
    const view = plan(`${SITE}/#access_token=oauth.token.here&provider_token=ya29.x&type=&sb=`);
    assert.equal(view.page, Page.SUCCESS);
    assert.equal(view.heading, 'SIGNED IN SUCCESSFULLY');
    assert.ok(view.validateSession);
  });

  test('every page keeps the TABLE MASTER 25 branding', () => {
    const views = [
      plan(`${SITE}/`),
      plan(`${SITE}/?error_code=otp_expired`),
      plan(`${SITE}/#access_token=a&type=recovery`),
      plan('tablemaster25://auth-callback?type=signup&verified=1'),
    ];
    for (const view of views) {
      assert.equal(view.showBranding, true);
      assert.equal(/supabase/i.test(`${view.heading} ${view.message}`), false, 'Supabase must not be named in player-facing copy');
    }
  });
});

describe('a failed link is classified by flow, so a reset link never asks for a verification email', () => {
  test('a valid recovery link shows ONLY the two password fields and the reset button', () => {
    const view = plan(`${SITE}/?flow=recovery#access_token=rec.token.here&type=recovery&expires_in=3600`);
    assert.equal(view.page, Page.RESET);
    assert.equal(view.heading, REQUIRED_COPY.resetHeading);
    assert.deepEqual(
      view.fields.map((field) => field.id),
      ['password', 'confirmPassword'],
    );
    assert.deepEqual(actionIds(view), [ActionId.SUBMIT_RESET], 'no email field and no extra request button');
    assert.equal(view.actions[0].label, 'RESET PASSWORD');
    assert.equal(view.recoverySession.accessToken, 'rec.token.here');
    assert.equal(view.recoverySession.expiresIn, 3600, 'the real token lifetime is kept, not a hard-coded guess');
  });

  test('an expired RESET link offers only a new reset email', () => {
    const view = plan(
      `${SITE}/?flow=recovery#error_code=otp_expired&error_description=Email+link+is+invalid+or+has+expired&sb=`,
    );
    assert.equal(view.page, Page.ERROR);
    assert.equal(view.heading, 'THIS LINK HAS EXPIRED');
    assert.deepEqual(actionIds(view), [ActionId.REQUEST_NEW_RESET, ActionId.SIGN_IN_HELP]);
    assert.match(view.detail, /new password reset link is required/i);
    assert.deepEqual(view.fields, [], 'the error page must not ask for an email address');
    assert.equal(view.linkContext, 'recovery');
  });

  test('type=recovery identifies the flow even without the marker', () => {
    const view = plan(`${SITE}/?error_code=refresh_token_already_used&type=recovery`);
    assert.deepEqual(actionIds(view), [ActionId.REQUEST_NEW_RESET, ActionId.SIGN_IN_HELP]);
  });

  test('an unmarked, ambiguous failure offers BOTH requests, reset first', () => {
    const view = plan(`${SITE}/?error_code=otp_expired&error_description=Token+has+expired`);
    assert.deepEqual(actionIds(view), [
      ActionId.REQUEST_NEW_RESET,
      ActionId.RESEND_VERIFICATION,
      ActionId.SIGN_IN_HELP,
    ]);
    assert.equal(view.actions[1].style, 'secondary');
    assert.match(view.detail, /single-use/i);
    assert.match(view.detail, /resetting your password/i);
    assert.equal(view.linkContext, 'unknown');
  });

  test('an explicitly signup failure never offers a reset email', () => {
    const view = plan(`${SITE}/?error_code=otp_expired&type=signup`);
    assert.deepEqual(actionIds(view), [ActionId.RESEND_VERIFICATION, ActionId.SIGN_IN_HELP]);
    assert.equal(view.linkContext, 'signup');
  });

  test('a replayed RESET link in the same browser is refused as a reset link', () => {
    const view = plan(`${SITE}/?flow=recovery#access_token=rec.token.here&type=recovery`, { alreadyConsumed: true });
    assert.equal(view.page, Page.ERROR);
    assert.equal(view.heading, 'THIS LINK HAS ALREADY BEEN USED');
    assert.deepEqual(actionIds(view), [ActionId.REQUEST_NEW_RESET, ActionId.SIGN_IN_HELP]);
  });

  test('a replayed VERIFICATION link is still refused as a verification link', () => {
    const view = plan(`${SITE}/?token_hash=${'a'.repeat(56)}&type=signup`, { alreadyConsumed: true });
    assert.equal(view.heading, 'THIS LINK HAS ALREADY BEEN USED');
    assert.deepEqual(actionIds(view), [ActionId.RESEND_VERIFICATION, ActionId.SIGN_IN_HELP]);
  });

  test('reset-session error codes identify the flow on their own', () => {
    assert.equal(linkFlowContext(parseAuthRedirect(`${SITE}/?error_code=session_expired`), { code: 'session_expired' }), 'recovery');
    assert.equal(linkFlowContext(parseAuthRedirect(`${SITE}/?error_code=session_not_found`), { code: 'session_not_found' }), 'recovery');
    assert.equal(linkFlowContext(parseAuthRedirect(`${SITE}/?error_code=otp_expired`), { code: 'otp_expired' }), 'unknown');
    assert.equal(linkFlowContext(parseAuthRedirect(`${SITE}/?flow=recovery`), null), 'recovery');
  });

  test('a recovery link opened where its session does not live explains itself', () => {
    const view = planRecoverySessionLost();
    assert.equal(view.page, Page.ERROR);
    assert.equal(view.tone, 'error');
    assert.match(view.message, /was not changed/i, 'it must never imply the password was reset');
    assert.match(view.message, /no longer holds the reset session/i);
    assert.deepEqual(actionIds(view), [ActionId.REQUEST_NEW_RESET, ActionId.SIGN_IN_HELP]);
    assert.deepEqual(view.fields, []);
    assert.equal(view.linkContext, 'recovery');
  });

  test('the confirmation page uses the exact required wording', () => {
    const view = planAfterPasswordUpdate({});
    assert.equal(view.heading, 'PASSWORD RESET SUCCESSFUL');
    assert.equal(view.actions[0].label, 'RETURN TO TABLE MASTER 25');
    assert.deepEqual(actionIds(view), [ActionId.OPEN_APP_RESET_DONE]);
  });
});
