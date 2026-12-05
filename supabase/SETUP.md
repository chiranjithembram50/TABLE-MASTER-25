# Supabase Backend Setup Guide for TABLE MASTER 25

TABLE MASTER 25 runs **100% offline-first** for table learning, daily missions, Smart AI revision, all 9 solo games, achievements, and Math-To-Unlock. Connecting a Supabase project unlocks:
- Email/Password registration, login, and password recovery
- Cloud progress sync across devices
- Live Quick Match, 1v1 Battles, Group Battles (4/8/10 players), Friend Invites & Tournaments
- Real-time Global & Friends Leaderboards

## 1. Create a Supabase Project
1. Sign in at [supabase.com](https://supabase.com) and create a new project.
2. Copy your **Project URL** (`https://<project-ref>.supabase.co`) and **Anon Public Key** (`eyJ...`).
   - **NEVER** put your `service_role` key inside the Android APK or repository.

## 2. Run SQL Migrations
In your Supabase Dashboard → **SQL Editor**, run the files in order:
1. `supabase/migrations/001_initial_schema.sql`
2. `supabase/migrations/002_rls_and_functions.sql`
3. `supabase/migrations/003_seed_data.sql`
4. `supabase/migrations/004_scalability_optimization.sql`
5. `supabase/migrations/005_admin_monitoring.sql`
6. `supabase/migrations/006_admin_user_game_management.sql` (admin user & game management RPCs; closes the player self-promotion hole on `public.users`; locks `users.email` / `users.role` away from clients; adds participant checks to `submit_match_answer` / `finalize_match`)

To promote your own account to Admin for the in-app **Admin Backend Monitor**:
```sql
UPDATE public.users SET role = 'admin' WHERE email = 'your-admin-email@example.com';
```

## 2b. Live Multiplayer & Progressive Load Tests
Run against your live Supabase project:
```bash
python supabase/loadtest/supabase_load_test.py --mode multiplayer-e2e
python supabase/loadtest/supabase_load_test.py --mode progressive
```

## 3. Configure GitHub Secrets (for Automatic APK Builds)
In GitHub Repository → **Settings → Secrets and variables → Actions**, add:
- `SUPABASE_URL` = `https://<project-ref>.supabase.co` — the **project root only** (no trailing `/`, no `/rest/v1`, `/auth/v1` …). The client appends `/auth/v1/…` and `/rest/v1/…` itself; a URL that already contained such a path produced `Invalid path specified in request URL` on login. Gradle strips a pasted path (with a warning) and the CI workflow fails if the secret is not a plain root URL or if `GET /auth/v1/health` is unreachable.
- `SUPABASE_ANON_KEY` = `<your-anon-public-key>`

That is all — the APK reads both values from `BuildConfig` (injected by Gradle from the secrets) and connects automatically on launch. **Players are never asked for a URL or key.** The `Android Debug & CI Build` workflow fails if either secret is missing, and Gradle refuses to embed a `service_role` / secret key.

## 4. Admin accounts & role-based access
- New sign-ups get `role = 'player'` automatically (trigger `handle_new_user`). Promote admins only through the SQL Editor (or service_role):
  ```sql
  UPDATE public.users SET role = 'admin' WHERE email = 'your-admin-email@example.com';
  ```
- **Players** open the app, enter a player name (first run) and land on the dashboard — no login screen, no URL/key fields. The cloud account is optional (Profile & Settings → Cloud Account & Sync).
- **Admins** use the discreet **Profile & Settings → Admin Portal** link: admin sign-in happens only there, the role is verified with the `is_current_user_admin()` RPC, and only then is the Admin Dashboard shown (Database Monitoring, User Management, Player Management, Game Management, Admin Reports, Admin Settings). Admin RPCs re-check the role server-side; players cannot change roles via REST (`UPDATE (role)` revoked), and a player name never grants admin.
- Verify after running migration 006:
  ```sql
  SELECT public.is_current_user_admin();                 -- true while logged in as admin
  SELECT public.admin_list_users(10, 0, '');             -- Forbidden for players
  SELECT column_name FROM information_schema.column_privileges
   WHERE table_name = 'users' AND grantee = 'authenticated' AND privilege_type = 'SELECT';
  -- expected: id, player_code, created_at (email and role are NOT readable by clients)

  -- Self-promotion must fail (run while logged in as a normal player in the app, or as role authenticated):
  -- PATCH /rest/v1/users?id=eq.<your-id>  {"role":"admin"}   ->  permission denied
  ```
- Reproducible offline audit of all of the above (local PostgreSQL, Supabase roles emulated):
  `python3 supabase/audit/run_local_rls_audit.py`  (requires `pip install pgserver`)
