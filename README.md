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
5. `supabase/migrations/005_admin_monitoring.sql` (admin role, telemetry, admin metrics RPC)
6. `supabase/migrations/006_admin_user_game_management.sql` (admin user/game management RPCs; closes a player self-promotion hole on `public.users`; locks `email`/`role` away from clients; participant checks for `submit_match_answer` / `finalize_match`)

### Automatic backend connection (no in-app configuration)
The Supabase **Project URL** and **anon public key** are injected at build time: GitHub Actions passes the
`SUPABASE_URL` / `SUPABASE_ANON_KEY` secrets into Gradle, which writes them into `BuildConfig`. The APK
connects automatically on launch, restores the persisted session (refreshing the token when expired) and
verifies the account role against the backend. **Players never see or enter a backend URL / API key.**
The CI workflow fails if the values are missing, and Gradle refuses to build with a `service_role` / secret key.

### Role-based access
| Account | After launch sees |
| --- | --- |
| Not signed in | Log In / Register screen (then first-run onboarding) |
| Player (`role = player`) | Player dashboard only — no admin tile, no admin screens, no backend configuration |
| Admin (`role = admin`, verified by the `is_current_user_admin()` RPC) | Player dashboard **plus** Admin Panel: Database Monitoring (15 metrics), User Management, Game Management, Admin Reports, Admin Settings (incl. emergency backend override for that device) |

Admin routes render an *Admin access only* screen unless the backend confirmed the role in the current
session, and every admin RPC is additionally guarded server-side (SECURITY DEFINER + role check).

### Database security audit (reproducible)
`python3 supabase/audit/run_local_rls_audit.py` spins up a throw-away local PostgreSQL (`pip install pgserver`),
emulates the Supabase roles (`anon`, `authenticated`, `auth.uid()`), applies migrations 001–006 and runs 55
assertions from the perspective of real roles: RLS on every table, players cannot self-promote, cannot read
other users' emails/roles, cannot write foreign rows, cannot read answer keys / telemetry, cannot submit or
finalize matches they are not part of; admins can list/promote/demote users but never their own role and never
the last admin. All 55 pass with this revision.

### GitHub Secrets
Configure these in **GitHub Repository → Settings → Secrets and variables → Actions**:

| Secret | Required For | Description |
| --- | --- | --- |
| `SUPABASE_URL` | Online Auth & Multiplayer | Supabase Project URL (`https://<ref>.supabase.co`) |
| `SUPABASE_ANON_KEY` | Online Auth & Multiplayer | Supabase public `anon` key (**never** use `service_role`) |
| `KEYSTORE_BASE64` | Signed Release APK | Base64-encoded `.jks` keystore |
| `KEYSTORE_PASSWORD` | Signed Release APK | Keystore password |
| `KEY_ALIAS` | Signed Release APK | Signing key alias |
| `KEY_PASSWORD` | Signed Release APK | Signing key password |

---

## Workflows & Troubleshooting

- **`.github/workflows/android-build.yml`**: Runs unit tests (`testDebugUnitTest`), builds `app-debug.apk`, **verifies the Supabase URL / anon key were baked into `BuildConfig`**, validates the APK and uploads it as artifact `TABLE-MASTER-25-Debug-APK` on every push/PR to `main`, `develop` and `fix/**` (also manual dispatch); builds a signed release APK too if signing secrets exist.
- **`.github/workflows/android-release.yml`**: Dedicated signed release APK workflow triggered by version tags (`v*.*.*`) or manual dispatch.
- **Troubleshooting**:
  - *App shows "This build is missing the backend configuration"*: the APK was built without the secrets. Add `SUPABASE_URL` & `SUPABASE_ANON_KEY` in GitHub Secrets, re-run **Android Debug & CI Build** and reinstall the new APK. (There is intentionally no in-app field for players; a verified admin may set a per-device emergency override under **Admin Panel → Admin Settings**.)
  - *Admin tile missing for an admin account*: run `UPDATE public.users SET role = 'admin' WHERE email = 'your-admin-email';` in the Supabase SQL Editor, then re-open the app (role is verified from the backend on every launch).
  - *Math To Unlock doesn't trigger on Xiaomi/Samsung*: Ensure both **Usage Access** and **Display Over Other Apps** are granted, and set Battery optimization to **Unrestricted**.
