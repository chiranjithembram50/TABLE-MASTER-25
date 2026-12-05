#!/usr/bin/env python3
"""
Local PostgreSQL security audit for the TABLE MASTER 25 migrations.

Emulates the Supabase environment (roles anon / authenticated / service_role, schema auth
with auth.users + auth.uid(), default privileges on schema public) on a throw-away local
PostgreSQL cluster, applies supabase/migrations/001..006 in order and then asserts the
RLS / privilege / admin-RPC behaviour from the perspective of real roles.

Requirements: a PostgreSQL bin dir (psql, initdb, pg_ctl). Either
  * `pip install pgserver` and run with PG_BIN unset (auto-detected), or
  * set PG_BIN=/path/to/postgres/bin
Nothing touches your real Supabase project — this is a local, disposable cluster only.

Usage: python3 supabase/audit/run_local_rls_audit.py
"""
import glob
import os
import shutil
import subprocess
import sys
import tempfile
import uuid

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
MIGRATIONS = sorted(glob.glob(os.path.join(REPO, "supabase", "migrations", "*.sql")))

ADMIN, PLAYER1, PLAYER2 = (str(uuid.uuid4()) for _ in range(3))
PORT = 54329


def pg_bin():
    explicit = os.environ.get("PG_BIN")
    if explicit:
        return explicit
    try:
        import pgserver  # type: ignore
        return os.path.join(os.path.dirname(pgserver.__file__), "pginstall", "bin")
    except Exception:
        for cand in ("/usr/lib/postgresql/16/bin", "/usr/lib/postgresql/15/bin", "/usr/lib/postgresql/14/bin"):
            if os.path.exists(cand):
                return cand
    raise SystemExit("PostgreSQL binaries not found. `pip install pgserver` or set PG_BIN.")


class Cluster:
    def __init__(self):
        self.bin = pg_bin()
        self.data = tempfile.mkdtemp(prefix="tm25-pg-")
        self.sock = tempfile.mkdtemp(prefix="tm25-sock-")

    def start(self):
        subprocess.run([f"{self.bin}/initdb", "-D", self.data, "-U", "postgres", "--auth=trust", "-E", "UTF8"],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run([f"{self.bin}/pg_ctl", "-D", self.data, "-w", "-o", f"-k {self.sock} -p {PORT} -c listen_addresses=''",
                        "-l", os.path.join(self.data, "pg.log"), "start"], check=True, stdout=subprocess.DEVNULL)

    def stop(self):
        subprocess.run([f"{self.bin}/pg_ctl", "-D", self.data, "-w", "stop", "-m", "immediate"],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        shutil.rmtree(self.data, ignore_errors=True)
        shutil.rmtree(self.sock, ignore_errors=True)

    def sql(self, script, role=None, jwt_sub=None, db="postgres", tuples_only=True):
        env = dict(os.environ, PGCLIENTENCODING="UTF8")
        pre = []
        if role:
            pre.append(f"SET ROLE {role};")
        if jwt_sub is not None:
            pre.append(f"SET request.jwt.claim.sub = '{jwt_sub}';")
        full = "\n".join(pre + [script])
        cmd = [f"{self.bin}/psql", "-h", self.sock, "-p", str(PORT), "-U", "postgres", "-d", db,
               "-X", "-q", "-v", "ON_ERROR_STOP=1", "-At"]
        proc = subprocess.run(cmd, input=full, capture_output=True, text=True, env=env)
        if proc.returncode != 0:
            err = proc.stderr.strip().splitlines()
            return False, (err[0] if err else "unknown error")
        return True, proc.stdout.strip()


RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok)))
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"   [{detail}]" if detail and not ok else ""))


def expect_error(cluster, name, script, role, jwt_sub, contains=None):
    ok, out = cluster.sql(script, role=role, jwt_sub=jwt_sub)
    check(name, (not ok) and (contains is None or contains.lower() in out.lower()), out if ok else out)


def expect_value(cluster, name, script, role, jwt_sub, expected):
    ok, out = cluster.sql(script, role=role, jwt_sub=jwt_sub)
    check(name, ok and out == expected, f"got {out!r}" if ok else out)


def main():
    cluster = Cluster()
    cluster.start()
    try:
        # ---- Emulate Supabase roles / schema / default privileges -------------------------------
        supabase_stub = f"""
        CREATE ROLE anon NOLOGIN;
        CREATE ROLE authenticated NOLOGIN;
        CREATE ROLE service_role NOLOGIN BYPASSRLS;
        CREATE SCHEMA auth;
        CREATE TABLE auth.users (id UUID PRIMARY KEY, email TEXT);
        CREATE OR REPLACE FUNCTION auth.uid() RETURNS UUID LANGUAGE sql STABLE AS $f$
            SELECT COALESCE(
                NULLIF(current_setting('request.jwt.claim.sub', true), ''),
                NULLIF(current_setting('request.jwt.claims', true), '')::jsonb ->> 'sub'
            )::UUID
        $f$;
        GRANT USAGE ON SCHEMA auth TO anon, authenticated, service_role;
        GRANT EXECUTE ON FUNCTION auth.uid() TO anon, authenticated, service_role;
        GRANT USAGE ON SCHEMA public TO anon, authenticated, service_role;
        -- 002/004 ALTER PUBLICATION supabase_realtime (Supabase-managed); emulate with one table.
        CREATE TABLE IF NOT EXISTS public.achievements (id TEXT PRIMARY KEY);
        CREATE PUBLICATION supabase_realtime FOR TABLE public.achievements;
        -- Supabase default privileges: every new table/function/sequence is usable by the API roles.
        ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO anon, authenticated, service_role;
        ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON SEQUENCES TO anon, authenticated, service_role;
        ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON FUNCTIONS TO anon, authenticated, service_role;
        """
        ok, out = cluster.sql(supabase_stub)
        if not ok:
            print("Stub failed:", out)
            return 2
        cluster.sql("DROP TABLE public.achievements")  # keep publication, drop dummy table shape
        for mig in MIGRATIONS:
            sql = open(mig, encoding="utf-8").read()
            # Minimal local builds ship no extension files; gen_random_uuid() is built into PG13+,
            # so pgcrypto is not needed for the audit (Supabase has it installed anyway).
            sql = "\n".join(l for l in sql.splitlines() if not l.strip().upper().startswith("CREATE EXTENSION"))
            ok, out = cluster.sql(sql)
            check(f"migration applied: {os.path.basename(mig)}", ok, out)

        # ---- Seed accounts through the real signup trigger (handle_new_user) ---------------------
        ok, out = cluster.sql(f"""
            INSERT INTO auth.users (id, email) VALUES ('{ADMIN}','admin@test.com'), ('{PLAYER1}','player1@test.com'), ('{PLAYER2}','player2@test.com');
            UPDATE public.users SET role = 'admin' WHERE id = '{ADMIN}';
            INSERT INTO public.question_history (user_id, table_number, multiplier, correct_answer, is_correct, response_time_ms, mode_name)
              VALUES ('{PLAYER1}', 7, 8, 56, true, 1200, 'BASIC'), ('{PLAYER1}', 7, 8, 56, false, 1500, 'BASIC'), ('{PLAYER2}', 12, 3, 36, true, 900, 'BASIC');
            -- a room + match between player2 and a 4th account, which player1 is NOT part of
            INSERT INTO public.multiplayer_rooms (id, room_code, host_id, mode, max_players, status)
              VALUES ('11111111-1111-1111-1111-111111111111', 'NOPE01', '{PLAYER2}', 'QUICK_1V1', 2, 'ACTIVE');
            INSERT INTO public.multiplayer_matches (id, room_id, status) VALUES ('22222222-2222-2222-2222-222222222222', '11111111-1111-1111-1111-111111111111', 'ACTIVE');
            INSERT INTO public.match_questions (match_id, question_index, table_number, multiplier, correct_answer, options)
              VALUES ('22222222-2222-2222-2222-222222222222', 0, 17, 8, 136, '[136,128,144,153]'::jsonb);
            INSERT INTO public.multiplayer_players (room_id, user_id, display_name) VALUES ('11111111-1111-1111-1111-111111111111', '{PLAYER2}', 'Player2');
            SELECT string_agg(column_name, ',') FROM information_schema.columns WHERE table_name='users' AND column_name='role';
        """)
        check("schema has public.users.role (migration 005)", ok and out == "role", out)

        # ---- RLS enabled on every public table -----------------------------------------------------
        ok, out = cluster.sql("SELECT count(*) FROM pg_tables t JOIN pg_class c ON c.relname=t.tablename JOIN pg_namespace n ON n.oid=c.relnamespace WHERE t.schemaname='public' AND n.nspname='public' AND NOT c.relrowsecurity")
        check("RLS enabled on ALL public tables", ok and out == "0", f"{out} tables without RLS")

        # ---- Signup trigger assigns role=player ---------------------------------------------------
        expect_value(cluster, "new sign-up gets role 'player' (trigger handle_new_user)",
                     f"SELECT role FROM public.users WHERE id='{PLAYER1}'", None, None, "player")
        expect_value(cluster, "public.users row created for sign-up (profiles/statistics/settings/leaderboard too)",
                     f"SELECT (SELECT count(*) FROM public.user_profiles WHERE user_id='{PLAYER1}')+(SELECT count(*) FROM public.user_statistics WHERE user_id='{PLAYER1}')+(SELECT count(*) FROM public.user_settings WHERE user_id='{PLAYER1}')+(SELECT count(*) FROM public.leaderboard WHERE user_id='{PLAYER1}')",
                     None, None, "4")

        # ---- PLAYER perspective -------------------------------------------------------------------
        P = dict(role="authenticated", jwt_sub=PLAYER1)
        expect_value(cluster, "[player] is_current_user_admin() = false", "SELECT public.is_current_user_admin()", **P, expected="f")
        expect_error(cluster, "[player] get_admin_dashboard_metrics forbidden", "SELECT public.get_admin_dashboard_metrics(7)", contains="Forbidden", **P)
        expect_error(cluster, "[player] admin_list_users forbidden", "SELECT public.admin_list_users(10,0,'')", contains="Forbidden", **P)
        expect_error(cluster, "[player] admin_list_recent_matches forbidden", "SELECT public.admin_list_recent_matches(5)", contains="Forbidden", **P)
        expect_error(cluster, "[player] admin_game_stats forbidden", "SELECT public.admin_game_stats()", contains="Forbidden", **P)
        expect_error(cluster, "[player] admin_set_user_role forbidden (cannot promote anyone)", f"SELECT public.admin_set_user_role('{PLAYER2}','admin')", contains="Forbidden", **P)
        expect_error(cluster, "[player] cannot self-promote via UPDATE users.role (table-level UPDATE revoked)", f"UPDATE public.users SET role='admin' WHERE id='{PLAYER1}'", contains="permission denied", **P)
        expect_error(cluster, "[player] cannot read other users' emails via REST (column revoked)", "SELECT email FROM public.users", contains="permission denied", **P)
        expect_error(cluster, "[player] cannot read roles via REST (column revoked)", "SELECT role FROM public.users", contains="permission denied", **P)
        expect_value(cluster, "[player] friend search by player code still works", "SELECT count(*) FROM public.users WHERE player_code ILIKE 'TM25-%'", expected="3", **P)
        expect_value(cluster, "[player] sees only own question_history (RLS)", "SELECT count(*) FROM public.question_history", expected="2", **P)
        expect_error(cluster, "[player] cannot insert question_history for another user (RLS WITH CHECK)",
                     f"INSERT INTO public.question_history (user_id, table_number, multiplier, correct_answer, is_correct, response_time_ms, mode_name) VALUES ('{PLAYER2}', 3, 3, 9, true, 1000, 'X')",
                     contains="row-level security", **P)
        expect_value(cluster, "[player] cannot UPDATE another user's profile (RLS: 0 rows)", f"WITH u AS (UPDATE public.user_profiles SET coins = 999999 WHERE user_id='{PLAYER2}' RETURNING 1) SELECT count(*) FROM u", expected="0", **P)
        expect_value(cluster, "[player] cannot read match_questions answers (anti-cheat policy)", "SELECT count(*) FROM public.match_questions", expected="0", **P)
        expect_value(cluster, "[player] cannot read backend_telemetry_events (admin-only)", "SELECT count(*) FROM public.backend_telemetry_events", expected="0", **P)
        expect_value(cluster, "[player] cannot read backend_connection_peaks (admin-only)", "SELECT count(*) FROM public.backend_connection_peaks", expected="0", **P)
        expect_value(cluster, "[player] cannot UPDATE leaderboard (policy dropped in 004; RPC only)", f"WITH u AS (UPDATE public.leaderboard SET all_time_xp = 999999 WHERE user_id='{PLAYER1}' RETURNING 1) SELECT count(*) FROM u", expected="0", **P)
        expect_error(cluster, "[player] cannot forge a friend request as someone else",
                     f"INSERT INTO public.friend_requests (sender_id, receiver_id, status) VALUES ('{PLAYER2}', '{ADMIN}', 'PENDING')", contains="row-level security", **P)
        expect_value(cluster, "[player] can send a friend request as self",
                     f"WITH ins AS (INSERT INTO public.friend_requests (sender_id, receiver_id, status) VALUES ('{PLAYER1}', '{PLAYER2}', 'PENDING') RETURNING 1) SELECT count(*) FROM ins", expected="1", **P)
        # Multiplayer: player1 is NOT a participant of the room/match between player2 & host.
        expect_error(cluster, "[player] non-participant cannot submit answers to someone else's match",
                     "SELECT public.submit_match_answer('22222222-2222-2222-2222-222222222222', 0, 136, 1500)", contains="Not a participant", **P)
        expect_error(cluster, "[player] non-participant cannot finalize someone else's match",
                     "SELECT public.finalize_match('22222222-2222-2222-2222-222222222222')", contains="Not a participant", **P)
        expect_value(cluster, "[player] non-participant writes did not create match_results rows",
                     "SELECT count(*) FROM public.match_results", role=None, jwt_sub=None, expected="0")
        ok, out = cluster.sql("SELECT count(*) FROM public.multiplayer_matches WHERE id='22222222-2222-2222-2222-222222222222' AND status='ACTIVE'", role=None, jwt_sub=None)
        check("[player] non-participant finalize did not complete the match", ok and out == "1", out)

        # ---- ANON perspective ---------------------------------------------------------------------
        expect_error(cluster, "[anon] cannot call is_current_user_admin (EXECUTE revoked)", "SELECT public.is_current_user_admin()", role="anon", jwt_sub=None, contains="permission denied")
        expect_error(cluster, "[anon] cannot read public.users at all (SELECT revoked)", "SELECT id FROM public.users", role="anon", jwt_sub=None, contains="permission denied")
        expect_value(cluster, "[anon] sees no question_history", "SELECT count(*) FROM public.question_history", role="anon", jwt_sub=None, expected="0")

        # ---- ADMIN perspective --------------------------------------------------------------------
        A = dict(role="authenticated", jwt_sub=ADMIN)
        expect_value(cluster, "[admin] is_current_user_admin() = true", "SELECT public.is_current_user_admin()", expected="t", **A)
        ok, out = cluster.sql("SELECT jsonb_array_length(public.admin_list_users(10,0,''))", **A)
        check("[admin] admin_list_users returns all 3 accounts", ok and out == "3", out)
        ok, out = cluster.sql(f"SELECT (public.admin_list_users(10,0,'player2') -> 0 ->> 'role') FROM public.admin_list_users(10,0,'player2')", **A)
        check("[admin] admin_list_users search works and exposes role to admins only", ok and out == "player", out)
        ok, out = cluster.sql("SELECT public.get_admin_dashboard_metrics(7) ->> 'total_registered_users'", **A)
        check("[admin] get_admin_dashboard_metrics works", ok and out == "3", out)
        ok, out = cluster.sql("SELECT jsonb_array_length(public.admin_game_stats())", **A)
        check("[admin] admin_game_stats returns per-table stats", ok and out == "2", out)
        ok, out = cluster.sql("SELECT public.admin_list_recent_matches(5) -> 0 ->> 'player_count'", **A)
        check("[admin] admin_list_recent_matches returns matches with player_count", ok and out == "1", out)
        expect_value(cluster, "[admin] can read backend_telemetry_events (admin policy)", "SELECT count(*) FROM public.backend_telemetry_events", expected="0", **A)
        ok, out = cluster.sql(f"SELECT public.admin_set_user_role('{PLAYER2}','admin') ->> 'ok'", **A)
        check("[admin] can promote player2 to admin", ok and out == "true", out)
        expect_value(cluster, "[player2] now verified admin by backend", "SELECT public.is_current_user_admin()", role="authenticated", jwt_sub=PLAYER2, expected="t")
        expect_error(cluster, "[admin] cannot change own role", f"SELECT public.admin_set_user_role('{ADMIN}','player')", contains="own account", **A)
        ok, out = cluster.sql(f"SELECT public.admin_set_user_role('{PLAYER2}','player') ->> 'ok'", **A)
        check("[admin] can revoke admin from player2", ok and out == "true", out)
        expect_error(cluster, "[admin] rejects invalid role values", f"SELECT public.admin_set_user_role('{PLAYER2}','superadmin')", contains="Invalid role", **A)
        expect_error(cluster, "[admin] cannot read users.email via REST either (admin data only through RPC)",
                     "SELECT email FROM public.users", contains="permission denied", **A)
        ok, out = cluster.sql(f"SELECT public.admin_set_user_role('{PLAYER2}','admin') ->> 'ok'", **A)
        check("[setup] promote player2 again for last-admin test", ok and out == "true", out)
        ok, out = cluster.sql(f"SELECT public.admin_set_user_role('{ADMIN}','player') ->> 'ok'", role="authenticated", jwt_sub=PLAYER2)
        check("[admin2] second admin can demote the first admin", ok and out == "true", out)
        expect_error(cluster, "[admin2] last remaining admin cannot demote self", f"SELECT public.admin_set_user_role('{PLAYER2}','player')", contains="own account", role="authenticated", jwt_sub=PLAYER2)
        ok, out = cluster.sql("SELECT count(*) FROM public.users WHERE role='admin'", role=None, jwt_sub=None)
        check("[db] exactly one admin remains (never zero)", ok and out == "1", out)
        ok, out = cluster.sql("SELECT count(*) FROM public.get_match_questions_safe('22222222-2222-2222-2222-222222222222')", **A)
        check("[admin] non-participant admin gets no answer key from get_match_questions_safe", (not ok) or out == "0", out)

        # ---- Column privileges summary -------------------------------------------------------------
        ok, out = cluster.sql("SELECT string_agg(column_name, ',' ORDER BY column_name) FROM information_schema.column_privileges WHERE table_name='users' AND grantee='authenticated' AND privilege_type='SELECT' AND column_name IS NOT NULL")
        check("[db] authenticated may SELECT only id, created_at, player_code from users", ok and out == "created_at,id,player_code", out)
    finally:
        cluster.stop()

    passed = sum(1 for _, ok in RESULTS if ok)
    print(f"\n{passed}/{len(RESULTS)} checks passed")
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
