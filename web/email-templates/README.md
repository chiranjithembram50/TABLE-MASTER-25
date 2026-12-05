# Supabase email templates — paste-in guide

Three complete, mobile-friendly HTML emails with TABLE MASTER 25 branding. They
contain **no** Supabase project URL, no keys and no backend details in the text a
player reads.

## Which file goes where

| # | File in this folder | Supabase dashboard slot (Authentication → Email Templates) | Subject line to paste | Button text |
| - | --- | --- | --- | --- |
| 1 | `confirm-email.html` | **Confirm signup** | `Confirm your TABLE MASTER 25 email address` | VERIFY MY EMAIL |
| 2 | `reset-password.html` | **Reset password** | `Reset your TABLE MASTER 25 password` | RESET MY PASSWORD |
| 3 | `change-email.html` | **Confirm email change** | `Confirm your new TABLE MASTER 25 email address` | CONFIRM NEW EMAIL |

Optional slots you can leave at Supabase's defaults (the app never triggers them):
*Invite user*, *Magic Link*, *Reauthentication*, and the notification-only emails
(password changed, email changed, phone changed, MFA enrolled). If you want them
branded too, reuse `confirm-email.html`'s header/footer and change the copy — the
variable list for each type is in the comment block at the top of every file.

## Step-by-step (about 5 minutes, no code changes)

1. **Preview them first** (optional but recommended):
   ```bash
   cd web && npm run serve
   ```
   then open `/email-preview` — it renders all three with sample values and a
   disabled button, so you can see exactly what players will get.
2. Open your **existing** Supabase project → **Authentication** → **Email Templates**.
3. Select the **Confirm signup** tab.
   - *Subject*: `Confirm your TABLE MASTER 25 email address`
   - *Body*: select all of the existing content, delete it, and paste the **entire
     contents of `confirm-email.html`** (it is a full HTML document — paste all of
     it, from `<!doctype html>` to `</html>`).
   - Click **Save changes**.
4. Select the **Reset password** tab and repeat with `reset-password.html` and its
   subject line. Save.
5. Select the **Confirm email change** tab and repeat with `change-email.html` and
   its subject line. Save.
6. Check the two settings the links depend on (**Authentication → URL Configuration**):
   - **Site URL** = `https://<your-deployed-verification-site>`
   - **Redirect URLs** = the same origin **plus** `tablemaster25://auth-callback`
7. Check **Authentication → Providers → Email**: *Enable Email provider* ON and
   **Confirm email** ON (otherwise no verification email is sent at all).
8. Use **Send test email** on the Confirm signup tab (or register a throwaway
   account from the app) and click the button. You must land on the branded
   TABLE MASTER 25 page — never on a Supabase page.

## Why the button works (and where it points)

Each file uses exactly one link: `{{ .ConfirmationURL }}`. Supabase generates it as

```
https://<your-project>.supabase.co/auth/v1/verify?token=<hash>&type=<signup|recovery|email_change>&redirect_to=<your website>
```

That endpoint never renders a page: it validates the single-use token and answers
with an **HTTP 303 redirect** to `redirect_to` (or to **Site URL** when
`redirect_to` is missing or not allowlisted). The player therefore lands on your
website, which:

- `type=signup` / `email_change` → validates the returned session with
  `GET /auth/v1/user` → **EMAIL VERIFIED SUCCESSFULLY** → *OPEN TABLE MASTER 25*
  (token-free deep link `tablemaster25://auth-callback?type=signup&verified=1`).
- `type=recovery` → **RESET YOUR PASSWORD** form → `PUT /auth/v1/user` →
  **PASSWORD RESET SUCCESSFUL** → *RETURN TO TABLE MASTER 25*
  (`tablemaster25://auth-callback?type=recovery&completed=1`).
- expired / already-used / invalid token → branded error page whose actions
  depend on which flow the link came from: a **RESET** link offers only
  **REQUEST A NEW RESET EMAIL** (`POST /auth/v1/recover`), a **SIGNUP** link
  offers only **REQUEST A NEW VERIFICATION EMAIL** (`POST /auth/v1/resend`), and
  an unmarked link offers both.

  This matters because GoTrue's `prepErrorRedirectURL()` writes only
  `error_code`, `error_description` and `sb` — it **drops `type`** — so a failed
  reset link is otherwise indistinguishable from a failed verification link.
  Offering the wrong one is not just confusing: `POST /auth/v1/resend` with
  `type=signup` answers `200 {}` and sends **no email at all** for an address
  that is already confirmed, which is exactly the "the new reset email never
  arrives" symptom. The website therefore appends `?flow=recovery` to the
  `redirect_to` it sends with every recovery request, and that marker survives
  both the success and the failure redirect.

**Never hand-build the link** from `{{ .RedirectTo }}` or `{{ .TokenHash }}`:
Supabase renders templates with Go's `html/template`, which escapes and normalises
`{{ .ConfirmationURL }}` correctly, and the generated link is the one that carries
the single-use token hash.

## Variables used (all real — nothing invented)

| Variable | Used in | Meaning |
| --- | --- | --- |
| `{{ .ConfirmationURL }}` | all three | the single-use verification / recovery link |
| `{{ .Email }}` | all three | the account address |
| `{{ .NewEmail }}` | `change-email.html` | the address being switched to |

Available but deliberately **not** used: `{{ .SiteURL }}` (that is the Supabase
external/project URL — showing it would expose backend detail to players),
`{{ .Token }}` and `{{ .TokenHash }}` (raw secrets — the app has no OTP entry
field, so printing them would only invite phishing), `{{ .RedirectTo }}`,
`{{ .SendingTo }}`, `{{ .Data }}`.

`npm run check` fails the build if a template uses an unsupported variable, renders
`{{ .SiteURL }}`, or mentions `supabase.co` outside a comment.

## Design constraints (why it looks like this)

- **No images.** Remote images are blocked by default in Gmail/Outlook and there is
  no public image host yet, so the MATHY mascot logo is built from table cells using
  the exact launcher-icon colours (`#4CC9F0` head, `#0D132B` visor, `#06D6A0` eyes,
  `#FFD166` smile). It degrades to clean squares in Outlook desktop.
  Optional upgrade after deploying: host a PNG of `web/assets/img/logo.svg` and
  replace the mascot table with
  `<img src="https://<your-site>/assets/img/logo.png" width="44" height="44" alt="TABLE MASTER 25" style="display:block;border:0;border-radius:12px;">`.
- **No scripts, no web fonts, no external CSS** — everything important is inline,
  because Gmail and Outlook strip `<style>` blocks and `<script>`.
- **Fluid 100% table + 560px card** with a `max-width:600px` media query, a
  full-width button on phones, 16px×38px button padding (thumb target), and no text
  below 11px.
- **Light colour-scheme pinned** (`color-scheme`/`supported-color-schemes`) so dark
  mode clients do not invert the brand colours.
- Copy states the link **works once** and is **valid for 1 hour**, because this
  project's *Authentication → OTP expiry* is **3600 seconds** (GoTrue's default is
  86400 s = 24 hours). If you change the setting, update that sentence in all three
  files and the pinned assertions in `tests/email-templates.test.mjs` /
  `tests/site-integrity.test.mjs`.

## Security rules for these files

- Never add a `service_role` key, an SMTP password, an OAuth client secret, a
  database connection string or the project reference to a template — emails are
  stored in the dashboard and delivered to players' inboxes.
- Never print `{{ .Token }}` / `{{ .TokenHash }}` in the body.
- Never link directly to `tablemaster25://` from an email: most mail clients block
  custom schemes, and the website is what issues the (token-free) deep link.
- Keep the anti-phishing footer line ("We never ask for your password, a
  verification code, or any secret key by email.").

## If something goes wrong

| Symptom | Cause | Fix |
| --- | --- | --- |
| Button lands on a Supabase page or a JSON/404 | **Site URL** is still the project URL or a localhost value, and `redirect_to` is not allowlisted | Set Site URL to the deployed HTTPS origin and add that origin to Redirect URLs |
| Button lands on the site but shows *THIS LINK HAS EXPIRED* | the link is older than the OTP expiry, or was already clicked | tap **REQUEST A NEW VERIFICATION EMAIL** / **REQUEST A NEW RESET EMAIL**; open the newest email |
| No email arrives at all | *Confirm email* is OFF, or the built-in SMTP quota is exhausted | enable **Confirm email**; configure custom SMTP (Project Settings → Auth → SMTP) |
| Email arrives in spam | no SPF/DKIM on the sending domain | verify the sender domain with your SMTP provider |
| Template shows `{{ .SomethingElse }}` literally | a variable that Supabase does not provide for that email type | use only the variables in the table above |
| Layout broken in Outlook desktop | expected: `border-radius` is ignored there | cosmetic only; structure and links still work |
