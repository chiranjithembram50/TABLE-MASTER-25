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
  **RETURN TO TABLE MASTER 25** button.

**B. Errors.** GoTrue redirects with `error_code` + `error_description` (fragment
for the implicit flow, query for PKCE). Page **(B)** shows a branded explanation
("This link has expired", "This link has already been used", …) plus the correct
next action — and *which* action is correct depends on the flow the link came from.

GoTrue's `prepErrorRedirectURL()` writes only `error_code`, `error_description` and
`sb`; it **drops `type`**. A failed *reset* link is therefore byte-for-byte
indistinguishable from a failed *verification* link. This site solves that by
marking the request it makes:

```
redirect_to: https://<your-site>/?flow=recovery      ← header on POST /auth/v1/recover
https://<your-site>/?flow=recovery#error_code=otp_expired&error_description=…&sb=
```

`web/assets/js/auth-core.js → withRecoveryMarker()` (web) and
`AuthWebsite.recoveryRedirectTo()` (Android) attach it inside the client, so no
caller can forget it. It is safe: `IsRedirectURLValid()` compares only scheme,
host and port against Site URL, so any path/query on an allowlisted origin is
accepted, and the marker survives because `prepErrorRedirectURL()` rewrites the
query string only for the PKCE flow (this project uses the implicit flow — no
`code_challenge` is ever sent). It carries no token, no code and no personal data,
so it is deliberately excluded from the scrub list and survives a refresh.

`linkFlowContext()` then picks the page:

| Context | Detected from | Page **(B)** offers |
| --- | --- | --- |
| `recovery` | `?flow=recovery`, `type=recovery`, or `session_expired` / `session_not_found` | **REQUEST A NEW RESET EMAIL** only (`POST /auth/v1/recover`) |
| `signup` | `type=signup` | **REQUEST A NEW VERIFICATION EMAIL** only (`POST /auth/v1/resend`) |
| `unknown` | neither | both, reset first and resend as a secondary action, with an explanation |

This is the fix for "the new reset email never arrives": the old page offered
**REQUEST A NEW VERIFICATION EMAIL** for an expired *reset* link, and
`POST /auth/v1/resend {type:"signup"}` answers `200 {}` and sends **nothing at
all** for an address that is already confirmed. The player then waited for an
email that could never come.

A recovery link opened in a tab that no longer holds its session (another browser,
another device, or a closed tab) shows `planRecoverySessionLost()` instead of a
dead end. Nothing is written to the URL, so there is nothing to reuse, and
Supabase is not asked to do anything.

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

## 3. Configure the site (2 values) — already done for this project

**`web/config.js`** holds the real, public configuration for the existing
**TABLE-MASTER-25** Supabase project:

| Property | Value committed | Where it comes from |
| --- | --- | --- |
| `supabaseUrl` | `https://rezwxgyjnpwvcpredsfj.supabase.co` | Dashboard → Project Settings → General → *Project URL* |
| `supabaseAnonKey` | `sb_publishable_L2TWD8Z1YuVatUWLwBK0Kw_k8KQOlfR` | Dashboard → Project Settings → API Keys → **Publishable key** |
| `minPasswordLength` | `6` | Dashboard → Authentication → Policies → *Minimum password length* |

Both committed values are **public by design**. A Supabase publishable key (like
the legacy anon JWT) exists to be embedded in browser code; every privileged
operation stays behind Row Level Security and `is_current_user_admin()` in
`supabase/migrations`. The legacy anon JWT (which starts with `eyJ`) is accepted
too — `publicKeyKind()` in `auth-core.js` classifies either.

What must **never** be committed here, and is blocked by CI if it is:

* the secret key (`sb_secret_…`) or the legacy `service_role` JWT
* the database password / connection string, SMTP credentials
* Google or Facebook client secrets, or any player access token

`web/scripts/check-site.mjs` fails the build on any of those, and `validateConfig()`
refuses to start the page if it is handed a privileged key. A URL that ends in
`/rest/v1` or `/auth/v1` is normalised automatically (the same PGRST125 trap the
Android app had).

To rotate the key or point the site at another project:

```bash
cd web
npm run configure -- "https://<project-ref>.supabase.co" "sb_publishable_..."
npm run check:live        # read-only probes against the live project
```

`write-config.mjs` rejects a secret key and is idempotent. `check-live-config.mjs`
calls `GET /auth/v1/health`, `GET /auth/v1/settings` (does the project accept the
published key?) and `POST /auth/v1/verify` with an invalid token hash (it must be
refused). It creates no user, sends no email, and never prints the key.

> Until both values are set the page shows **"THIS PAGE IS NOT CONFIGURED YET"**.
> That is exactly what the deployed site showed while `config.js` still shipped the
> `REPLACE_WITH_…` placeholders; `web/tests/site-config.test.mjs` pins the
> regression so it cannot come back.

---

## 4. Supabase configuration (existing project — nothing new is created)

All of this is in the **existing** Supabase project. No new project, no new
database, no migration is required for authentication.

**Read back from the live project (`rezwxgyjnpwvcpredsfj`, region ap-northeast-1,
status ACTIVE_HEALTHY) — these are already correct and needed no change:**

| Setting | Live value | Needed by |
| --- | --- | --- |
| *Site URL* | `https://table-master-25-auth.pages.dev` | where `/auth/v1/verify` redirects when `redirect_to` is absent |
| *Redirect URLs* | `https://table-master-25-auth.pages.dev`, `tablemaster25://auth-callback` | the website **and** the app hand-off / OAuth |
| *Enable Email provider* | ON | sign-up and recovery by email |
| *Confirm email* (`mailer_autoconfirm`) | OFF ⇒ confirmation email **required** | the whole verification flow |
| *Minimum password length* | `6` | matches `config.js` and the app |
| *OTP expiry* (`mailer_otp_exp`) | `3600` s = **1 hour** | the email copy says "valid for 1 hour" |
| *Secure email change* | ON | both addresses must confirm (`change-email.html`) |
| Custom SMTP | configured (Gmail, port 587, sender "TABLE MASTER 25") | real delivery instead of the rate-limited built-in mailer |
| Google / Facebook providers | **OFF** (no client IDs) | the app's OAuth code is untouched, but social sign-in stays unavailable until credentials are added |
| *Email Templates* | still the **Supabase defaults** | the branded templates in §5 must be pasted in by hand |

The subsections below document each setting for future reference; nothing in them
needs changing today except the email templates (§5).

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
this repository, this website, GitHub Actions secrets, or the APK. Neither the
host, the port nor the sending address is committed here — they are configuration,
not code.

### 4.5 Email rate limits — read this before concluding "the email never arrived"

Three independent limits apply to a password reset request, and the second one is
the reason a re-request can look like it silently failed:

| Limit | This project's value | Effect |
| --- | --- | --- |
| `rate_limit_email_sent` | 30 per hour, per IP | `429 over_request_rate_limit` |
| `smtp_max_frequency` | **60 seconds, per user** | `429 over_email_send_rate_limit`. GoTrue calls `validateSentWithinFrequencyLimit(user.RecoverySentAt, …)` **before** sending and persists `recovery_sent_at` afterwards, so a second request for the same address inside one minute is refused and **no email is sent**. |
| `mailer_otp_exp` | 3600 s (1 hour) | after that the link is genuinely expired — `error_code=otp_expired` |

What the website and the app do about it:

* A 429 is surfaced with the server's own explanation (`failure.detail` carries the
  exact wait time) instead of being flattened into a generic error.
* The confirmation notice tells the player the truth: open the **newest** email,
  older links stop working, and nothing arrives within a minute of a previous
  request.
* The client-side limiter (`resendCooldownMs: 60000`, `resendHourlyLimit: 5` in
  `config.js`) matches the server's 60 s window, so the usual case is caught
  before a request is even made.
* **No email is ever sent automatically.** Every send follows an explicit tap, and
  a failed link offers one request button — never a loop.

Two behaviours that look like bugs but are Supabase working as designed:

* `POST /auth/v1/recover` for an address with **no account** answers `200 {}` and
  sends nothing (anti-enumeration). The app therefore says "*if* this address has
  an account, an email is on its way" and never claims the account exists.
* `POST /auth/v1/resend {type:"signup"}` for an address that is **already
  confirmed** also answers `200 {}` and sends nothing. This is why a failed reset
  link must never offer "request a new verification email" — see §2 **B**.

To check what actually happened for a given address, Supabase → **Authentication →
Logs** shows the send attempt and its refusal reason; `auth.users.recovery_sent_at`
shows when the last recovery email went out. Neither requires any change here.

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
* The templates say the button is "valid for 1 hour" because this project's
  *Authentication → OTP expiry* is **3600 seconds**. GoTrue's default is 86400 s
  (24 hours); if you change the setting, update that sentence in all three files.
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

*Cloudflare Pages* — **this is how the site is actually deployed**
1. dash.cloudflare.com → **Workers & Pages → Create → Pages → Connect to Git**.
2. Build command: *(empty)* · Output directory: **`web`** · Framework preset: *None*.
   There is no build step: the site is plain HTML/CSS/ES modules, so Pages publishes
   `web/` as-is and `index.html` lands at the domain root.
3. Production branch: **`arena/dbf0ce98-table-master-25`**. Verified two ways — the
   live origin serves files that exist only on that branch
   (`/email-templates/README.md`), and `main` contains no `web/` folder at all, so
   it cannot be the source of the deployment.
4. Live URL: **https://table-master-25-auth.pages.dev**. Every push to the
   production branch redeploys automatically (about a minute). Watch it under
   Pages → *table-master-25-auth* → **Deployments**; the commit SHA is shown there.
5. Because `config.js` is committed with the real public values, **no Cloudflare
   environment variables are needed**. If you would rather keep the key out of Git,
   set build command `npm run configure -- "$SUPABASE_URL" "$SUPABASE_PUBLIC_KEY"`
   with both as Pages environment variables and commit the placeholder version
   instead — but then the static gate must be told to accept placeholders.
6. Direct upload (no Git) also works:
   `npx wrangler pages deploy web --project-name=table-master-25-auth`.

*GitHub Pages (free, but the site lives under a sub-path)*
1. Repo → **Settings → Pages → Source: GitHub Actions** (or branch `main`, `/root`).
2. Because Pages serves project sites from `/<repo>/`, all asset paths in
   `index.html` are **relative**, so no change is needed.
3. Add a workflow that publishes `web/` with `actions/upload-pages-artifact`
   (`path: web`) + `actions/deploy-pages`.

*Any other static host* works the same way (Vercel, Render, Firebase Hosting,
S3+CloudFront). The only hard requirement is **HTTPS on a domain you control**.

### 6.1 Redeploying after a configuration change (read this if the live site still shows the old config)

A push to the production branch is what makes Cloudflare Pages rebuild. Verified on
2026-12-05: after the real configuration was committed, the live origin still served
the **placeholder** `config.js` more than ten minutes later, which means that
project is not rebuilding from this branch automatically. Check these in order:

1. **Is a build running?** Cloudflare dashboard → *Workers & Pages* →
   **table-master-25-auth** → **Deployments**. A static build takes under a minute;
   the commit SHA and branch are listed per deployment. If the newest deployment is
   an older commit, the Git connection is not on this branch.
2. **Which branch is production?** → **Settings → Builds & deployments → Production
   branch**. It must be `arena/dbf0ce98-table-master-25` (the branch that contains
   `web/`; `main` has no `web/` folder at all, so it cannot be the source). Change it
   there if needed, then push again or press **Retry deployment**.
3. **Is it a direct-upload project instead?** If the project was created with
   *Upload assets* / `wrangler pages deploy`, Git pushes never deploy anything.
   Redeploy from a machine with Cloudflare access:

   ```bash
   npm i -g wrangler          # or: npx wrangler
   wrangler login             # browser auth; never paste an API token into this repo
   wrangler pages deploy web --project-name=table-master-25-auth
   ```

   Upload the **contents of `web/`** so `index.html` sits at the domain root.
4. **Build settings** must stay: Build command *(empty)* · Output directory `web` ·
   Framework preset *None*. A build command such as `npm run build` fails here —
   there is no root `package.json` and nothing to compile — and Cloudflare keeps
   serving the last successful deployment when a build fails, which looks exactly
   like "my change did not go live".
5. **Confirm it worked** (a cache-buster avoids a stale edge copy):

   ```bash
   curl -s "https://table-master-25-auth.pages.dev/config.js?v=$(date +%s)" | grep supabaseUrl
   # expected: supabaseUrl: 'https://rezwxgyjnpwvcpredsfj.supabase.co',
   ```

   Then open <https://table-master-25-auth.pages.dev> — the verification-pending
   page must appear, **not** "THIS PAGE IS NOT CONFIGURED YET".

### 6.2 After deploying — finish the loop

1. Put the deployed URL into Supabase → Authentication → URL Configuration
   (**Site URL** and **Redirect URLs**, §4.1).
2. Put the same URL into the Android build (`SUPABASE_AUTH_SITE_URL`, §7).
3. Paste the three email templates (§5).
4. Send yourself a test email from Supabase → Authentication → Email Templates →
   *Send test email*, click the button, and confirm the branded page appears.

> **Status: deployed and configured; end-to-end email flows not yet proven.**
> The site is live at <https://table-master-25-auth.pages.dev>, `web/config.js`
> points at the real project with its public publishable key, and Supabase's Site
> URL / Redirect URLs already name that origin plus `tablemaster25://auth-callback`.
> What has **not** been done: the three branded email templates are still the
> Supabase defaults (§5 — the connector API cannot write them, so they must be
> pasted in the dashboard), and **no real verification or password-reset email has
> been sent or clicked**. Until §6.2 steps 3–4 are completed with an actual inbox,
> treat email verification and password reset as *unverified*, even though every
> automated and simulated check passes.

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
npm test      # 291 unit tests: redirect parsing, error mapping, rate limiting,
              # one-time-use guard, endpoint/body/header contracts, page planning,
              # email-template variables/branding/mobile layout/GoTrue redirect chain,
              # and app-vs-email copy consistency
npm run check # static security gate (secrets, public-key rules, template variables)
npm run check:live         # read-only probes against the LIVE Supabase project
npm run check:live:offline # same, but local validation only (no network)
npm run configure -- "<project url>" "<public key>"   # rewrite web/config.js
npm run serve # http://localhost:4173 — prints a preview URL for every page
```

The preview server also renders the three email templates at `/email-preview`
(one page listing them, one page each), substituting sample values and disabling
the call-to-action button so nothing can be clicked. It is the quickest way to
review the branding before pasting them into the Supabase dashboard.

Preview mode (`?demo=pending|success|error|reset|reset-done|reset-error|app|unconfigured`)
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
├── scripts/check-live-config.mjs  verifies the public config against the live project
├── scripts/check-site.mjs         static security gate (CI)
├── scripts/email-preview.mjs      renders the templates with sample values
├── scripts/serve.mjs              zero-dependency preview server
├── scripts/write-config.mjs       CI-friendly config generator
└── tests/                         node --test unit, integrity, config + render tests
```
