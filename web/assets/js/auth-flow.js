/**
 * TABLE MASTER 25 — Account Verification website
 * View planning (pure). Turns a parsed authentication callback into the page the
 * player should see, with branded copy and the actions that are actually valid.
 *
 * Kept free of DOM and network access so the whole decision table can be unit
 * tested with `node --test`.
 */

import { CallbackKind, AuthActionType, ErrorAction, mapAuthError } from './auth-core.js';

/** The pages of the custom authentication website. */
export const Page = Object.freeze({
  /** Transient: the site is talking to Supabase. */
  WORKING: 'working',
  /** (A) Verification success. */
  SUCCESS: 'success',
  /** (B) Verification / reset error. */
  ERROR: 'error',
  /** (C) Password reset form. */
  RESET: 'reset',
  /** Password changed successfully. */
  RESET_DONE: 'reset_done',
  /** (D) Verification pending. */
  PENDING: 'pending',
  /** A PKCE code belongs to the app, not to this browser. */
  CONTINUE_IN_APP: 'continue_in_app',
  /** The site itself is missing its public configuration. */
  NOT_CONFIGURED: 'not_configured',
});

export const ActionId = Object.freeze({
  OPEN_APP: 'open_app',
  OPEN_APP_VERIFIED: 'open_app_verified',
  OPEN_APP_RESET_DONE: 'open_app_reset_done',
  RESEND_VERIFICATION: 'resend_verification',
  REQUEST_NEW_RESET: 'request_new_reset',
  SUBMIT_RESET: 'submit_reset',
  SIGN_IN_HELP: 'sign_in_help',
  GO_PENDING: 'go_pending',
  RETRY: 'retry',
});

const TONE = Object.freeze({ SUCCESS: 'success', ERROR: 'error', INFO: 'info', BUSY: 'busy' });

export const ACTION_LABELS = Object.freeze({
  [ActionId.OPEN_APP]: 'OPEN TABLE MASTER 25',
  [ActionId.OPEN_APP_VERIFIED]: 'OPEN TABLE MASTER 25',
  [ActionId.OPEN_APP_RESET_DONE]: 'RETURN TO TABLE MASTER 25',
  [ActionId.RESEND_VERIFICATION]: 'REQUEST A NEW VERIFICATION EMAIL',
  [ActionId.REQUEST_NEW_RESET]: 'REQUEST A NEW RESET EMAIL',
  [ActionId.SUBMIT_RESET]: 'RESET PASSWORD',
  [ActionId.SIGN_IN_HELP]: 'RETURN TO SIGN IN',
  [ActionId.GO_PENDING]: 'I HAVE NOT RECEIVED THE EMAIL',
  [ActionId.RETRY]: 'TRY AGAIN',
});

/** Copy required by the brief, kept verbatim so tests can pin it. */
export const REQUIRED_COPY = Object.freeze({
  successHeading: 'EMAIL VERIFIED SUCCESSFULLY',
  successMessage:
    'Your email address has been verified successfully. Your TABLE MASTER 25 account is now ready.',
  pendingMessage: 'Please check your email to verify your TABLE MASTER 25 account.',
  resetHeading: 'RESET YOUR PASSWORD',
  resetDoneHeading: 'PASSWORD RESET SUCCESSFUL',
  resetDoneMessage:
    'Your TABLE MASTER 25 password has been updated. You can now sign in with your new password.',
});

const LINK_EXPIRY_HINT =
  'Verification and reset links are single-use and expire shortly after they are sent. Always open the newest email.';

/** Shown when a PASSWORD RESET link failed: a new recovery link is required. */
const RECOVERY_LINK_HINT =
  'A new password reset link is required. Reset links work once and expire one hour after they are sent, so request a new one below and open the newest email.';

/** Shown when the site cannot tell a failed reset link from a failed verification link. */
const AMBIGUOUS_LINK_HINT =
  'This link is single-use and expires one hour after it is sent. If you were resetting your password, request a new reset link below; if you were confirming your email address, request a new verification email instead.';

/**
 * Error codes that can only come from a password-reset session, so they identify
 * the flow even when GoTrue dropped `type` from the redirect.
 */
const RECOVERY_ONLY_ERROR_CODES = Object.freeze(new Set(['session_expired', 'session_not_found']));

function action(id, { style = 'primary' } = {}) {
  return { id, label: ACTION_LABELS[id], style };
}

/**
 * Works out which flow a failed (or already-used) link belonged to.
 *
 * GoTrue's error redirect carries only `error_code`, `error_description` and `sb`
 * - it drops `type` - so a failed reset link is indistinguishable from a failed
 * verification link unless we marked `redirect_to` ourselves. That is what
 * `?flow=recovery` (see RECOVERY_FLOW_PARAM in auth-core.js) is for.
 *
 * @returns {'recovery'|'signup'|'unknown'}
 */
export function linkFlowContext(callback, mapped) {
  const flow = String(callback?.flow || '').toLowerCase();
  const type = String(callback?.type || '').toLowerCase();
  if (flow === AuthActionType.RECOVERY || type === AuthActionType.RECOVERY) return 'recovery';
  if (flow === AuthActionType.SIGNUP || type === AuthActionType.SIGNUP) return 'signup';
  if (mapped && RECOVERY_ONLY_ERROR_CODES.has(mapped.code)) return 'recovery';
  return 'unknown';
}

/**
 * The one page a player sees when an email link could not be used. The actions
 * are chosen by flow so a failed RESET link never offers "request a new
 * VERIFICATION email" - that used to send /auth/v1/resend with type=signup,
 * which Supabase answers with 200 {} and no email at all for an account whose
 * address is already confirmed.
 */
function linkFailurePage({ mapped, context, used = false }) {
  const actions = [];
  if (context !== 'signup') actions.push(action(ActionId.REQUEST_NEW_RESET));
  if (context !== 'recovery') {
    actions.push(action(ActionId.RESEND_VERIFICATION, context === 'unknown' ? { style: 'secondary' } : {}));
  }
  actions.push(action(ActionId.SIGN_IN_HELP, { style: 'secondary' }));

  const detail = used
    ? context === 'recovery'
      ? RECOVERY_LINK_HINT
      : LINK_EXPIRY_HINT
    : context === 'recovery'
      ? RECOVERY_LINK_HINT
      : context === 'signup'
        ? LINK_EXPIRY_HINT
        : AMBIGUOUS_LINK_HINT;

  return {
    page: Page.ERROR,
    tone: TONE.ERROR,
    heading: used ? 'THIS LINK HAS ALREADY BEEN USED' : mapped.title.toUpperCase(),
    message: used ? 'For your security each verification and reset link works only once.' : mapped.body,
    detail,
    serverDetail: !used && mapped.detail && mapped.detail !== mapped.body ? mapped.detail : '',
    actions,
    fields: [],
    showBranding: true,
    errorCode: mapped.code,
    linkContext: context,
  };
}

/**
 * @param {object} options
 * @param {object} options.callback  result of parseAuthRedirect()
 * @param {boolean} options.configOk  whether the site has a valid public config
 * @param {string} options.configProblem
 * @param {boolean} options.alreadyConsumed  this exact link was already used in this browser
 * @returns {object} view descriptor
 */
export function planAuthFlow({ callback, configOk = true, configProblem = '', alreadyConsumed = false }) {
  if (!configOk) {
    return {
      page: Page.NOT_CONFIGURED,
      tone: TONE.ERROR,
      heading: 'THIS PAGE IS NOT CONFIGURED YET',
      message: configProblem || 'The Supabase project details are missing from this website.',
      detail:
        'Nothing is wrong with your account. The administrator needs to add the project URL and the public anon key to web/config.js and redeploy this page.',
      actions: [],
      fields: [],
      showBranding: true,
    };
  }

  if (alreadyConsumed) {
    return linkFailurePage({
      mapped: { title: 'This link has already been used', body: '', code: '', detail: '' },
      context: linkFlowContext(callback),
      used: true,
    });
  }

  switch (callback?.kind) {
    case CallbackKind.VERIFY_REQUEST:
      return {
        page: Page.WORKING,
        tone: TONE.BUSY,
        heading: callback?.type === AuthActionType.RECOVERY ? 'OPENING YOUR RESET LINK' : 'VERIFYING YOUR EMAIL',
        message: 'Please wait a moment while we confirm this link with Supabase.',
        detail: '',
        actions: [],
        fields: [],
        showBranding: true,
        verify: { type: callback.type || AuthActionType.SIGNUP, tokenHash: callback.tokenHash, token: callback.token },
      };

    case CallbackKind.VERIFIED_SESSION:
      return {
        page: Page.WORKING,
        tone: TONE.BUSY,
        heading: 'CONFIRMING YOUR ACCOUNT',
        message: 'Checking your verified session with Supabase.',
        detail: '',
        actions: [],
        fields: [],
        showBranding: true,
        validateSession: callback.tokens,
      };

    case CallbackKind.RECOVERY_SESSION:
      return resetPage({
        message: 'Enter your new password below to finish resetting your TABLE MASTER 25 account.',
        session: callback.tokens,
      });

    case CallbackKind.OAUTH_SESSION:
      return {
        page: Page.SUCCESS,
        tone: TONE.SUCCESS,
        heading: 'SIGNED IN SUCCESSFULLY',
        message: 'Your social sign-in completed. Return to the app to continue playing.',
        detail: '',
        actions: [action(ActionId.OPEN_APP)],
        fields: [],
        showBranding: true,
        validateSession: callback.tokens,
      };

    case CallbackKind.PKCE_CODE:
      return {
        page: Page.CONTINUE_IN_APP,
        tone: TONE.INFO,
        heading: 'CONTINUE IN THE TABLE MASTER 25 APP',
        message:
          'This link belongs to a sign-in that started inside the app, so only the app can finish it. Open TABLE MASTER 25 and the sign-in will complete automatically.',
        detail: 'For your security this page never handles another device\u2019s sign-in code.',
        actions: [action(ActionId.OPEN_APP)],
        fields: [],
        showBranding: true,
      };

    case CallbackKind.VERIFIED_NOTICE:
      return {
        page: Page.SUCCESS,
        tone: TONE.SUCCESS,
        heading: REQUIRED_COPY.successHeading,
        message: REQUIRED_COPY.successMessage,
        detail: 'You can now sign in inside the app with your email and password.',
        actions: [action(ActionId.OPEN_APP_VERIFIED)],
        fields: [],
        showBranding: true,
      };

    case CallbackKind.RECOVERY_COMPLETED:
      return {
        page: Page.RESET_DONE,
        tone: TONE.SUCCESS,
        heading: REQUIRED_COPY.resetDoneHeading,
        message: REQUIRED_COPY.resetDoneMessage,
        detail: '',
        actions: [action(ActionId.OPEN_APP_RESET_DONE)],
        fields: [],
        showBranding: true,
      };

    case CallbackKind.ERROR: {
      const mapped = mapAuthError(callback.errorCode, callback.errorDescription);
      return linkFailurePage({ mapped, context: linkFlowContext(callback, mapped) });
    }

    case CallbackKind.MESSAGE:
      return {
        page: Page.PENDING,
        tone: TONE.INFO,
        heading: 'CHECK YOUR EMAIL',
        message: callback.message || REQUIRED_COPY.pendingMessage,
        detail: LINK_EXPIRY_HINT,
        actions: [action(ActionId.RESEND_VERIFICATION, { style: 'secondary' }), action(ActionId.SIGN_IN_HELP, { style: 'secondary' })],
        fields: [],
        showBranding: true,
      };

    default:
      return pendingPage({ message: REQUIRED_COPY.pendingMessage });
  }
}

function resetPage({ message, session = null, error = '' } = {}) {
  return {
    page: Page.RESET,
    tone: error ? TONE.ERROR : TONE.INFO,
    heading: REQUIRED_COPY.resetHeading,
    message,
    detail: 'Choose a strong password you do not use anywhere else. You will sign in with it inside the app.',
    error,
    actions: [action(ActionId.SUBMIT_RESET)],
    fields: [
      { id: 'password', label: 'New Password', type: 'password', autoComplete: 'new-password', toggle: true },
      { id: 'confirmPassword', label: 'Confirm New Password', type: 'password', autoComplete: 'new-password', toggle: true },
    ],
    showBranding: true,
    recoverySession: session,
  };
}

function pendingPage({ message, notice = '', error = '' } = {}) {
  return {
    page: Page.PENDING,
    tone: error ? TONE.ERROR : TONE.INFO,
    heading: 'VERIFY YOUR EMAIL',
    message,
    detail: LINK_EXPIRY_HINT,
    notice,
    error,
    actions: [
      action(ActionId.RESEND_VERIFICATION),
      action(ActionId.REQUEST_NEW_RESET, { style: 'secondary' }),
      action(ActionId.SIGN_IN_HELP, { style: 'secondary' }),
    ],
    fields: [{ id: 'email', label: 'Email address', type: 'email', autoComplete: 'email', toggle: false }],
    showBranding: true,
  };
}

/**
 * View after the site itself verified a token_hash with POST /auth/v1/verify.
 * A recovery verification must lead to the password form; a signup verification
 * leads to the branded success page.
 */
export function planAfterTokenVerification({ type, tokens, user, failure }) {
  if (failure) {
    const mapped = mapAuthError(failure.code, failure.message);
    const isRecovery = type === AuthActionType.RECOVERY;
    return {
      page: Page.ERROR,
      tone: TONE.ERROR,
      heading: mapped.title.toUpperCase(),
      message: mapped.body,
      detail: LINK_EXPIRY_HINT,
      serverDetail: mapped.detail && mapped.detail !== mapped.body ? mapped.detail : '',
      errorCode: mapped.code,
      actions: [
        isRecovery
          ? action(ActionId.REQUEST_NEW_RESET)
          : action(ActionId.RESEND_VERIFICATION),
        action(ActionId.SIGN_IN_HELP, { style: 'secondary' }),
      ],
      fields: [],
      showBranding: true,
    };
  }

  if (type === AuthActionType.RECOVERY) {
    return resetPage({
      message: 'Your reset link is valid. Enter your new password below to finish.',
      session: tokens ? { accessToken: tokens.accessToken } : null,
    });
  }

  const email = user?.email || user?.user?.email || '';
  return {
    page: Page.SUCCESS,
    tone: TONE.SUCCESS,
    heading: REQUIRED_COPY.successHeading,
    message: REQUIRED_COPY.successMessage,
    detail: email
      ? `Verified address: ${email}. You can now sign in inside the app with your email and password.`
      : 'You can now sign in inside the app with your email and password.',
    actions: [action(ActionId.OPEN_APP_VERIFIED)],
    fields: [],
    showBranding: true,
    session: tokens ? { accessToken: tokens.accessToken } : null,
  };
}

/** View after PUT /auth/v1/user changed the password. */
export function planAfterPasswordUpdate({ failure }) {
  if (failure) {
    const mapped = mapAuthError(failure.code, failure.message);
    return resetPage({
      message: 'Your reset link is still valid. Fix the password below and try again.',
      error: `${mapped.title}: ${mapped.body}`,
      session: failure.session || null,
    });
  }
  return {
    page: Page.RESET_DONE,
    tone: TONE.SUCCESS,
    heading: REQUIRED_COPY.resetDoneHeading,
    message: REQUIRED_COPY.resetDoneMessage,
    detail: 'For your security this reset link cannot be used again.',
    actions: [action(ActionId.OPEN_APP_RESET_DONE)],
    fields: [],
    showBranding: true,
  };
}

/**
 * A recovery link was opened in a tab that no longer holds its reset session -
 * typically a refresh in a different browser, or a link reopened after the tab
 * was closed. The stored session is deliberately never written to the URL, so
 * there is nothing to reuse; the player needs the newest email or a new link.
 * Supabase is not asked to do anything here, and nothing is invalidated.
 */
export function planRecoverySessionLost() {
  return {
    page: Page.ERROR,
    tone: TONE.ERROR,
    heading: 'THIS TAB HAS NO ACTIVE RESET SESSION',
    message:
      'Your password was not changed. This tab no longer holds the reset session that belongs to your recovery link, so it cannot set a new password.',
    detail:
      'Open the newest password reset email and tap its button again. If you opened that email in another browser or app, finish the reset there - a reset link works in the place it was opened.',
    actions: [action(ActionId.REQUEST_NEW_RESET), action(ActionId.SIGN_IN_HELP, { style: 'secondary' })],
    fields: [],
    showBranding: true,
    linkContext: 'recovery',
  };
}

/**
 * The pending page after a resend / recovery request, including the client-side
 * rate-limit state so players cannot spam Supabase's email endpoint.
 */
export function planPendingAfterRequest({ kind, email, notice = '', error = '', rateLimit = null }) {
  const view = pendingPage({
    message: error ? REQUIRED_COPY.pendingMessage : notice || REQUIRED_COPY.pendingMessage,
    notice,
    error,
  });
  if (email) view.fields = [{ id: 'email', label: 'Email address', type: 'email', autoComplete: 'email', toggle: false, value: email }];
  if (rateLimit) {
    view.rateLimit = rateLimit;
    if (!rateLimit.allowed) {
      view.actions = view.actions.map((entry) =>
        entry.id === ActionId.RESEND_VERIFICATION || entry.id === ActionId.REQUEST_NEW_RESET
          ? { ...entry, disabled: true, disabledReason: rateLimitReason(rateLimit) }
          : entry,
      );
    }
  }
  view.requestKind = kind;
  return view;
}

export function rateLimitReason(rateLimit) {
  if (waitSeconds(waitMsOf(rateLimit)) > 0) {
    return `Please wait ${waitSeconds(waitMsOf(rateLimit))} seconds before requesting another email.`;
  }
  if (rateLimit.blockedByHourlyLimit) {
    return 'Hourly email limit reached. Please try again later.';
  }
  return 'Please wait before requesting another email.';
}

function waitMsOf(rateLimit) {
  return Number(rateLimit?.waitMs || 0);
}

function waitSeconds(ms) {
  return Math.ceil(ms / 1000);
}

export const __testing = { resetPage, pendingPage, TONE };
