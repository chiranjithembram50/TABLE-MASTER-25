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

- **`.github/workflows/android-build.yml`**: Runs unit tests (`testDebugUnitTest`), builds & validates `app-debug.apk` on every push/PR to `main` and `develop`, and also builds a signed release APK if signing secrets exist.
- **`.github/workflows/android-release.yml`**: Dedicated signed release APK workflow triggered by version tags (`v*.*.*`) or manual dispatch.
- **Troubleshooting**:
  - *App shows "Backend offline"*: Add `SUPABASE_URL` & `SUPABASE_ANON_KEY` in GitHub Secrets and re-run build, OR enter them in **Profile & Settings → Backend Configuration** inside the app.
  - *Math To Unlock doesn't trigger on Xiaomi/Samsung*: Ensure both **Usage Access** and **Display Over Other Apps** are granted, and set Battery optimization to **Unrestricted**.
