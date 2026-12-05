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
  [ActionId.OPEN_APP_RESET_DONE]: 'BACK TO TABLE MASTER 25',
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
  resetDoneHeading: 'PASSWORD CHANGED SUCCESSFULLY',
  resetDoneMessage:
    'Your TABLE MASTER 25 password has been updated. You can now sign in with your new password.',
});

const LINK_EXPIRY_HINT =
  'Verification and reset links are single-use and expire shortly after they are sent. Always open the newest email.';

function action(id, { style = 'primary' } = {}) {
  return { id, label: ACTION_LABELS[id], style };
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
    return {
      page: Page.ERROR,
      tone: TONE.ERROR,
      heading: 'THIS LINK HAS ALREADY BEEN USED',
      message: 'For your security each verification and reset link works only once.',
      detail: LINK_EXPIRY_HINT,
      actions: [action(ActionId.RESEND_VERIFICATION), action(ActionId.SIGN_IN_HELP, { style: 'secondary' })],
      fields: [],
      showBranding: true,
    };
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
      const isRecoveryError =
        (callback.type || '') === AuthActionType.RECOVERY ||
        [ErrorAction.REQUEST_NEW_RESET].includes(mapped.action);
      const actions = [];
      if (mapped.action === ErrorAction.RESEND_VERIFICATION || !isRecoveryError) {
        actions.push(action(ActionId.RESEND_VERIFICATION));
      }
      if (mapped.action === ErrorAction.REQUEST_NEW_RESET || isRecoveryError) {
        actions.push(action(ActionId.REQUEST_NEW_RESET));
      }
      actions.push(action(ActionId.SIGN_IN_HELP, { style: 'secondary' }));
      return {
        page: Page.ERROR,
        tone: TONE.ERROR,
        heading: mapped.title.toUpperCase(),
        message: mapped.body,
        // The expiry/single-use explanation is always shown: it is the reason
        // players land here. The raw server text is kept separate and only
        // rendered when it adds information.
        detail: LINK_EXPIRY_HINT,
        serverDetail: mapped.detail && mapped.detail !== mapped.body ? mapped.detail : '',
        actions,
        fields: [],
        showBranding: true,
        errorCode: mapped.code,
      };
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
