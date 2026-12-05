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
- `SUPABASE_URL` = `https://<project-ref>.supabase.co`
- `SUPABASE_ANON_KEY` = `<your-anon-public-key>`

Or, inside the installed app, open **Profile & Settings → Backend Configuration** to enter your Supabase URL and Anon Key directly for testing without rebuilding the APK!
