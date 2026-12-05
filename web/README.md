# TABLE MASTER 25 – Account Verification website

The branded, mobile-friendly page that players land on when they tap
**VERIFY MY EMAIL** or **RESET MY PASSWORD** in an account email. It replaces the
Supabase-branded page and the "error / invalid link" dead ends.

* No framework, no build step, no server: plain HTML + CSS + ES modules, so it can
  be hosted on any free static HTTPS host.
* No Supabase branding and no project details are ever shown to players.
* Only the **public anon key** is used. There is no `service_role` key, no SMTP
  password and no OAuth client secret anywhere in this folder, and there must
  **never** be one: everything here is publicly downloadable.

---

## 1. Why verification and reset failed before

Both failures had the same root cause: the emails pointed at Supabase, and nothing
branded existed to receive the result.

1. **Verification.** GoTrue builds the email button as
   `{{ .ConfirmationURL }}` = `<project>/auth/v1/verify?token=<hash>&type=signup&redirect_to=<RedirectTo>`.
   `RedirectTo` is `redirect_to` **only if it is in the Redirect URLs allowlist**,
   otherwise it falls back to **Site URL**. With Site URL left at the project URL
   (or a localhost value), GoTrue's `GET /verify` 303-redirected the player to a
   Supabase-owned page — or to an error page when the token had expired or had
   already been used. The Android app never learned the address had been verified,
   because the callback scheme `tablemaster25://auth-callback` was not in the
   allowlist and nothing told the app about the result.
2. **Password reset.** `POST /auth/v1/recover` was called **without** a
   `redirect_to`, so the recovery link also used Site URL. The player landed on a
   Supabase page (or an error), never on a form that could call
   `PUT /auth/v1/user`, so the password was never changed.

The fix has three parts, all in this repository:

| Part | Where |
| --- | --- |
| A branded HTTPS page that receives every callback and performs the real Supabase calls | this `web/` folder |
| Supabase URL Configuration + custom email templates that point at that page | §4 and §5 below |
| Android: `redirect_to` on recovery, a verification-pending state, resend, and token-free deep-link handling | `app/src/main/java/com/tablemaster25/app/data/remote/` |

---

## 2. How the page works (both supported GoTrue behaviours)

Supabase can hand the result back in two shapes. This site handles both, which is
why it keeps working if you change the flow type or self-host GoTrue.

**A. Redirect with a session (default, implicit flow).**
GoTrue verifies the token and 303-redirects to `redirect_to`:

```
https://<your-site>/#access_token=…&refresh_token=…&expires_in=3600&type=signup&sb=
https://<your-site>/#access_token=…&refresh_token=…&type=recovery&sb=
```

* `type=signup` → the session is validated with `GET /auth/v1/user` and page **(A)
  EMAIL VERIFIED SUCCESSFULLY** is shown.
* `type=recovery` → page **(C) RESET YOUR PASSWORD** is shown; submitting calls
  `PUT /auth/v1/user` with the new password, then shows the success page and a
  **BACK TO TABLE MASTER 25** button.

**B. Errors.** GoTrue redirects with `error_code` + `error_description` (fragment
for the implicit flow, query for PKCE). Page **(B)** shows a branded explanation
("This link has expired", "This link has already been used", …) plus the correct
next action: **REQUEST A NEW VERIFICATION EMAIL** (`POST /auth/v1/resend`
`{type:"signup",email}`) or **REQUEST A NEW RESET EMAIL** (`POST /auth/v1/recover`).

**C. A link that points straight at this site with a token hash.** If
`?token=<hash>&type=signup` (or `token_hash=`) ever reaches the site — for example
on a self-hosted GoTrue with custom `MAILER_URLPATHS` — the page calls
`POST /auth/v1/verify {type, token_hash}` itself and continues exactly as above.
GoTrue accepts **only** `token_hash` + `type` on that endpoint, so that is all the
site sends.

**Security behaviour (implemented, not just documented):**

* The URL is scrubbed with `history.replaceState` immediately, so tokens and hashes
  do not stay in the address bar, browser history or a `Referer` header.
* A token/hash/code can only be **consumed once per browser session**
  (`sessionStorage` fingerprints); Supabase itself also rejects reuse.
* The deep link back into the app carries **no tokens at all**:
  `tablemaster25://auth-callback?type=signup&verified=1`. The app signs the player
  in with their password afterwards — secrets never travel through a custom scheme.
* A recovery session survives an accidental page refresh inside the same tab only,
  and is deleted the moment the password is changed.
* Nothing is logged: the shipped JavaScript contains no `console.*` calls, and any
  JWT-looking string is redacted before it can reach the screen.
* `validateConfig` refuses to start if the configured key is not a public anon key
  (it decodes the JWT `role` claim), so a privileged key can never be shipped here
  by accident.

---

## 3. Configure the site (2 values)

Edit **`web/config.js`**:

```js
supabaseUrl: 'https://YOUR_PROJECT_REF.supabase.co',   // Project Settings → API → Project URL
supabaseAnonKey: 'eyJhbGci…',                          // Project Settings → API → anon public
```

or generate it in CI:

```bash
node web/scripts/write-config.mjs "$SUPABASE_URL" "$SUPABASE_ANON_KEY"
```

The script refuses a `service_role`-looking value. A URL that ends in `/rest/v1`
or `/auth/v1` is normalised automatically (the same PGRST125 trap the Android app
had). Until these two values are set, the page shows **"THIS PAGE IS NOT
CONFIGURED YET"** instead of pretending to work.

`minPasswordLength` must match Supabase → Authentication → Policies → *Minimum
password length* (GoTrue default 6, same as the app).

---

## 4. Supabase configuration (existing project — nothing new is created)

All of this is in the **existing** Supabase project. No new project, no new
database, no migration is required for authentication.

### 4.1 Authentication → URL Configuration

| Setting | Value |
| --- | --- |
| **Site URL** | `https://<your-deployed-site>` (the HTTPS origin from §6) |
| **Redirect URLs** | `https://<your-deployed-site>` |
| | `https://<your-deployed-site>/**` (wildcard entry, if the dashboard offers it) |
| | `tablemaster25://auth-callback` (**required** for Google/Facebook and for the app hand-off) |

Site URL must be an **HTTPS** origin you control. `localhost` values only work for
development and will send players to a dead end.

### 4.2 Authentication → Providers → Email

* **Enable Email provider**: ON
* **Confirm email**: **ON** (this is what makes the verification email — and this
  website — part of sign-up). Turning it OFF signs players in immediately with no
  email step.
* **Enable Email Confirmations**: ON
* **Enable Email Change Confirmation**: ON if you want `change-email.html`; OFF is
  fine otherwise.
* Keep "Enable Manual Linking" as it is; this site does not change it.

### 4.3 Authentication → Policies

* *Minimum password length*: `6` (matches the app and `config.js`).

### 4.4 SMTP (required for real delivery)

Supabase's built-in mailer is rate-limited (a few emails per hour) and is meant for
testing only. For production:

1. Create a free/cheap SMTP account (Resend, Brevo, Mailgun, Amazon SES, Postmark…).
2. Supabase → Project Settings → **Auth** → **SMTP Settings**: enable *Custom SMTP*
   and enter host, port (587 or 465), user, and the SMTP password.
3. Verify the sender domain (SPF/DKIM) with your provider so emails do not land in
   spam.

The SMTP password stays **inside the Supabase dashboard**. It is never added to
this repository, this website, GitHub Actions secrets, or the APK.

---

## 5. Custom email templates

Supabase → **Authentication → Email Templates**. Replace the body of each template
with the matching file and set the subject line. Each file is a **complete HTML
document** — paste all of it, from `<!doctype html>` to `</html>`:

| Dashboard template | File | Subject line |
| --- | --- | --- |
| **Confirm signup** | `web/email-templates/confirm-email.html` | `Confirm your TABLE MASTER 25 email address` |
| **Reset password** | `web/email-templates/reset-password.html` | `Reset your TABLE MASTER 25 password` |
| **Confirm email change** | `web/email-templates/change-email.html` | `Confirm your new TABLE MASTER 25 email address` |
| *Invite user* (optional) | reuse `confirm-email.html` | `You are invited to TABLE MASTER 25` |
| *Magic link* (optional, unused by the app) | — | `Sign in to TABLE MASTER 25` |

Full paste-in guide, variable reference, design rationale and troubleshooting:
[`web/email-templates/README.md`](email-templates/README.md).

See them rendered before you paste them:

```bash
cd web && npm run serve   # then open /email-preview
```

The preview substitutes sample values and disables the button, so nothing is sent.

Rules that were verified against the Supabase Auth source before writing them:

* Only real, supported variables are used: `{{ .ConfirmationURL }}`, `{{ .Email }}`,
  `{{ .NewEmail }}`. (Available but deliberately unused: `.SiteURL` — it is the
  Supabase project URL and must not be shown to players — plus `.Token`,
  `.TokenHash`, `.RedirectTo`, `.SendingTo`, `.Data`.)
* The emails are the reason the flow is branded: `{{ .ConfirmationURL }}` points at
  Supabase's `/auth/v1/verify`, which never renders a page — it validates the
  single-use token and 303-redirects to `redirect_to` (or Site URL), i.e. to this
  website. `web/tests/email-templates.test.mjs` simulates that whole chain.
* The button **must** use `{{ .ConfirmationURL }}`. Do not hand-build a URL from
  `.RedirectTo`: Supabase renders templates with `html/template` and generates the
  correct, single-use verification link itself.
* If you change *OTP expiry* in the dashboard, update the "valid for 24 hours"
  sentence in the templates (GoTrue's default is 86400 seconds = 24 hours).
* `npm run check` fails the build if a template uses an unsupported variable,
  exposes `.SiteURL`, or mentions `supabase.co` in visible HTML.

---

## 6. Deploy to a free HTTPS host

The site is static: upload the **contents of `web/`** (not the folder itself) so
that `index.html` sits at the domain root. Do not upload `web/tests/` or
`web/scripts/` — they are development files and are not needed at runtime
(uploading them is harmless, but they are excluded from the published asset scans).

**Recommended: Cloudflare Pages or Netlify (free, HTTPS, custom domain, root path).**

*Netlify*
1. app.netlify.com → **Add new site → Import an existing project** → pick this repo.
2. Build command: *(leave empty)* — Publish directory: `web`.
3. Before the first deploy, set `web/config.js` (or add a build command
   `node web/scripts/write-config.mjs "$SUPABASE_URL" "$SUPABASE_ANON_KEY"` with the
   two values stored as Netlify environment variables).
4. Deploy → copy the `https://<site>.netlify.app` URL.

*Cloudflare Pages*
1. dash.cloudflare.com → **Workers & Pages → Create → Pages → Connect to Git**.
2. Build command: *(empty)* · Output directory: `web`.
3. Deploy → copy the `https://<project>.pages.dev` URL.

*GitHub Pages (free, but the site lives under a sub-path)*
1. Repo → **Settings → Pages → Source: GitHub Actions** (or branch `main`, `/root`).
2. Because Pages serves project sites from `/<repo>/`, all asset paths in
   `index.html` are **relative**, so no change is needed.
3. Add a workflow that publishes `web/` with `actions/upload-pages-artifact`
   (`path: web`) + `actions/deploy-pages`.

*Any other static host* works the same way (Vercel, Render, Firebase Hosting,
S3+CloudFront). The only hard requirement is **HTTPS on a domain you control**.

### 6.1 After deploying — finish the loop

1. Put the deployed URL into Supabase → Authentication → URL Configuration
   (**Site URL** and **Redirect URLs**, §4.1).
2. Put the same URL into the Android build (`SUPABASE_AUTH_SITE_URL`, §7).
3. Paste the three email templates (§5).
4. Send yourself a test email from Supabase → Authentication → Email Templates →
   *Send test email*, click the button, and confirm the branded page appears.

> **Status: this site is not deployed yet.** It is committed here as a complete,
> deployment-ready website. Nothing below §6 has been executed against a live host,
> and the Supabase redirects cannot be changed without dashboard access, so no
> real email verification or password reset has been performed end to end. Do not
> treat the flows as live until the HTTPS origin exists and §6.1 is done.

---

## 7. Android build flag

The app sends the deployed URL as `redirect_to` when it requests a password reset,
so recovery emails land on the branded page even if Site URL is ever changed:

```
# gradle.properties, or a CI environment variable consumed by the Gradle build
SUPABASE_AUTH_SITE_URL=https://<your-deployed-site>
```

In GitHub Actions add a repository **variable or secret** named
`SUPABASE_AUTH_SITE_URL` and pass it to the build
(`./gradlew assembleDebug -PSUPABASE_AUTH_SITE_URL="$SUPABASE_AUTH_SITE_URL"`).
When it is empty the app simply omits `redirect_to` and Supabase uses Site URL —
which is why §4.1 matters most.

---

## 8. Local preview and tests

```bash
cd web
npm test      # 222 unit tests: redirect parsing, error mapping, rate limiting,
              # one-time-use guard, endpoint/body/header contracts, page planning,
              # email-template variables/branding/mobile layout/GoTrue redirect chain,
              # and app-vs-email copy consistency
npm run check # static security gate (secrets, template variables, asset paths)
npm run serve # http://localhost:4173 — prints a preview URL for every page
```

The preview server also renders the three email templates at `/email-preview`
(one page listing them, one page each), substituting sample values and disabling
the call-to-action button so nothing can be clicked. It is the quickest way to
review the branding before pasting them into the Supabase dashboard.

Preview mode (`?demo=pending|success|error|reset|reset-done|app|unconfigured`)
renders each page with sample data, is clearly banner-labelled, and makes **no**
Supabase requests. It is for design review only — it is not a functional test.

Functional tests against a real project need real credentials and a deployed
HTTPS origin; see `web/tests/README.md` for the manual end-to-end checklist.

---

## 9. Files

```
web/
├── index.html                     the single branded page (all four states)
├── config.js                      ← PUBLIC config: project URL + anon key
├── assets/css/styles.css          app-matching arcade/space theme
├── assets/img/logo.svg            mirrors the Android launcher icon
├── assets/js/auth-core.js         callback parsing, error map, scrubbing, guards
├── assets/js/auth-flow.js         which page/copy/actions a callback produces
├── assets/js/supabase-auth.js     the Supabase Auth REST client (fetch only)
├── assets/js/site.js              DOM controller
├── email-templates/               3 paste-ready Supabase email templates
│   └── README.md                  paste-in guide: slot, subject, variables, fixes
├── scripts/check-site.mjs         static security gate (CI)
├── scripts/email-preview.mjs      renders the templates with sample values
├── scripts/serve.mjs              zero-dependency preview server
├── scripts/write-config.mjs       CI-friendly config generator
└── tests/                         node --test unit + integrity tests
```
