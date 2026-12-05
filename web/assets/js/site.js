/**
 * TABLE MASTER 25 — Account Verification website
 * Page controller. Renders the four required pages
 *   (A) verification success   (B) verification error
 *   (C) password reset         (D) verification pending
 * and performs the real Supabase Auth calls behind them.
 *
 * SECURITY NOTES
 *  - Only the public anon key is used; there is no server and no secret here.
 *  - Tokens are kept in memory / sessionStorage only. They are never written to
 *    the address bar, a link, a log line or an analytics call, and the URL is
 *    scrubbed with history.replaceState as soon as the callback is parsed.
 *  - A verification/reset token can only be consumed once per browser session
 *    (Supabase itself also rejects reuse, so a replayed link shows the error page).
 *  - The deep link back to the app carries no tokens at all.
 */

import { SITE_CONFIG } from '../../config.js';
import {
  AuthActionType,
  CallbackKind,
  buildAppDeepLink,
  createCallbackGuard,
  createRateLimiter,
  hasSensitiveParams,
  isValidEmail,
  parseAuthRedirect,
  scrubSensitiveUrl,
  validateConfig,
  validateNewPassword,
  RECOVERY_FLOW_VALUE,
} from './auth-core.js';
import { SupabaseAuthError, createSupabaseAuthClient } from './supabase-auth.js';
import {
  ActionId,
  Page,
  planAfterPasswordUpdate,
  planAfterTokenVerification,
  planAuthFlow,
  planPendingAfterRequest,
  planRecoverySessionLost,
  rateLimitReason,
} from './auth-flow.js';

/* ------------------------------------------------------------------ *
 * Tiny DOM helpers (no innerHTML with dynamic data -> no XSS surface)
 * ------------------------------------------------------------------ */

const viewEl = document.getElementById('view');

const storage = (() => {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
})();

function el(tag, props = {}, children = []) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props)) {
    if (value === null || value === undefined || value === false) continue;
    if (key === 'class') node.className = value;
    else if (key === 'text') node.textContent = value;
    else if (key === 'html') node.innerHTML = value; // static SVG strings only
    else if (key.startsWith('on') && typeof value === 'function') node.addEventListener(key.slice(2), value);
    else node.setAttribute(key, value === true ? '' : String(value));
  }
  for (const child of [].concat(children)) {
    if (child === null || child === undefined || child === false) continue;
    node.append(child.nodeType ? child : document.createTextNode(String(child)));
  }
  return node;
}

const ICONS = Object.freeze({
  success:
    '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 6 9 17l-5-5"/></svg>',
  error:
    '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7v6"/><path d="M12 16.5v.5"/></svg>',
  info: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6h16v12H4z"/><path d="m4 7 8 6 8-6"/></svg>',
  busy: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>',
  key: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="8" cy="15" r="4"/><path d="m11 12 8-8"/><path d="m17 6 2 2"/></svg>',
});

/** Removes anything that looks like a JWT before it is displayed or logged. */
export function redact(text) {
  return String(text || '').replace(
    /eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}/g,
    '[redacted]',
  );
}

/* ------------------------------------------------------------------ *
 * Runtime state
 * ------------------------------------------------------------------ */

const config = validateConfig({
  supabaseUrl: SITE_CONFIG.supabaseUrl,
  supabaseAnonKey: SITE_CONFIG.supabaseAnonKey,
});

const client = createSupabaseAuthClient({
  url: SITE_CONFIG.supabaseUrl,
  anonKey: SITE_CONFIG.supabaseAnonKey,
  timeoutMs: SITE_CONFIG.requestTimeoutMs || 20_000,
});

const guard = createCallbackGuard(storage);
const rateLimiter = createRateLimiter({
  cooldownMs: SITE_CONFIG.resendCooldownMs || 60_000,
  maxAttempts: SITE_CONFIG.resendHourlyLimit || 5,
});

const RECOVERY_KEY = 'tm25_recovery_session';
const RESET_DONE_KEY = 'tm25_reset_completed';
const fieldNodes = new Map();
let lastKnownEmail = '';
let renderGeneration = 0;
/** Tracks the submit button so it can be disabled while a reset is in flight. */
let submitButtonNode = null;
/** Hard re-entry guard: a second tap can never start a second PUT /auth/v1/user. */
let resetSubmitInFlight = false;

/**
 * The actions row is rendered as a SIBLING of the <form>, not inside it, so every submit button
 * carries `form="tm25-auth-form"` to associate itself with the form. Without that attribute a
 * `type="submit"` button belongs to no form at all and clicking it does literally nothing in a
 * browser: no submit event, no handler, no request, no error. That is why RESET PASSWORD looked
 * dead while every automated test still passed - the tests dispatched `submit` on the form itself,
 * which a browser never did.
 */
const FORM_ID = 'tm25-auth-form';
/** Per-field wrapper nodes and their original class, so validation can recolour the border. */
const fieldWrappers = new Map();
/** The green "passwords match" indicator under the two password fields. */
let matchNode = null;
/** Why the submit button is disabled, surfaced as a tooltip and to assistive tech. */
const RESET_BLOCKED_REASON = 'Both passwords must match and meet the requirements first.';

/**
 * PREVIEW MODE (`?demo=<page>`): renders each page with synthetic callback data
 * and makes NO Supabase requests. It exists so the design and copy can be
 * reviewed before the site is configured and deployed. The banner below always
 * makes it obvious that nothing real happened.
 */
const SITE_PLACEHOLDER = 'https://preview.invalid';

const DEMO_PAGES = Object.freeze({
  pending: `${SITE_PLACEHOLDER}/`,
  success: 'tablemaster25://auth-callback?type=signup&verified=1',
  error: `${SITE_PLACEHOLDER}/?error_code=otp_expired&error_description=Email+not+confirmed`,
  reset: `${SITE_PLACEHOLDER}/#access_token=preview.only.token&type=recovery`,
  'reset-done': 'tablemaster25://auth-callback?type=recovery&completed=1',
  // What GoTrue actually sends when a reset link cannot be used: the query keeps
  // our ?flow=recovery marker and the fragment carries only the error, because
  // prepErrorRedirectURL() drops `type`.
  'reset-error':
    `${SITE_PLACEHOLDER}/?flow=recovery#error_code=otp_expired` +
    '&error_description=Email+link+is+invalid+or+has+expired&sb=',
  app: `${SITE_PLACEHOLDER}/?code=preview-pkce-code&type=recovery`,
  unconfigured: `${SITE_PLACEHOLDER}/`,
});

const demoName = (() => {
  try {
    return new URLSearchParams(window.location.search).get('demo') || '';
  } catch {
    return '';
  }
})();
const demoMode = Object.prototype.hasOwnProperty.call(DEMO_PAGES, demoName);

/** Keeps only the access token of a recovery session, in this tab, until used. */
function rememberRecoverySession(accessToken, expiresIn = 3600) {
  if (!storage || !accessToken) return;
  try {
    storage.setItem(
      RECOVERY_KEY,
      JSON.stringify({ accessToken, expiresAt: Date.now() + (Number(expiresIn) || 3600) * 1000 }),
    );
  } catch {
    /* private mode: the in-memory copy is enough for this page */
  }
}

function readRecoverySession() {
  if (!storage) return null;
  try {
    const raw = storage.getItem(RECOVERY_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw);
    if (!parsed?.accessToken) return null;
    if (Number(parsed.expiresAt || 0) - Date.now() < 15_000) {
      storage.removeItem(RECOVERY_KEY);
      return null;
    }
    return { accessToken: parsed.accessToken };
  } catch {
    return null;
  }
}

function forgetRecoverySession() {
  if (!storage) return;
  try {
    storage.removeItem(RECOVERY_KEY);
  } catch {
    /* ignore */
  }
}

/**
 * Remembers that a password reset FINISHED in this tab, so a refresh afterwards
 * still shows the success page instead of asking for another link. Holds no
 * token, no code and no password - only a timestamp.
 */
function rememberResetCompleted() {
  if (!storage) return;
  try {
    storage.setItem(RESET_DONE_KEY, String(Date.now()));
  } catch {
    /* private mode: the rendered page is enough */
  }
}

function resetCompletedRecently() {
  if (!storage) return false;
  try {
    const at = Number(storage.getItem(RESET_DONE_KEY) || 0);
    if (!at) return false;
    // Only used to survive an accidental refresh, so a short window is plenty.
    if (Date.now() - at > 15 * 60_000) {
      storage.removeItem(RESET_DONE_KEY);
      return false;
    }
    return true;
  } catch {
    return false;
  }
}

function forgetResetCompleted() {
  if (!storage) return;
  try {
    storage.removeItem(RESET_DONE_KEY);
  } catch {
    /* ignore */
  }
}

/* ------------------------------------------------------------------ *
 * Rendering
 * ------------------------------------------------------------------ */

function iconFor(view) {
  if (view.page === Page.RESET) return ICONS.key;
  if (view.tone === 'success') return ICONS.success;
  if (view.tone === 'error') return ICONS.error;
  if (view.tone === 'busy') return ICONS.busy;
  return ICONS.info;
}

function buildStatus(view) {
  const toneClass =
    view.tone === 'error'
      ? ' status__icon--error'
      : view.tone === 'busy'
        ? ' status__icon--busy'
        : view.tone === 'info'
          ? ' status__icon--info'
          : '';
  const headingClass =
    view.tone === 'success' ? ' card__heading--success' : view.tone === 'error' ? ' card__heading--error' : '';
  return el('div', { class: 'status' }, [
    el('span', { class: `status__icon${toneClass}`, html: iconFor(view) }),
    el('h1', { class: `card__heading${headingClass}`, text: view.heading }),
    el('p', { class: 'card__message', text: view.message }),
    view.detail ? el('p', { class: 'card__detail', text: redact(view.detail) }) : null,
    view.serverDetail
      ? el('p', { class: 'card__detail', text: `Technical detail: ${redact(view.serverDetail)}` })
      : null,
  ]);
}

function buildFields(view) {
  fieldNodes.clear();
  fieldWrappers.clear();
  matchNode = null;
  if (!view.fields?.length) return null;

  const isReset = view.page === Page.RESET;
  const form = el('form', {
    id: FORM_ID,
    class: 'form',
    novalidate: true,
    onsubmit: (event) => {
      event.preventDefault();
      void submitForm(view);
    },
  });

  for (const field of view.fields) {
    const errorId = `${field.id}-error`;
    const input = el('input', {
      id: field.id,
      name: field.id,
      type: field.type,
      autocomplete: field.autoComplete || null,
      placeholder: field.type === 'email' ? 'you@example.com' : null,
      value: field.value || null,
      'aria-describedby': errorId,
      required: true,
      minlength: field.type === 'password' ? SITE_CONFIG.minPasswordLength || 6 : null,
      inputmode: field.type === 'email' ? 'email' : null,
    });
    fieldNodes.set(field.id, input);

    // Live validation as the player types: red border + red message when the two passwords
    // differ, green confirmation when they match, and the button disabled until both are right.
    if (isReset && field.type === 'password') {
      input.addEventListener('input', () => validatePasswordMatch());
    }

    const control = el('div', { class: 'field__control' }, [input]);
    if (field.toggle) {
      control.append(
        el('button', {
          type: 'button',
          class: 'toggle',
          text: 'SHOW',
          'aria-label': `Show ${field.label}`,
          onclick: (event) => {
            const button = event.currentTarget;
            const showing = input.type === 'text';
            input.type = showing ? 'password' : 'text';
            button.textContent = showing ? 'SHOW' : 'HIDE';
            button.setAttribute('aria-label', `${showing ? 'Show' : 'Hide'} ${field.label}`);
            input.focus();
          },
        }),
      );
    }

    const wrapper = el('label', {
      class: `field field--${field.toggle ? 'password' : field.type}`,
      for: field.id,
    }, [
      el('span', { class: 'field__label', text: field.label }),
      control,
      el('span', { class: 'field__error', id: errorId, role: 'alert' }),
    ]);
    fieldWrappers.set(field.id, { node: wrapper, base: wrapper.className });
    form.append(wrapper);
  }

  if (isReset) {
    matchNode = el('p', { class: 'field__match', id: 'password-match', role: 'status', text: '' });
    form.append(matchNode);
  }

  if (view.rateLimit && !view.rateLimit.allowed) {
    form.append(el('p', { class: 'hint', text: rateLimitReason(view.rateLimit) }));
  }
  form.append(
    el('p', {
      class: 'hint',
      text:
        view.page === Page.RESET
          ? `Minimum ${SITE_CONFIG.minPasswordLength || 6} characters.`
          : 'We only ever email you about your TABLE MASTER 25 account.',
    }),
  );
  return form;
}

/** The one action that submits the visible form; every other action is a button. */
function submitActionIdFor(view) {
  if (view.page === Page.RESET) return ActionId.SUBMIT_RESET;
  if (view.requestKind === 'recover') return ActionId.REQUEST_NEW_RESET;
  if (view.fields?.some((field) => field.id === 'email')) return ActionId.RESEND_VERIFICATION;
  return '';
}

function buildActions(view) {
  submitButtonNode = null;
  if (!view.actions?.length) return null;
  const submitId = submitActionIdFor(view);
  return el(
    'div',
    { class: `actions${view.actions.length > 1 ? ' actions--row' : ''}` },
    view.actions.map((entry) => {
      const isSubmit = entry.id === submitId && !entry.disabled;
      const style = entry.style === 'secondary' ? 'ghost' : view.tone === 'success' ? 'success' : 'primary';
      // On the reset page the button starts disabled and is enabled only once both passwords
      // match and every password requirement is met (see validatePasswordMatch).
      const blocked = isSubmit && view.page === Page.RESET && !passwordsAgree();
      const button = el('button', {
        type: isSubmit ? 'submit' : 'button',
        form: isSubmit ? FORM_ID : null,
        class: `btn btn--${style}`,
        text: entry.label,
        disabled: Boolean(entry.disabled) || blocked,
        title: entry.disabledReason || (blocked ? RESET_BLOCKED_REASON : null),
        'data-action': entry.id,
        'aria-disabled': Boolean(entry.disabled) || blocked ? 'true' : 'false',
        onclick: isSubmit ? null : () => void runAction(entry.id, view),
      });
      if (isSubmit) submitButtonNode = button;
      return button;
    }),
  );
}

function buildDemoBanner() {
  if (!demoMode) return null;
  const links = Object.keys(DEMO_PAGES).map((name) =>
    el('a', {
      class: 'btn btn--ghost demo__link',
      href: `?demo=${name}`,
      text: name,
      'aria-current': name === demoName ? 'page' : null,
    }),
  );
  return el('div', { class: 'demo' }, [
    el('p', {
      class: 'demo__note',
      text: 'PREVIEW MODE — this page is showing sample data and has not contacted Supabase.',
    }),
    el('div', { class: 'demo__nav' }, links),
  ]);
}

function render(view) {
  renderGeneration += 1;
  viewEl.setAttribute('aria-busy', view.page === Page.WORKING ? 'true' : 'false');
  const children = [buildDemoBanner(), buildStatus(view)];

  if (view.error) {
    children.push(el('div', { class: 'notice notice--error' }, [el('p', { text: redact(view.error) })]));
  }
  if (view.notice) {
    children.push(el('div', { class: 'notice notice--success' }, [el('p', { text: view.notice })]));
  }

  children.push(buildFields(view));
  children.push(buildActions(view));

  if (view.page === Page.PENDING) {
    children.push(el('div', { class: 'divider', text: 'how to finish' }));
    children.push(
      el('ol', { class: 'steps' }, [
        el('li', { text: 'Open the email we sent you (check Spam or Promotions too).' }),
        el('li', { text: 'Tap the button in that email — it brings you back to this page.' }),
        el('li', { text: 'This page confirms your address, then you can Sign In inside the app.' }),
      ]),
    );
  }

  if (view.page === Page.CONTINUE_IN_APP || view.page === Page.RESET_DONE || view.page === Page.SUCCESS) {
    children.push(
      el('p', {
        class: 'hint',
        text: 'If the app does not open automatically, launch TABLE MASTER 25 yourself and open Profile & Settings → Cloud Account & Sync.',
      }),
    );
  }

  viewEl.replaceChildren(...children.filter(Boolean));
  document.title = `${SITE_CONFIG.appName} – ${view.heading}`;

  const firstField = view.fields?.[0] ? fieldNodes.get(view.fields[0].id) : null;
  if (firstField && view.page !== Page.WORKING) firstField.focus({ preventScroll: true });
}

/** True when both password fields hold the same non-empty, long-enough value. */
function passwordsAgree() {
  const password = fieldNodes.get('password')?.value || '';
  const confirm = fieldNodes.get('confirmPassword')?.value || '';
  return validateNewPassword(password, confirm, SITE_CONFIG.minPasswordLength || 6).valid;
}

/** Adds/removes the red and green border classes without touching the field's base styling. */
function markFieldState(id, state) {
  const entry = fieldWrappers.get(id);
  if (!entry) return;
  entry.node.className =
    state === 'valid' ? `${entry.base} field--valid` : state === 'invalid' ? `${entry.base} field--invalid` : entry.base;
}

/**
 * Live password-match validation, run on every keystroke and once more on submit.
 *
 * Deliberately quiet about a field the player has not typed in yet, so an untouched form does not
 * shout two errors. The password itself is never logged, echoed into a URL or sent anywhere except
 * the single PUT /auth/v1/user request.
 */
function validatePasswordMatch() {
  const password = fieldNodes.get('password')?.value || '';
  const confirm = fieldNodes.get('confirmPassword')?.value || '';
  const result = validateNewPassword(password, confirm, SITE_CONFIG.minPasswordLength || 6);

  setFieldError('password', password ? result.passwordError : '');
  setFieldError('confirmPassword', confirm ? result.confirmError : '');
  // Green only once the WHOLE form is valid: a pair that matches but is too short must not look
  // accepted. The offending field turns red on its own.
  markFieldState('password', password ? (result.valid ? 'valid' : result.passwordError ? 'invalid' : '') : '');
  markFieldState(
    'confirmPassword',
    confirm ? (result.valid ? 'valid' : result.confirmError ? 'invalid' : '') : '',
  );

  if (matchNode) {
    matchNode.textContent = result.valid ? 'Passwords match' : '';
  }
  if (submitButtonNode && !resetSubmitInFlight) {
    const blocked = !result.valid;
    submitButtonNode.disabled = blocked;
    submitButtonNode.setAttribute('aria-disabled', blocked ? 'true' : 'false');
    // `attributes` is read-only in a real browser, so go through the DOM API.
    if (blocked) submitButtonNode.setAttribute('title', RESET_BLOCKED_REASON);
    else if (submitButtonNode.removeAttribute) submitButtonNode.removeAttribute('title');
  }
  return result;
}

function setFieldError(id, message) {
  const node = document.getElementById(`${id}-error`);
  if (node) node.textContent = message || '';
  const input = fieldNodes.get(id);
  if (input) input.setAttribute('aria-invalid', message ? 'true' : 'false');
}

function busy(heading, message) {
  render({ page: Page.WORKING, tone: 'busy', heading, message, detail: '', actions: [], fields: [] });
}

/* ------------------------------------------------------------------ *
 * Actions
 * ------------------------------------------------------------------ */

/** Deep link back into the app. Deliberately token-free. */
export function appDeepLink(view) {
  const scheme = SITE_CONFIG.appScheme;
  const host = SITE_CONFIG.appHost;
  if (view.page === Page.SUCCESS) {
    return buildAppDeepLink({ scheme, host, type: AuthActionType.SIGNUP, verified: true });
  }
  if (view.page === Page.RESET_DONE) {
    return buildAppDeepLink({ scheme, host, type: AuthActionType.RECOVERY, completed: true });
  }
  return buildAppDeepLink({ scheme, host });
}

function openApp(view) {
  if (demoMode) {
    render({ ...view, notice: `Preview mode: the app deep link would be ${appDeepLink(view)}` });
    return;
  }
  const generation = renderGeneration;
  window.location.href = appDeepLink(view);
  window.setTimeout(() => {
    // Do not clobber a newer page if the player already tapped something else.
    if (generation !== renderGeneration) return;
    render({
      ...view,
      notice: 'We tried to open TABLE MASTER 25. If nothing happened, the app is not installed on this device.',
    });
  }, 1500);
}

function pendingView({ kind = '', notice = '', error = '', email = lastKnownEmail } = {}) {
  return planPendingAfterRequest({ kind, email, notice, error, rateLimit: rateLimiter.state() });
}

async function runAction(id, view) {
  switch (id) {
    case ActionId.OPEN_APP:
    case ActionId.OPEN_APP_VERIFIED:
    case ActionId.OPEN_APP_RESET_DONE:
      openApp(view);
      return;

    case ActionId.RETRY:
      window.location.reload();
      return;

    case ActionId.SIGN_IN_HELP: {
      const next = {
        page: Page.PENDING,
        tone: 'info',
        heading: 'RETURN TO SIGN IN',
        message:
          'Open TABLE MASTER 25, go to Profile & Settings → Cloud Account & Sync, and tap Sign In with your email and password.',
        detail: 'Your XP, coins, achievements and progress on this device are never affected by signing in.',
        actions: [{ id: ActionId.OPEN_APP, label: 'OPEN TABLE MASTER 25', style: 'primary' }],
        fields: [],
      };
      render(next);
      openApp(next);
      return;
    }

    case ActionId.GO_PENDING:
      start(pendingView({}));
      return;

    case ActionId.RESEND_VERIFICATION:
      start(pendingView({ kind: 'resend' }));
      return;

    case ActionId.REQUEST_NEW_RESET:
      start(pendingView({ kind: 'recover' }));
      return;

    case ActionId.SUBMIT_RESET:
      await submitReset(view);
      return;

    default:
      return;
  }
}

/* ------------------------------------------------------------------ *
 * Form submission
 * ------------------------------------------------------------------ */

async function submitForm(view) {
  if (demoMode) {
    render({ ...view, notice: 'Preview mode: forms do not submit and no email is sent.' });
    return;
  }
  if (view.page === Page.RESET) {
    await submitReset(view);
    return;
  }

  const kind = view.requestKind === 'recover' ? 'recover' : 'resend';
  const emailNode = fieldNodes.get('email');
  const email = (emailNode?.value || '').trim();
  setFieldError('email', '');

  if (!isValidEmail(email)) {
    setFieldError('email', 'Enter a valid email address.');
    emailNode?.focus();
    return;
  }

  const limit = rateLimiter.state();
  if (!limit.allowed) {
    render(pendingView({ kind, email, error: rateLimitReason(limit) }));
    return;
  }

  lastKnownEmail = email;
  rateLimiter.record();
  const origin = window.location.href.split('?')[0].split('#')[0];

  if (kind === 'recover') {
    busy('SENDING YOUR RESET EMAIL', `Contacting Supabase for ${email}…`);
    try {
      // The client attaches the ?flow=recovery marker itself, so a FAILED reset
      // link is recognisable on this site: GoTrue drops `type` from its error
      // redirect, so without the marker an expired reset link looks exactly like
      // an expired verification link.
      await client.requestPasswordReset(email, origin);
      render(
        pendingView({
          kind,
          email,
          notice: `If ${email} has a TABLE MASTER 25 account, a password reset email is on its way. Open the NEWEST email and tap RESET MY PASSWORD - older links stop working as soon as a new one is sent. Nothing arrives within a minute of a previous request, because only one reset email per address per minute is allowed.`,
        }),
      );
    } catch (error) {
      renderRequestFailure(kind, email, error);
    }
    return;
  }

  busy('SENDING YOUR VERIFICATION EMAIL', `Contacting Supabase for ${email}…`);
  try {
    await client.resendVerification(email);
    render(
      pendingView({
        kind,
        email,
        // Honest on purpose: for an address that is ALREADY verified the server
        // answers 200 {} and sends nothing, so this must not promise an email.
        notice: `If ${email} still needs to be verified, a new verification email is on its way - open the newest one, because earlier links stop working. Already-verified addresses get no email at all; use Sign In instead, or reset your password if you cannot remember it.`,
      }),
    );
  } catch (error) {
    renderRequestFailure(kind, email, error);
  }
}

function renderRequestFailure(kind, email, error) {
  const failure = describeError(error);
  const rateLimited =
    failure.code === 'over_email_send_rate_limit' ||
    failure.code === 'over_request_rate_limit' ||
    failure.status === 429;
  const serverDetail = failure.detail && failure.detail !== failure.body ? failure.detail : '';
  render(
    pendingView({
      kind,
      email,
      // A rate-limit refusal carries the exact wait time, which is the one thing
      // the player needs, so it is shown instead of being dropped.
      error: rateLimited
        ? serverDetail
          ? `${failure.body} ${serverDetail}`
          : failure.body
        : serverDetail
          ? `${failure.title}: ${failure.body} (${serverDetail})`
          : `${failure.title}: ${failure.body}`,
    }),
  );
}

export function describeError(error) {
  if (error instanceof SupabaseAuthError) {
    return {
      code: error.code,
      title: error.title,
      body: redact(error.body || error.message),
      detail: redact(error.detail || ''),
      status: error.status,
    };
  }
  return {
    code: '',
    title: 'Something went wrong',
    body: redact(error?.message || 'Please try again.'),
    detail: '',
    status: 0,
  };
}

function expiredResetView() {
  return {
    page: Page.ERROR,
    tone: 'error',
    heading: 'THIS RESET LINK HAS EXPIRED',
    message:
      'Your reset session is no longer valid in this browser tab. Request a new password reset email and open the newest link.',
    detail: '',
    actions: [
      { id: ActionId.REQUEST_NEW_RESET, label: 'REQUEST A NEW RESET EMAIL', style: 'primary' },
      { id: ActionId.SIGN_IN_HELP, label: 'RETURN TO SIGN IN', style: 'secondary' },
    ],
    fields: [],
  };
}

async function submitReset(view) {
  if (demoMode) {
    render({ ...view, notice: 'Preview mode: your password is not changed and no request is sent.' });
    return;
  }
  // Second and later taps while a request is in flight are ignored outright.
  if (resetSubmitInFlight) return;
  const passwordNode = fieldNodes.get('password');
  const confirmNode = fieldNodes.get('confirmPassword');
  const password = passwordNode?.value || '';
  const confirmPassword = confirmNode?.value || '';
  setFieldError('password', '');
  setFieldError('confirmPassword', '');

  // Validated again on click, as required: a mismatched pair never reaches Supabase.
  const validation = validatePasswordMatch();
  if (!validation.valid) {
    setFieldError('password', validation.passwordError || (password ? '' : 'Enter a new password.'));
    setFieldError('confirmPassword', validation.confirmError || (confirmPassword ? '' : 'Please confirm your new password.'));
    (validation.passwordError ? passwordNode : confirmNode)?.focus();
    return;
  }

  const session = view.recoverySession || readRecoverySession();
  if (!session?.accessToken) {
    render(expiredResetView());
    return;
  }

  resetSubmitInFlight = true;
  if (submitButtonNode) {
    submitButtonNode.disabled = true;
    submitButtonNode.textContent = 'RESETTING PASSWORD...';
  }
  // The form stays on screen while the request runs (only the button changes), so a slow network
  // cannot look like a dead button and a second tap cannot start a second request.
  viewEl.setAttribute('aria-busy', 'true');
  try {
    // The recovery session is only discarded AFTER the server confirmed the change.
    await client.updatePassword(session.accessToken, password);
    forgetRecoverySession();
    rememberResetCompleted();
    render(planAfterPasswordUpdate({}));
  } catch (error) {
    const failure = describeError(error);
    if (failure.status === 401 || failure.status === 403 || failure.code === 'session_expired') {
      forgetRecoverySession();
      render(expiredResetView());
      return;
    }
    // Keep the session: the link is still valid, only the password was refused.
    render(planAfterPasswordUpdate({ failure: { ...failure, session } }));
  } finally {
    resetSubmitInFlight = false;
    viewEl.setAttribute('aria-busy', 'false');
  }
}

/* ------------------------------------------------------------------ *
 * Start-up: interpret the link the player clicked
 * ------------------------------------------------------------------ */

async function completeTokenVerification(view) {
  const { type, tokenHash, token } = view.verify;
  try {
    const response = await client.verifyTokenHash({ type, tokenHash, token });
    const accessToken = response?.access_token || '';
    if (type === AuthActionType.RECOVERY && accessToken) {
      rememberRecoverySession(accessToken, response?.expires_in);
    }
    start(
      planAfterTokenVerification({
        type,
        tokens: accessToken ? { accessToken } : null,
        user: response?.user || null,
      }),
    );
  } catch (error) {
    const failure = describeError(error);
    start(planAfterTokenVerification({ type, failure: { code: failure.code, message: failure.body } }));
  }
}

async function validateSessionAndSucceed(view) {
  const tokens = view.validateSession;
  const isOAuth = view.page === Page.SUCCESS;
  try {
    const user = await client.getUser(tokens.accessToken);
    const email = user?.email || '';
    start({
      page: Page.SUCCESS,
      tone: 'success',
      heading: isOAuth ? 'SIGNED IN SUCCESSFULLY' : 'EMAIL VERIFIED SUCCESSFULLY',
      message: email
        ? `Your email address ${email} is confirmed. Your TABLE MASTER 25 account is now ready.`
        : 'Your TABLE MASTER 25 account is now ready.',
      detail: 'You can now Sign In inside the app with your email and password.',
      actions: [{ id: ActionId.OPEN_APP_VERIFIED, label: 'OPEN TABLE MASTER 25', style: 'primary' }],
      fields: [],
    });
  } catch (error) {
    const failure = describeError(error);
    start(
      planAfterTokenVerification({
        type: AuthActionType.SIGNUP,
        failure: { code: failure.code || 'session_expired', message: failure.body },
      }),
    );
  }
}

function start(view) {
  render(view);
  if (view.recoverySession?.accessToken) {
    // A new reset link supersedes any earlier "reset finished" marker.
    forgetResetCompleted();
    rememberRecoverySession(view.recoverySession.accessToken, view.recoverySession.expiresIn);
  }
  if (view.page === Page.WORKING && !demoMode) {
    if (view.verify) void completeTokenVerification(view);
    else if (view.validateSession) void validateSessionAndSucceed(view);
  }
}

function boot() {
  if (demoMode) {
    if (demoName === 'unconfigured') {
      start(
        planAuthFlow({
          callback: parseAuthRedirect(DEMO_PAGES[demoName]),
          configOk: false,
          configProblem: config.problem || 'The Supabase project details are missing from this website.',
        }),
      );
      return;
    }
    // Preview pages are final pages: nothing is verified over the network.
    start(planAuthFlow({ callback: parseAuthRedirect(DEMO_PAGES[demoName]), configOk: true }));
    return;
  }

  const href = window.location.href;
  const callback = parseAuthRedirect(href);

  // Scrub tokens/hashes from the address bar before anything else can read them.
  if (hasSensitiveParams(href)) {
    try {
      window.history.replaceState(null, '', scrubSensitiveUrl(href));
    } catch {
      /* file:// or restrictive hosts: the scrub simply does not apply */
    }
  }

  if (!config.ok) {
    start(planAuthFlow({ callback, configOk: false, configProblem: config.problem }));
    return;
  }

  const tokenLike =
    callback.tokenHash || callback.token || callback.code || callback.tokens?.accessToken || '';
  const alreadyConsumed = Boolean(tokenLike) && !guard.consume(tokenLike);

  const isRecoveryLink = (callback.flow || '') === RECOVERY_FLOW_VALUE;

  // A stored recovery session lets the player finish after an accidental refresh,
  // without consuming or invalidating the link again.
  if (callback.kind === CallbackKind.NONE) {
    const stored = readRecoverySession();
    if (stored) {
      start(planAfterTokenVerification({ type: AuthActionType.RECOVERY, tokens: stored, user: null }));
      return;
    }
    // A refresh straight after a successful reset must not look like a failure.
    if (resetCompletedRecently()) {
      start(planAfterPasswordUpdate({}));
      return;
    }
    // A recovery link opened where its session does not exist (another browser,
    // another device, or the tab was closed): say so, and offer a new link.
    if (isRecoveryLink) {
      start(planRecoverySessionLost());
      return;
    }
  }

  start(planAuthFlow({ callback, configOk: true, alreadyConsumed }));
}

boot();

export const __testing = {
  config,
  client,
  rateLimiter,
  guard,
  pendingView,
  readRecoverySession,
  resetCompletedRecently,
  isResetSubmitInFlight: () => resetSubmitInFlight,
  DEMO_PAGES,
  demoMode,
};
