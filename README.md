# TABLE MASTER 25

**PLAY • THINK • SOLVE • UNLOCK • MASTER**

TABLE MASTER 25 is a production-quality native Android multiplication-learning game built with **Kotlin**, **Jetpack Compose**, **Material 3**, **Room Database**, and **Supabase** (Auth, PostgreSQL, Row Level Security, RPC anti-cheat, and Realtime multiplayer), automatically compiled into downloadable APKs via **GitHub Actions** — no local Android Studio installation required.

---

## Core Features

1. **Animated Robot Mascot — MATHY**: Custom animated Canvas mascot with expressive moods, blinking LED eyes, skin customization, mental-math breakdown hints, celebrations, and encouraging guidance.
2. **Complete Table Learning System (1 to 25)**:
   - 5 structured levels (1–5, 6–10, 11–15, 16–20, 21–25).
   - Reference charts up to `×10` and `×20`, Android Text-to-Speech read-aloud, and interactive visual array grids.
   - 5 Mastery Stages per table: Basic Practice, Random Order, Reverse & Division, Timed Speed Drill, and Final Mastery Exam (`>= 90%`).
   - **Spaced Repetition Scheduler**: Mastered tables automatically re-enter revision windows (`1d → 3d → 7d → 14d → 30d`).
3. **9 Complete Playable Game Modes**:
   - **Balloon Pop**, **Treasure Hunt**, **Math Racing**, **Monster Boss Battle**, **Speak & Solve** (TTS + Voice Recognition + Keypad fallback), **Memory Match**, **5s Speed Challenge**, **Survival Mode**, and **Reverse Challenge** (`144 = ? × ?`).
4. **Daily Mandatory Learning System**:
   - Configurable daily target (10 / 20 / 30 questions), Easy/Medium/Hard/Smart-Revision mix, Daily Spin Wheel, Weekly Mystery Box, Daily Challenge Calendar, Rest Days, Weekly & Monthly Exams, and WorkManager reminders.
5. **MATH TO UNLOCK (Optional Phone App Challenge)**:
   - Uses `UsageStatsManager` (`PACKAGE_USAGE_STATS`) and `SYSTEM_ALERT_WINDOW` with clear Play-compliant disclosures.
   - Never blocks emergency dialers, telecom, system settings, or disabling the guard, and includes a one-tap **Emergency Override**.
6. **Online Multiplayer & Leaderboards (Supabase)**:
   - Quick Match (`1v1`), Private Friend Rooms & shareable `tablemaster25://room/CODE` links, Group Battles (4/8/10 players), Tournaments, and Multi-tab Leaderboards.
   - Server-authoritative answer validation via PostgreSQL RPC (`submit_match_answer`), anti-cheat timing checks, duplicate-submission constraints, and strict RLS.
   - Transparently offers clearly labeled **Practice vs AI Bot** when offline or unconfigured — never simulates fake human players.
7. **Smart Learning AI, Parent Dashboard & Localization**:
   - Weak-table & slow-response detection, personalized revision generator, dynamic Learning Certificate, PIN-gated Parent Dashboard (default PIN `1234`), and **English**, **বাংলা (Bengali)**, and **हिन्दी (Hindi)** localization.

---

## Download & Install APK (No Android Studio Required)

1. Open the repository on GitHub and click the **Actions** tab.
2. Select the latest successful **Android Debug & CI Build** workflow run.
3. Under **Artifacts**, download **`TABLE-MASTER-25-Debug-APK`** (unzip it to get `app-debug.apk`).
4. Transfer `app-debug.apk` to your Android phone (Android 8.0+ / API 26+) and tap to install (enable *Install unknown apps* if prompted).

---

## Supabase Backend Setup

See [supabase/SETUP.md](supabase/SETUP.md) and run the SQL migrations in order:
1. `supabase/migrations/001_initial_schema.sql`
2. `supabase/migrations/002_rls_and_functions.sql`
3. `supabase/migrations/003_seed_data.sql`
4. `supabase/migrations/004_scalability_optimization.sql`
5. `supabase/migrations/005_admin_monitoring.sql` (admin role, backend-verified admin check, dashboard metrics RPC, telemetry)
6. `supabase/migrations/006_fix_room_code_gen_random_bytes.sql` (room codes call `extensions.gen_random_bytes` — fixes **Create & Share Room** failing with `function gen_random_bytes(integer) does not exist`)
7. `supabase/migrations/007_grant_reads_for_private_room_flow.sql` (`SELECT` on `multiplayer_players` + `user_profiles` for signed-in players, so the room lobby loads)
8. `supabase/migrations/008_server_authoritative_match_start.sql` (server-authoritative match start: `game_mode`, `balloon_speed`, `starts_at`, `player_state`, `result_reason`, `start_match` / `get_room_state` / `set_room_game_mode` / `heartbeat_room` / `mark_room_disconnected`, one-ACTIVE-match-per-room index, `SELECT` on rooms + matches for signed-in players, rewritten leave/finalize with grace-period offline and win-by-forfeit)
9. `supabase/migrations/009_realtime_replica_identity.sql` (`REPLICA IDENTITY FULL` on the three multiplayer tables, so Realtime can filter `DELETE` events by `room_id` and a player leaving is actually delivered)

### Real-time multiplayer synchronisation

Both phones in a room now start the **same** match together: the host presses **START MATCH**, the
server writes one shared `starts_at`, and every client renders that timestamp instead of a local
timer. Rooms carry exactly two game modes (**ONLY TABLE**, **BALLOON POP-UP**) and a five-level
**BALLOON POP-UP SPEED** slider, both locked once the match starts. Players who leave or lose their
connection are tracked with a 45-second grace period, and the player who remains can finish and win
by forfeit exactly once.

Full root-cause analysis, test evidence and the device pass that still has to be run on two real
phones: [supabase/MULTIPLAYER_SYNC_REPORT.md](supabase/MULTIPLAYER_SYNC_REPORT.md).
Database assertions: `supabase/tests/match_start_sync.sql` (23 tests, safe to re-run — it cleans up
after itself and restores player progress).

**FIND FRIEND, FRIEND REQUESTS AND FRIEND CHALLENGES** work through migration 010: a player is found
by **Player ID only**, requests and friendships are written by `SECURITY DEFINER` functions (clients
hold SELECT and nothing more, and `public.users` stays unreadable so no email address can leak), and
accepting a challenge reuses the migration-008 start path, so both phones get **one** match, **one**
shared `starts_at` and **one** question set without either player pressing Start again. Invitations
expire after three minutes and the sender can cancel while one is pending.
Root-cause analysis, the privilege findings and the honest list of what was never tested on two
devices: [supabase/FRIEND_SYSTEM_REPORT.md](supabase/FRIEND_SYSTEM_REPORT.md).
Database assertions: `supabase/tests/friend_system.sql` (53 tests, safe to re-run — it cleans up
after itself). The password-reset button and its live "passwords do not match" validation are covered
in the same report.

Then verify the private-room flow with `supabase/tests/private_room_flow.sql` in the SQL Editor — every row should report `PASS`. See [supabase/SETUP.md](supabase/SETUP.md) §2c and §4.

### GitHub Secrets
Configure these in **GitHub Repository → Settings → Secrets and variables → Actions**:

| Secret | Required For | Description |
| --- | --- | --- |
| `SUPABASE_URL` | Online Auth & Multiplayer | Supabase Project URL (`https://<ref>.supabase.co`) |
| `SUPABASE_ANON_KEY` | Online Auth & Multiplayer | Supabase public `anon` key (**never** use `service_role`) |
| `SUPABASE_AUTH_SITE_URL` | Email verification & password reset | Public HTTPS origin of the account-verification website (`web/`) — set it to `https://table-master-25-auth.pages.dev`. Optional: when empty, recovery emails fall back to the Supabase **Site URL**, which is already that same origin |
| `KEYSTORE_BASE64` | Signed Release APK | Base64-encoded `.jks` keystore |
| `KEYSTORE_PASSWORD` | Signed Release APK | Keystore password |
| `KEY_ALIAS` | Signed Release APK | Signing key alias |
| `KEY_PASSWORD` | Signed Release APK | Signing key password |

---

## Account Verification Website (`web/`)

Email verification and password reset open a **branded TABLE MASTER 25 page**, never a
Supabase-branded page or a bare error. The site is static (no build step, no server, no
secrets) and lives in [`web/`](web/README.md).

**Live:** <https://table-master-25-auth.pages.dev> (Cloudflare Pages, output directory
`web`, production branch `arena/dbf0ce98-table-master-25` — every push redeploys).
It is configured for the existing Supabase project `rezwxgyjnpwvcpredsfj`
(`https://rezwxgyjnpwvcpredsfj.supabase.co`) using that project's **public publishable
key**. No secret key, database password, SMTP credential or OAuth secret is stored in
this repository, and `web/scripts/check-site.mjs` fails CI if one is ever committed.

| Page | Shown when |
| --- | --- |
| **EMAIL VERIFIED SUCCESSFULLY** | the confirmation link was valid → *OPEN TABLE MASTER 25* |
| **Verification error** | the link expired, was already used, or is invalid → *request a new verification email* |
| **RESET YOUR PASSWORD** | a valid recovery link → New Password + Confirm (with SHOW/HIDE), then *RESET PASSWORD* |
| **Verification pending** | a plain visit → *resend verification email* (rate limited) and *return to sign in* |

**Setup (full step-by-step in [`web/README.md`](web/README.md)):**
1. ✅ **Done** — `web/config.js` holds the project URL and the public publishable key.
2. ✅ **Done** — deployed to Cloudflare Pages at the origin above. ⚠️ **A redeploy is
   required for step 1 to go live**: the production site was still serving the placeholder
   `config.js` after this change was pushed, so the Pages project is not rebuilding from
   this branch on its own. Follow [`web/README.md` §6.1](web/README.md) — check
   *Deployments* and the *Production branch*, or re-upload with
   `wrangler pages deploy web --project-name=table-master-25-auth`.
3. ✅ **Done** — Supabase *Site URL* = `https://table-master-25-auth.pages.dev` and
   *Redirect URLs* = that origin **and** `tablemaster25://auth-callback`.
4. ⬜ **Manual step left** — Supabase → **Authentication → Email Templates**: paste each of the
   three complete HTML documents in [`web/email-templates/`](web/email-templates/README.md) into
   its slot (`confirm-email.html` → *Confirm signup*, `reset-password.html` → *Reset password*,
   `change-email.html` → *Confirm email change*) with the subject lines listed there. The project
   still has Supabase's **default** templates; the Management API used here cannot write them.
   Review them first with `cd web && npm run serve` → `/email-preview`.
5. ✅ **Done** — Email provider ON with **Confirm email** required, minimum password length 6,
   and custom SMTP configured for real delivery. Google/Facebook providers are currently **OFF**
   in that project (the app's OAuth code is untouched and keeps working once credentials are added).

`cd web && npm run check:live` re-verifies the published configuration against the live project
(read-only: health, whether the public key is accepted, and that an invalid token is refused).

**Not yet proven:** no real verification or password-reset email has been sent and clicked, so
steps 4 and the end-to-end checklist in [`web/tests/README.md`](web/tests/README.md) remain open.
Cloud accounts stay optional — the app plays fully offline either way.

---

## Workflows & Troubleshooting

- **`.github/workflows/android-build.yml`**: Runs unit tests (`testDebugUnitTest`), builds & validates `app-debug.apk` on every push/PR to `main` and `develop`, and also builds a signed release APK if signing secrets exist.
- **`.github/workflows/android-release.yml`**: Dedicated signed release APK workflow triggered by version tags (`v*.*.*`) or manual dispatch.
- **`.github/workflows/web-tests.yml`**: Static security gate (no secrets, only a public publishable/anon key in `config.js`, only supported email-template variables, no project URL in emails, relative asset paths), 287 `node --test` website tests, a preview-server smoke test of every page plus the three rendered email templates, and a read-only check that the live Supabase project accepts the published public key.
- **Troubleshooting**:
  - *App shows "Backend offline"*: Add `SUPABASE_URL` & `SUPABASE_ANON_KEY` in GitHub Secrets and re-run the build. Players are never asked for these values; an administrator can still apply a temporary override in **Admin Portal → Admin Settings** (backend-verified admin role required).
  - *Verification or reset email opens an error page*: check **Site URL** / **Redirect URLs** (§Account Verification Website) — Supabase only redirects to allowlisted origins and otherwise falls back to Site URL.
  - *Math To Unlock doesn't trigger on Xiaomi/Samsung*: Ensure both **Usage Access** and **Display Over Other Apps** are granted, and set Battery optimization to **Unrestricted**.
