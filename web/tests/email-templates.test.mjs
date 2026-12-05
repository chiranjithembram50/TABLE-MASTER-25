/**
 * Verification of the three Supabase email templates:
 * variables, branding, mobile layout, no backend leakage, and — most importantly —
 * that the link they produce actually lands on the TABLE MASTER 25 website and is
 * understood by both the website and the Android callback parser.
 *
 * The GoTrue redirect behaviour reproduced in `simulateGoTrueRedirect` is taken from
 * supabase/auth source (internal/api/verify.go: `http.Redirect(..., StatusSeeOther)`,
 * `prepErrorRedirectURL`, and templatemailer.go `getPath()`), so the chain test below
 * is a faithful simulation — but it is still a simulation: no real email was sent.
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { buildAppDeepLink, parseAuthRedirect } from '../assets/js/auth-core.js';
import { ACTION_LABELS, Page, REQUIRED_COPY, planAfterTokenVerification, planAuthFlow } from '../assets/js/auth-flow.js';
import {
  EMAIL_TEMPLATES,
  SUPPORTED_VARIABLES,
  previewTemplate,
  renderTemplate,
  sampleConfirmationUrl,
  sampleValues,
} from '../scripts/email-preview.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const webRoot = resolve(here, '..');
const repoRoot = resolve(webRoot, '..');
const SITE = 'https://verify.tablemaster25.app';
const PROJECT = 'https://projectref.supabase.co';

const readTemplate = (file) => readFileSync(resolve(webRoot, 'email-templates', file), 'utf8');
const visible = (html) => html.replace(/<!--[\s\S]*?-->/g, '');
const variablesIn = (html) => [...visible(html).matchAll(/{{\s*\.([A-Za-z0-9_]+)\s*}}/g)].map((m) => m[1]);

/**
 * Reproduces what GoTrue does when a player clicks {{ .ConfirmationURL }}:
 * verify the token, then HTTP 303 to `redirect_to` (falling back to Site URL) with
 * the session in the URL fragment, or with error_code/error_description on failure.
 */
function simulateGoTrueRedirect(confirmationUrl, { outcome = 'ok', siteUrl = SITE } = {}) {
  const url = new URL(confirmationUrl);
  const type = url.searchParams.get('type') || 'signup';
  const requested = url.searchParams.get('redirect_to');
  const target = requested || siteUrl;

  if (outcome === 'expired') {
    const query = 'error_code=otp_expired&error_description=Email+not+confirmed';
    return `${target}?${query}#${query}&sb=`;
  }
  if (outcome === 'used') {
    const query = 'error_code=refresh_token_already_used&error_description=Already+used';
    return `${target}?${query}#${query}&sb=`;
  }
  return (
    `${target}#access_token=simulated.access.token&refresh_token=simulated_refresh` +
    `&expires_in=3600&token_type=bearer&type=${type}&sb=`
  );
}

describe('all three templates exist and are complete HTML documents', () => {
  for (const template of EMAIL_TEMPLATES) {
    test(`${template.file} (${template.dashboardSlot})`, () => {
      const html = readTemplate(template.file);
      assert.match(html, /^<!doctype html>/i);
      assert.match(html, /<html lang="en"/);
      assert.match(html, /<meta charset="utf-8"/);
      assert.match(html, /<meta name="viewport" content="width=device-width, initial-scale=1"/);
      assert.match(html, new RegExp(`<title>${template.subject}</title>`));
      assert.match(html, /<\/html>\s*$/);
      assert.equal(/<script/i.test(html), false, 'emails must not contain scripts');
      assert.equal(/<img/i.test(html), false, 'external images are blocked by most clients');
      assert.equal(/<link[^>]+href="http/i.test(html), false, 'no external stylesheets');
      // Rough well-formedness: table markup must be balanced.
      for (const tag of ['table', 'tr', 'td', 'p', 'div']) {
        const open = (html.match(new RegExp(`<${tag}[\\s>]`, 'g')) || []).length;
        const close = (html.match(new RegExp(`</${tag}>`, 'g')) || []).length;
        assert.equal(open, close, `<${tag}> is not balanced (${open} open / ${close} close)`);
      }
    });
  }
});

describe('only real Supabase GoTrue variables are used', () => {
  for (const template of EMAIL_TEMPLATES) {
    test(`${template.file} uses supported variables only`, () => {
      const used = variablesIn(readTemplate(template.file));
      assert.ok(used.length > 0, 'the template must use at least one Supabase variable');
      const allowed = SUPPORTED_VARIABLES[template.actionType];
      for (const name of used) {
        assert.ok(allowed.includes(name), `{{ .${name} }} is not provided for "${template.actionType}" emails`);
      }
    });

    test(`${template.file} uses {{ .ConfirmationURL }} exactly once, in the button`, () => {
      const used = variablesIn(readTemplate(template.file));
      assert.equal(used.filter((name) => name === 'ConfirmationURL').length, 1);
      const html = visible(readTemplate(template.file));
      assert.match(html, /<a class="btn" href="{{ \.ConfirmationURL }}" target="_blank" rel="noopener"/);
    });

    test(`${template.file} never renders backend internals`, () => {
      const used = variablesIn(readTemplate(template.file));
      for (const forbidden of ['SiteURL', 'Token', 'TokenHash', 'RedirectTo', 'Data']) {
        assert.equal(used.includes(forbidden), false, `{{ .${forbidden} }} must not appear in the email body`);
      }
    });
  }

  test('the email-change template addresses both addresses', () => {
    const used = variablesIn(readTemplate('change-email.html'));
    assert.ok(used.includes('Email'), 'the current address must be shown');
    assert.ok(used.includes('NewEmail'), 'the requested address must be shown');
  });

  test('unknown variables would silently render empty, so none are used', () => {
    for (const template of EMAIL_TEMPLATES) {
      const rendered = renderTemplate(readTemplate(template.file), sampleValues({ actionType: template.actionType }));
      assert.equal(/{{\s*\./.test(rendered), false, `${template.file} left an unrendered variable`);
    }
  });
});

describe('TABLE MASTER 25 branding, logo and colours', () => {
  const launcherIcon = readFileSync(
    resolve(repoRoot, 'app/src/main/res/drawable/ic_launcher_foreground.xml'),
    'utf8',
  );

  for (const template of EMAIL_TEMPLATES) {
    const html = visible(readTemplate(template.file));

    test(`${template.file} names the brand in the header, body and footer`, () => {
      const occurrences = (html.match(/TABLE MASTER 25/g) || []).length;
      assert.ok(occurrences >= 3, `expected the brand at least 3 times, found ${occurrences}`);
      assert.match(html, /letter-spacing:2px;line-height:1\.2;">TABLE MASTER 25</);
    });

    test(`${template.file} draws the mascot logo with the app icon colours`, () => {
      for (const colour of ['#4CC9F0', '#06D6A0', '#FFD166', '#0D132B']) {
        assert.ok(html.includes(colour), `logo colour ${colour} is missing`);
        assert.ok(launcherIcon.includes(colour), `${colour} should also be in the Android launcher icon`);
      }
    });

    test(`${template.file} uses the app palette for the card, header and button`, () => {
      assert.match(html, /background-color:#0B1026/, 'deep-space backdrop');
      assert.match(html, /background-color:#151E3F/, 'space-card header');
      assert.match(html, /background-color:#FFFFFF/, 'white card for readability in every client');
      assert.match(html, /background-color:#4361EE/, 'arcade-blue call-to-action');
      assert.match(html, /color:#101935/, 'app heading colour');
    });

    test(`${template.file} has one branded call-to-action labelled "${template.cta}"`, () => {
      assert.match(html, new RegExp(template.cta));
      const anchors = (html.match(/<a\s[^>]*href="[^"]*"/g) || []).filter((tag) => !tag.includes('#preview'));
      assert.equal(anchors.length, 1, `expected exactly one link, found ${anchors.length}`);
    });

    test(`${template.file} states expiry, single use and the anti-phishing note`, () => {
      // This project's OTP expiry is 3600 s, so the copy must say 1 hour (visible text only).
      assert.match(visible(html), /valid for 1 hour/);
      assert.match(html, /works once/i);
      assert.match(html, /never ask for your password/i);
    });
  }
});

describe('mobile-friendly formatting', () => {
  for (const template of EMAIL_TEMPLATES) {
    const html = readTemplate(template.file);

    test(`${template.file} is fluid with a 560px card and a mobile media query`, () => {
      assert.match(html, /<table role="presentation" width="100%"/);
      assert.match(html, /max-width:560px/);
      assert.match(html, /@media screen and \(max-width: 600px\)/);
      assert.match(html, /\.card \{ width: 100% !important; \}/);
      assert.match(html, /\.btn \{ display: block !important; width: 100% !important; \}/);
      assert.match(html, /-webkit-text-size-adjust: 100%/);
    });

    test(`${template.file} keeps a thumb-sized button and readable text`, () => {
      assert.match(html, /padding:16px 38px/, 'the CTA needs a large tap target');
      assert.match(html, /font-size:15px/, 'body copy must stay readable on phones');
      assert.equal(/font-size:(?:[1-9]|10)px/.test(html), false, 'no text below 11px');
      assert.match(html, /mso-table-lspace: 0pt/, 'Outlook table spacing reset');
    });

    test(`${template.file} pins the light colour scheme so clients do not invert the brand`, () => {
      assert.match(html, /<meta name="color-scheme" content="light"/);
      assert.match(html, /<meta name="supported-color-schemes" content="light"/);
    });
  }
});

describe('nothing technical or Supabase-branded reaches the player', () => {
  for (const template of EMAIL_TEMPLATES) {
    test(`${template.file} hides the project URL and backend details`, () => {
      const html = visible(readTemplate(template.file));
      for (const forbidden of [
        'supabase',
        'auth/v1',
        'rest/v1',
        'apikey',
        'anon key',
        'service_role',
        'token_hash',
        'gotrue',
        'postgres',
        'row level security',
        'project ref',
      ]) {
        assert.equal(
          new RegExp(forbidden, 'i').test(html),
          false,
          `${template.file} exposes "${forbidden}" to players`,
        );
      }
      // The button's href is the Supabase confirmation link (that is how GoTrue
      // works), but no URL may ever appear in the readable TEXT of the email.
      const rendered = renderTemplate(html, sampleValues({ actionType: template.actionType }));
      const text = rendered
        .replace(/<style[\s\S]*?<\/style>/gi, ' ')
        .replace(/<[^>]+>/g, ' ')
        .replace(/&amp;/g, '&')
        .replace(/&nbsp;/g, ' ');
      const urls = (text.match(/https?:\/\/\S+/g) || []).filter((value) => !value.includes('w3.org'));
      assert.deepEqual(urls, [], `the rendered email must not print a raw URL to players, found ${urls.join(', ')}`);
    });
  }
});

describe('the links land on the custom website (simulated GoTrue redirect chain)', () => {
  test('Supabase builds the confirmation link from the project URL, the action type and redirect_to', () => {
    const url = new URL(sampleConfirmationUrl({ actionType: 'recovery', projectUrl: PROJECT, redirectTo: SITE }));
    assert.equal(url.origin, PROJECT.replace(/\/$/, ''));
    assert.equal(url.pathname, '/auth/v1/verify');
    assert.equal(url.searchParams.get('type'), 'recovery');
    assert.equal(url.searchParams.get('redirect_to'), SITE);
    assert.ok(url.searchParams.get('token').length >= 40, 'a token hash is expected, never a raw OTP');
  });

  test('a signup click reaches the website and shows the branded success flow', () => {
    const confirmationUrl = sampleConfirmationUrl({ actionType: 'signup', projectUrl: PROJECT, redirectTo: SITE });
    const landing = simulateGoTrueRedirect(confirmationUrl);
    assert.ok(landing.startsWith(SITE), 'Supabase must redirect to the custom website');

    const callback = parseAuthRedirect(landing);
    const view = planAuthFlow({ callback, configOk: true });
    assert.equal(view.page, Page.WORKING, 'the session is validated before success is claimed');

    const done = planAfterTokenVerification({ type: 'signup', tokens: { accessToken: 'x' }, user: { email: 'player@example.com' } });
    assert.equal(done.page, Page.SUCCESS);
    assert.equal(done.heading, 'EMAIL VERIFIED SUCCESSFULLY');
  });

  test('a recovery click reaches the website and opens the password reset form', () => {
    const landing = simulateGoTrueRedirect(
      sampleConfirmationUrl({ actionType: 'recovery', projectUrl: PROJECT, redirectTo: SITE }),
    );
    const view = planAuthFlow({ callback: parseAuthRedirect(landing), configOk: true });
    assert.equal(view.page, Page.RESET);
    assert.equal(view.heading, 'RESET YOUR PASSWORD');
    assert.deepEqual(
      view.fields.map((field) => field.id),
      ['password', 'confirmPassword'],
    );
    assert.ok(view.recoverySession, 'the recovery session must be available for PUT /auth/v1/user');
  });

  test('an email-change click is treated as a verification, not a sign-in', () => {
    const landing = simulateGoTrueRedirect(
      sampleConfirmationUrl({ actionType: 'email_change', projectUrl: PROJECT, redirectTo: SITE }),
    );
    const callback = parseAuthRedirect(landing);
    assert.equal(callback.type, 'email_change');
    const view = planAuthFlow({ callback, configOk: true });
    assert.equal(view.page, Page.WORKING);
    const done = planAfterTokenVerification({ type: 'email_change', tokens: { accessToken: 'x' }, user: null });
    assert.equal(done.page, Page.SUCCESS);
  });

  test('an expired link from any of the three emails lands on the branded error page', () => {
    for (const actionType of ['signup', 'recovery', 'email_change']) {
      const landing = simulateGoTrueRedirect(
        sampleConfirmationUrl({ actionType, projectUrl: PROJECT, redirectTo: SITE }),
        { outcome: 'expired' },
      );
      const view = planAuthFlow({ callback: parseAuthRedirect(landing), configOk: true });
      assert.equal(view.page, Page.ERROR, actionType);
      assert.equal(view.heading, 'THIS LINK HAS EXPIRED');
      assert.ok(view.actions.length > 0, 'the player always gets a next step');
    }
  });

  test('an already-used link is explained and offers a fresh one', () => {
    const landing = simulateGoTrueRedirect(
      sampleConfirmationUrl({ actionType: 'recovery', projectUrl: PROJECT, redirectTo: SITE }),
      { outcome: 'used' },
    );
    const view = planAuthFlow({ callback: parseAuthRedirect(landing), configOk: true });
    assert.equal(view.page, Page.ERROR);
    assert.match(view.heading, /ALREADY BEEN USED/);
  });

  test('without redirect_to the Site URL fallback still lands on the website', () => {
    const url = new URL(sampleConfirmationUrl({ actionType: 'signup', projectUrl: PROJECT, redirectTo: SITE }));
    url.searchParams.delete('redirect_to');
    const landing = simulateGoTrueRedirect(url.toString(), { siteUrl: SITE });
    assert.ok(landing.startsWith(SITE));
    assert.equal(planAuthFlow({ callback: parseAuthRedirect(landing), configOk: true }).page, Page.WORKING);
  });
});

describe('compatibility with the Android callback implementation', () => {
  const kotlinAuthWebsite = readFileSync(
    resolve(repoRoot, 'app/src/main/java/com/tablemaster25/app/data/remote/AuthWebsite.kt'),
    'utf8',
  );
  const kotlinTest = readFileSync(
    resolve(repoRoot, 'app/src/test/java/com/tablemaster25/app/AuthEmailVerificationFlowTest.kt'),
    'utf8',
  );
  const manifest = readFileSync(resolve(repoRoot, 'app/src/main/AndroidManifest.xml'), 'utf8');

  test('the website deep link matches the value the Android app parses', () => {
    const fromWebsite = buildAppDeepLink({ type: 'signup', verified: true });
    assert.equal(fromWebsite, 'tablemaster25://auth-callback?type=signup&verified=1');
    assert.ok(
      kotlinTest.includes('"tablemaster25://auth-callback?type=signup&verified=1"'),
      'the Android test suite must pin the same deep link',
    );
    assert.ok(kotlinAuthWebsite.includes('verified=1'), 'AuthWebsite must build the verified notice');
    assert.ok(
      kotlinAuthWebsite.includes('type=recovery&completed=1'),
      'AuthWebsite must build the password-reset-completed notice',
    );
  });

  test('the reset-completion deep link matches too', () => {
    assert.equal(
      buildAppDeepLink({ type: 'recovery', completed: true }),
      'tablemaster25://auth-callback?type=recovery&completed=1',
    );
  });

  test('emails never link straight into the app: the website issues the deep link', () => {
    for (const template of EMAIL_TEMPLATES) {
      assert.equal(
        /tablemaster25:\/\//.test(readTemplate(template.file)),
        false,
        `${template.file} must not contain a custom-scheme link (email clients block them)`,
      );
    }
  });

  test('the manifest still accepts the callback from a browser or email', () => {
    assert.match(manifest, /android:scheme="tablemaster25"/);
    assert.match(manifest, /android:host="auth-callback"/);
    assert.match(manifest, /android\.intent\.category\.BROWSABLE/);
    assert.match(manifest, /android\.intent\.category\.DEFAULT/);
  });

  test('the app sends the website origin as redirect_to, which is what these links rely on', () => {
    const client = readFileSync(
      resolve(repoRoot, 'app/src/main/java/com/tablemaster25/app/data/remote/SupabaseClient.kt'),
      'utf8',
    );
    assert.match(client, /addHeader\("redirect_to", normalizedRedirect\)/);
    assert.ok(
      kotlinTest.includes('redirectHeaders.first()'),
      'the Android tests must assert the redirect_to header',
    );
  });
});

describe('local preview rendering', () => {
  for (const template of EMAIL_TEMPLATES) {
    test(`${template.name} renders with sample values and a disabled button`, () => {
      const preview = previewTemplate(template.name);
      assert.ok(preview, 'the preview must be available');
      assert.equal(/{{\s*\./.test(preview.html), false, 'no variable may survive rendering');
      assert.match(preview.html, /href="#preview-disabled"/, 'the preview button must be inert');
      assert.match(preview.html, /player@example\.com/);
      assert.match(preview.html, new RegExp(template.cta));
    });
  }

  test('unknown template names are rejected', () => {
    assert.equal(previewTemplate('does-not-exist'), null);
  });
});

/**
 * The complaint that started this work: "app in text not matching the email
 * template". Every sentence and button label that one side mentions about the
 * other must be byte-identical, so a player can never be told to tap something
 * that does not exist.
 */
describe('in-app copy matches what the emails say', () => {
  const kotlin = (relative) =>
    readFileSync(resolve(repoRoot, 'app/src/main/java/com/tablemaster25/app', relative), 'utf8');
  const signUpScreen = kotlin('ui/screens/CloudSignUpScreen.kt');
  const settingsScreen = kotlin('ui/screens/ProgressShopAndSettingsScreens.kt');
  const viewModel = kotlin('ui/AppViewModel.kt');

  test('the signup email names the real in-app resend button, verbatim', () => {
    const appLabel = 'RESEND VERIFICATION EMAIL';
    assert.ok(signUpScreen.includes(`Text("${appLabel}"`), 'the app must show that button');
    assert.ok(settingsScreen.includes(`Text("${appLabel}"`), 'the settings panel must show it too');
    assert.ok(
      readTemplate('confirm-email.html').includes(appLabel),
      'confirm-email.html must tell players the exact button label the app shows',
    );
    // The password-reset email points at the app's other real button instead.
    assert.ok(readTemplate('reset-password.html').includes('<strong style="color:#3A4670;">Reset Password</strong>'));
    assert.ok(settingsScreen.includes('Text("Reset Password")'), 'that button must exist in the app');
  });

  test('both emails send players to the real screen and card names used in the app', () => {
    // App UI: GameTopBar(title = "Profile & Settings") → card titled "Cloud Account & Sync".
    assert.match(settingsScreen, /title = "Profile & Settings"/);
    assert.match(settingsScreen, /"Cloud Account & Sync"/);
    for (const file of ['confirm-email.html', 'reset-password.html']) {
      const html = readTemplate(file);
      assert.ok(html.includes('Profile &amp; Settings &rarr; Cloud Account &amp; Sync'),
        `${file} must quote the real navigation path`);
      assert.ok(!/Profile &rarr; Account/.test(html), `${file} still uses an invented menu path`);
    }
    const site = readFileSync(resolve(webRoot, 'assets/js/site.js'), 'utf8');
    assert.ok(site.includes('Profile & Settings → Cloud Account & Sync'), 'the website must use the same path');
  });

  test('the app never tells players to tap a button that does not exist', () => {
    // Regression: the duplicate-email hint used to say "tap Forgot Password" while the
    // card only offers "Reset Password".
    const mapper = kotlin('data/remote/AuthValidation.kt');
    assert.ok(mapper.includes('or tap Reset Password.'), 'the mapper must name the real button');
    assert.ok(!mapper.includes('Forgot Password'), 'no invented button label may remain');
    assert.ok(viewModel.includes('runAuthAction("Reset Password")'), 'the action label must match the button');
    const kotlinTests = readFileSync(
      resolve(repoRoot, 'app/src/test/java/com/tablemaster25/app/AuthSignUpFlowTest.kt'),
      'utf8',
    );
    assert.ok(kotlinTests.includes('or tap Reset Password.'), 'the Kotlin test must pin the corrected copy');
  });

  test('the app tells players to tap the reset button the email actually has', () => {
    const resetCta = EMAIL_TEMPLATES.find((t) => t.name === 'reset-password').cta;
    assert.equal(resetCta, 'RESET MY PASSWORD');
    assert.ok(readTemplate('reset-password.html').includes(resetCta));
    assert.ok(
      viewModel.includes(`Open the ${resetCta} button in that email`),
      'the password-reset confirmation text must quote the email button exactly',
    );
  });

  test('the verification-pending sentence is identical in the app and on the website', () => {
    assert.equal(REQUIRED_COPY.pendingMessage, 'Please check your email to verify your TABLE MASTER 25 account.');
    assert.ok(signUpScreen.includes(`"${REQUIRED_COPY.pendingMessage}"`));
    assert.ok(settingsScreen.includes(`"${REQUIRED_COPY.pendingMessage}"`));
  });

  test('the success and password-changed headings match between app and website', () => {
    for (const heading of [REQUIRED_COPY.successHeading, REQUIRED_COPY.resetDoneHeading]) {
      assert.ok(
        viewModel.includes(heading),
        `the app must show "${heading}" exactly as the website does after an email click`,
      );
    }
  });

  test('no email tells a player to tap a website button that does not exist', () => {
    const siteLabels = new Set(Object.values(ACTION_LABELS));
    const quotedButtons = new Set();
    for (const template of EMAIL_TEMPLATES) {
      const html = visible(readTemplate(template.file));
      for (const match of html.matchAll(/<strong[^>]*>([A-Z][A-Z0-9 &]{4,})<\/strong>/g)) {
        const label = match[1].trim();
        if (label === 'TABLE MASTER 25') continue; // brand name, not a button
        quotedButtons.add(label);
      }
      // Every all-caps button drawn in the email itself is a real website/app label.
      for (const match of html.matchAll(/class="btn"[^>]*>\s*([^<]+?)\s*</g)) {
        quotedButtons.add(match[1].trim());
      }
    }
    for (const label of quotedButtons) {
      const known =
        siteLabels.has(label) ||
        [
          // labels the emails themselves render
          'VERIFY MY EMAIL',
          'RESET MY PASSWORD',
          'CONFIRM NEW EMAIL',
          // labels the Android app renders
          'RESEND VERIFICATION EMAIL',
          'RESET PASSWORD',
        ].includes(label);
      assert.ok(known, `"${label}" is not a real TABLE MASTER 25 button label`);
    }
    assert.ok(quotedButtons.size >= 3, 'the templates should quote their own call-to-action labels');
  });

  test('every email names the same product the app and website name', () => {
    for (const template of EMAIL_TEMPLATES) {
      const html = visible(readTemplate(template.file));
      assert.ok(!/Supabase|supabase/i.test(html), `${template.file} must never mention the backend`);
      assert.ok(html.includes('TABLE MASTER 25'), `${template.file} must name the product`);
    }
    assert.match(signUpScreen, /TABLE MASTER 25/);
  });
});
