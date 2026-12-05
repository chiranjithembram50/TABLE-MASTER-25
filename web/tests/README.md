# Testing the account verification flows

Two clearly separated layers. **Never present a simulated result as a real one.**

---

## Layer 1 — automated, runs in CI, no credentials needed

```bash
cd web
npm test      # node --test tests/**/*.test.mjs
npm run check # static security gate
```

| File | What it proves |
| --- | --- |
| `auth-core.test.mjs` | Real GoTrue callback shapes are parsed correctly (implicit-flow session in the fragment, PKCE `?code=`, `error_code`/`error_description` in query *and* fragment, `?token=<hash>` links, token-free app notices). Error codes map to branded copy with the right next action. URLs are scrubbed — but the `?flow=recovery` marker deliberately survives scrubbing and refresh, because it carries no token, no code and no personal data. A token can only be consumed once. Rate limiting works. Password rules match the app. Project URLs with `/rest/v1` are normalised. Deep links contain no tokens. A privileged key is rejected. |
| `auth-flow.test.mjs` | Every callback produces the right page: (A) success, (B) error, (C) reset, (D) pending — with the exact headings and messages from the brief, and with valid actions only. A failed link is classified by flow (`linkFlowContext`): a **reset** link offers only a new reset email, a **signup** link only a new verification email, an unmarked link both, and a replayed link is classified the same way. A valid recovery link yields exactly two fields and one button. |
| `reset-form.test.mjs` | **The reset form a player actually submits.** Boots the real `site.js`, fills both fields and fires the form's `submit` event up to three times in one tick: proves the double-submit guard sends exactly **one** `PUT /auth/v1/user` with `{password}` and the recovery `Bearer` token, that a refresh after success still shows the success page, that a server refusal keeps the session and re-shows the form with the reason inline, that a server-expired session is explained as a new-link problem, that mismatched or too-short passwords never reach Supabase, and that an expired reset link offers only **REQUEST A NEW RESET EMAIL**. |
| `supabase-auth.test.mjs` | Exact endpoints, methods, headers (`apikey`, `Authorization`, `redirect_to` **as a header**) and bodies (`{type, token_hash}` only on `/verify`, `{type:"signup",email}` on `/resend`, `{email}` on `/recover`, `{password}` on `PUT /user`). Error mapping for expired / already-used / weak-password / session-expired / rate-limited / 500 / offline / timeout. Refuses to run unconfigured. |
| `site-integrity.test.mjs` | Branding, no Supabase naming in player-visible text, relative asset paths, app palette, logo colours match the launcher icon, preview mode cannot call Supabase, email templates use only supported variables and never expose `.SiteURL`, documentation covers every required configuration step, and the shipped `config.js` holds a real project URL with a **public** key. |
| `site-config.test.mjs` | The production configuration itself: it points at project `rezwxgyjnpwvcpredsfj`, passes `validateConfig()`, is accepted by the auth client, sends `apikey` = the public key and `Authorization` = the player's token, builds every endpoint once, matches the Android app's password rule and deep link, and refuses to let `write-config.mjs` publish a secret key. This is the regression suite for the "THIS PAGE IS NOT CONFIGURED YET" incident. |
| `site-render.test.mjs` | Boots the real `site.js` in a DOM stub and asserts what a player sees on every page, that tokens are scrubbed from the address bar, that session storage keeps only an irreversible fingerprint, and — since the config is now real — that the rendered page would call `https://rezwxgyjnpwvcpredsfj.supabase.co/auth/v1/user`. It also renders the `?demo=reset-error` page, which reproduces the redirect GoTrue really sends for a failed reset link. The stub's recording `fetch` means **no test ever touches the network**. |
| `email-templates.test.mjs` | The three Supabase email templates: supported variables only, `{{ .ConfirmationURL }}` exactly once, branding/colours, mobile layout, no backend leakage, the simulated GoTrue 303 redirect chain landing on this site, and every button label quoted in an email existing verbatim in the app. |

These are **simulated** tests: a fake `fetch` records what the browser would send.
They prove the client-side contract, not that Supabase accepted a real request.

---

## Layer 1.5 — live, read-only, changes nothing

```bash
cd web
npm run check:live           # probes the real project (needs internet)
npm run check:live:offline   # local validation only
```

`scripts/check-live-config.mjs` is the one check that talks to the actual Supabase
project. It performs **local validation** first (is `config.js` usable, is the key
public, are the endpoints well formed), then three requests that cannot change
anything:

| Request | Proves |
| --- | --- |
| `GET /auth/v1/health` | the project is reachable |
| `GET /auth/v1/settings` | the **published public key is accepted** by the project |
| `POST /auth/v1/verify` with an invalid 56-char token hash | the auth API answers this site and correctly refuses a bad token |

No user is created, no email is sent, no password is touched, and the key is never
printed. Exit `0` = valid and accepted, `1` = rejected/invalid (CI fails),
`2` = the project could not be reached (CI warns only). CI runs it on every push.

This still is **not** an end-to-end proof: only Layer 2 below shows that a real
email arrives and a real link completes the flow.

---

## Layer 2 — real end-to-end tests (need a deployed HTTPS site + dashboard access)

Prerequisites — current status of each:

| Prerequisite | Status |
| --- | --- |
| Site configured (`web/config.js` → project `rezwxgyjnpwvcpredsfj` + public publishable key) | ✅ done |
| Site deployed over HTTPS | ✅ done — <https://table-master-25-auth.pages.dev> |
| Supabase *Site URL* / *Redirect URLs* include that origin and `tablemaster25://auth-callback` | ✅ done (read back from the project) |
| Email provider ON, **Confirm email** required, minimum password 6, custom SMTP | ✅ done |
| Branded email templates pasted into the dashboard | ⬜ **still the Supabase defaults** — §5 of `web/README.md` |
| APK built with `SUPABASE_URL` / `SUPABASE_ANON_KEY` / `SUPABASE_AUTH_SITE_URL` | ⬜ set `SUPABASE_AUTH_SITE_URL=https://table-master-25-auth.pages.dev` (the repo secret is not readable from here) |
| Two throwaway email addresses | ⬜ yours |

Until the templates are pasted, the emails players receive are Supabase's plain
default ones — the links still land on the branded site (Site URL and Redirect URLs
are correct), but the inbox copy is not TABLE MASTER 25 branded.

### 2.1 New account → verification → sign in

| # | Step | Expected result |
| --- | --- | --- |
| 1 | App → Profile & Settings → Cloud Account & Sync → **CREATE YOUR ACCOUNT** with a fresh email | "Account created successfully. Please verify your email before signing in." + verification-pending panel. The account is **not** shown as signed in. |
| 2 | Open the inbox | Email subject: *Confirm your TABLE MASTER 25 email address*. TABLE MASTER 25 branding, no Supabase URL in the visible text, one **VERIFY MY EMAIL** button. |
| 3 | Tap the button on a phone | The branded page opens; no Supabase-branded page appears at any point. |
| 4 | Wait for the result | Page **(A)**: green check, **EMAIL VERIFIED SUCCESSFULLY**, the required message, **OPEN TABLE MASTER 25**. The address bar shows no `access_token`/`refresh_token`. |
| 5 | Tap **OPEN TABLE MASTER 25** | The app opens on Profile & Settings → Cloud Account & Sync and reports that the email is verified. |
| 6 | **Sign In** with the same email + password | "Signed in as … Cloud sync is now active." |
| 7 | Kill and reopen the app | Still signed in (session restored / silently refreshed). |
| 8 | Tap the same email link again | Page **(B)**: "THIS LINK HAS ALREADY BEEN USED" + a **REQUEST A NEW VERIFICATION EMAIL** button. |
| 9 | Wait for the link to expire — this project's *OTP expiry* is 3600 s (1 hour); lower it to 60 s in the dashboard first to test quickly — and tap it | Page **(B)**: "THIS LINK HAS EXPIRED". |
| 10 | Registration screen → **Resend Verification Email** twice quickly | Second tap is blocked with a countdown ("Please wait N seconds…"), and Supabase's own hourly limit is never hit. |
| 11 | Register the same email again | "This email is already registered. Use Sign In instead, or tap Reset Password." |

### 2.2 Forgot password → reset → sign in

Steps 3–6, 8 and 9 of this table are **also automated** in Layer 1
(`reset-form.test.mjs`, `auth-flow.test.mjs`) against a scripted `fetch`, so a
regression in the form, the double-submit guard, the error pages or the flow
classification fails CI. What only a real run can prove is what Layer 1 cannot
reach: that Supabase **accepts** the request, that the email **arrives**, that the
deep link **opens the installed app**, and that the new password really signs in
on a device while the old one is rejected.

| # | Step | Expected result |
| --- | --- | --- |
| 1 | App → Profile & Settings → Cloud Account & Sync → **Reset Password** with the verified email | "Password reset link sent to …" |
| 2 | Open the inbox | Subject: *Reset your TABLE MASTER 25 password*, one **RESET MY PASSWORD** button. |
| 3 | Tap the button | Page **(C)**: **RESET YOUR PASSWORD**, New Password + Confirm New Password, both with SHOW/HIDE toggles. |
| 4 | Type mismatching passwords → **RESET PASSWORD** | Inline "Passwords do not match." No request is sent. |
| 5 | Type a 3-character password | Inline "Password must be at least 6 characters (currently 3)." |
| 6 | Type a matching, strong password → **RESET PASSWORD** | Success page: **PASSWORD RESET SUCCESSFUL** + **RETURN TO TABLE MASTER 25**. |
| 7 | Tap **RETURN TO TABLE MASTER 25** | The app opens; sign in with the **new** password succeeds, the old password fails. |
| 8 | Reload the reset page / tap the email link again | "THIS RESET LINK HAS EXPIRED" or "already been used" — never a second password change. |
| 9 | Repeat steps 1–3 twice within a minute | The third request is rate limited with a clear message, both client-side and by Supabase. |
| 10 | Airplane mode → tap **RESET PASSWORD** | "No internet connection" style error, password unchanged, retry works. |
| 11 | Request a reset for an email that has no account | The app reports the link was sent (GoTrue answers `200 {}` for unknown emails to prevent enumeration) and no email arrives. |

### 2.3 Regression (must not change)

Google sign-in, Facebook sign-in, admin login + Admin Portal, player-name
onboarding, offline gameplay with no account, cloud sync of XP/coins/achievements,
existing local progress, multiplayer/friends screens, theme and navigation.

### 2.4 Security checks

* `npm run check` passes (no secrets, no unsupported template variables).
* `git grep -n "service_role\|SUPABASE_SERVICE" -- web app/src/main` returns nothing
  but the deny-list guards.
* After a successful verification, the browser history entry contains no token.
* The APK contains no secret: only `SUPABASE_URL` + the anon key from CI.
* The deep link `tablemaster25://auth-callback?type=signup&verified=1` contains no
  token, and the app never trusts it as a session: it only reports that the address
  was verified and asks the player to Sign In.

### Recording results

For every run write down: date, APK build (commit SHA), site URL, whether real SMTP
was used, and pass/fail per row. Rows that could not be executed (no dashboard
access, no deployed origin, no provider credentials) must be reported as
**not executed** — not as passed.
