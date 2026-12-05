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
6. `supabase/migrations/006_fix_room_code_gen_random_bytes.sql`
7. `supabase/migrations/007_grant_reads_for_private_room_flow.sql`
8. `supabase/migrations/008_server_authoritative_match_start.sql`
9. `supabase/migrations/009_realtime_replica_identity.sql`

Migrations 006 and 007 fix two Supabase platform behaviours that the earlier files did not account for:

- **Why migration 008 exists.** The match used to be created as a side effect of `join_room_by_code()` when a room filled up, and its id was returned only to the caller whose join filled the room. The host therefore never learned a match existed, no client re-read the room afterwards, `authenticated` had no `SELECT` on `multiplayer_rooms` / `multiplayer_matches` (so Realtime filtered those events away even if a phone had subscribed), and the `multiplayer_matches` policy compared `mp.room_id = mp.room_id` to itself. Net effect on two real phones: the host's game started and the other phone stayed on the waiting screen forever. Migration 008 makes Supabase the single authority - host-only, atomic, idempotent `start_match()` writing a shared `starts_at` - and the app reads `get_room_state()` instead of remembering a join response.
- **Why migration 009 exists.** A `room_id` filter cannot match a `DELETE` unless the old record carries `room_id`, which PostgreSQL only includes for `REPLICA IDENTITY` columns. Leaving a lobby deletes the player row, so without `REPLICA IDENTITY FULL` that departure was silently dropped by Realtime.
- **Verified against the live project.** `supabase/tests/match_start_sync.sql` runs 23 assertions against the deployed database (two impersonated players, no simulated opponents), covering host-only start, duplicate-start idempotency, one ACTIVE match per room, identical questions and start time for both viewers, the DISCONNECTED -> OFFLINE grace period, reconnection with score preserved, win by forfeit with exactly one reward claim, and cleanup that restores player progress. It is self-cleaning and safe to re-run.
- **pgcrypto lives in the `extensions` schema.** `001_initial_schema.sql` runs `CREATE EXTENSION IF NOT EXISTS "pgcrypto"` without `WITH SCHEMA`, so Supabase installs it as `extensions.pgcrypto`. The room functions are `SECURITY DEFINER` with `SET search_path = public`, which *replaces* the session search path, so their unqualified `gen_random_bytes(4)` could not resolve and **Create & Share Room** failed with `function gen_random_bytes(integer) does not exist`. Migration 006 re-creates `create_private_room` and `join_or_create_quick_match` calling `extensions.gen_random_bytes(4)` explicitly, with `search_path = public, extensions, pg_temp`. Room codes are unchanged: 6 upper-case hex characters from 4 cryptographically random bytes, now also retried on a `room_code` collision.
- **`public` tables are not readable by clients by default.** This project's default privileges for `public` are `{postgres=arwdDxtm, anon=Dxtm, authenticated=Dxtm, service_role=Dxtm}` — no `SELECT`. RPC calls still work because those functions are `SECURITY DEFINER` and owned by `postgres`, but the app's direct read of the room player list did not. Migration 007 grants `SELECT` to `authenticated` on `multiplayer_players` and `user_profiles` only. No write privilege, nothing for `anon`, and `public.users` and `match_questions` stay unreadable so email addresses, the admin `role` column and match answers remain protected.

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

## 2c. Private Room (Friends Challenge) Database Test Suite
`supabase/tests/private_room_flow.sql` verifies migrations 006 and 007 end to end. Paste it into the
Supabase **SQL Editor** and run it; it prints one row per test and **every row should say `PASS`**.

It covers: creating a private room, the room-code format and its cryptographic source, a second
authenticated player joining with the shared code, invalid and expired codes being rejected,
unauthenticated callers being rejected, clients being unable to write rooms directly, `anon` being
unable to read them at all, code uniqueness (UNIQUE index plus 2000 generated codes), repeated
creation never colliding, Quick Match room creation, the app's direct room-lobby read, the realtime
publication, and the anti-cheat and admin protections still holding.

The suite is **self-cleaning**: it deletes every room, player, match and question it creates and
restores the `api_rate_limits` counters it consumes, so the database is left exactly as it was found.

## 3. Configure GitHub Secrets (for Automatic APK Builds)
In GitHub Repository → **Settings → Secrets and variables → Actions**, add:
- `SUPABASE_URL` = `https://<project-ref>.supabase.co`
- `SUPABASE_ANON_KEY` = `<your-anon-public-key>`

Or, inside the installed app, open **Profile & Settings → Backend Configuration** to enter your Supabase URL and Anon Key directly for testing without rebuilding the APK!

## 4. Known Follow-Ups Found While Fixing Private Rooms

These were discovered while testing migrations 006 and 007. They are **outside the private-room
flow**, they are **not caused by** those migrations, and they were deliberately **left unchanged**
because fixing them means either exposing private data or editing a different feature.

### 4a. Friend search fails because the query filters on `users.email`
`SupabaseClient.kt:758` (`searchPlayers`) sends:

```
/users?or=(player_code.ilike.*<query>*,email.ilike.*<query>*)&select=id,player_code,user_profiles(...)
```

Migration 005 runs `REVOKE UPDATE (role) ON public.users FROM authenticated, anon`, and on this
project that left `public.users` with column-level privileges only: `authenticated` can read `id`,
`player_code` and `created_at` and update `last_seen_at`, but has **no access to `email` or `role`**.
Because the query mentions `email`, the whole request fails with `permission denied for table users`.
Verified: the same query without the `email.ilike` clause succeeds. Pick one fix:

- **Keep emails private (recommended** — the card in the app is titled *"Find Friends by Player ID"*):
  remove `email.ilike.*<query>*` from that query in `SupabaseClient.kt`. This is an Android change,
  so a new APK has to be built.
- **Allow email search:** `GRANT SELECT (email) ON TABLE public.users TO authenticated;`
  Be aware this lets any signed-in player read *every* player's email address, because the
  `Users read searchable basic rows` policy is `using = true`.

Do **not** fix this with `GRANT SELECT ON public.users TO authenticated` (table level): that would
also expose the `role` column that migration 005 locked down.

### 4b. `friend_requests` and `user_achievements` have no client grants
The app posts directly to both tables (`SupabaseClient.kt:769` and `:740`), and their RLS policies
were clearly written for that — `Users send friend requests` with `check = (auth.uid() = sender_id)`,
`Receivers respond to friend requests` with `using = (auth.uid() = receiver_id)`, and
`Users manage own achievements` with `using/check = (auth.uid() = user_id)`. The same missing default
privileges apply, so both inserts fail with `permission denied for table`. To enable those features:

```sql
GRANT SELECT, INSERT, UPDATE ON TABLE public.friend_requests   TO authenticated;
GRANT SELECT, INSERT, UPDATE ON TABLE public.user_achievements TO authenticated;
```

RLS still limits every row to the signed-in player. They were kept out of migration 007 because they
belong to the Add Friends and Achievements features, not to private-room creation.

### 4c. Optional hardening (not applied, not tested here)
`anon` and `authenticated` still hold `TRUNCATE`, `REFERENCES`, `TRIGGER` and `MAINTAIN` on every
`public` table — that is this project's default privilege set. It is not reachable through PostgREST
(neither role can log in), so it is not an active hole, but the destructive one can be removed with:

```sql
REVOKE TRUNCATE ON ALL TABLES IN SCHEMA public FROM anon, authenticated;
ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public REVOKE TRUNCATE ON TABLES FROM anon, authenticated;
```
