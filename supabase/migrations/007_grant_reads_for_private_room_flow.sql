-- TABLE MASTER 25: Migration 007 - Grant the direct reads the private-room flow needs
-- -----------------------------------------------------------------------------------
-- Why this migration exists
--   The Android app reaches the database two ways:
--     1. RPC calls to SECURITY DEFINER functions owned by postgres - these bypass table grants,
--        which is why sign-in, sync, matchmaking and room creation work without any GRANT.
--     2. Direct PostgREST reads. The private-room flow needs one of them: after a friend joins
--        with the shared code, the room screen reads the player list straight from the table:
--          GET /rest/v1/multiplayer_players?room_id=eq.<id>&select=id,room_id,user_id,
--              display_name,score,correct_count,current_question_index,is_connected&order=score.desc
--        (SupabaseClient.kt:644, plus the realtime subscription on the same table at :850)
--
--   On this project the default privileges for the "public" schema are
--     {postgres=arwdDxtm, anon=Dxtm, authenticated=Dxtm, service_role=Dxtm}
--   i.e. SELECT / INSERT / UPDATE are NOT granted to anon or authenticated for tables created by
--   postgres. The earlier migrations never issued a GRANT, so that read fails with
--   "permission denied for table multiplayer_players" (PostgREST 42501) even though the RLS policy
--   "Players in room visible" was written specifically to allow it.
--
-- What this migration does
--   Grants SELECT, to "authenticated" only, on the two tables whose own RLS policies already
--   declare them readable by signed-in players:
--     multiplayer_players - "Players in room visible"        (using = true)
--     user_profiles       - "Profiles readable for friends/leaderboards" (using = true)
--
-- What this migration deliberately does NOT do
--   * No RLS policy is created, altered or dropped. Row visibility is unchanged.
--   * No write privilege is granted anywhere. Every write still goes through the SECURITY DEFINER
--     RPCs, so a client cannot insert or edit rooms, players, scores or profiles directly.
--   * "anon" gets nothing. Both reads require a signed-in player.
--   * public.users is NOT granted. A table-level GRANT SELECT there would expose every player's
--     email address and the "role" column that migration 005 deliberately locked down
--     (REVOKE UPDATE (role) ... FROM authenticated, anon). Those column-level protections are
--     left exactly as migration 005 set them.
--   * match_questions is NOT granted. Its policy is "using = false" on purpose so answers cannot
--     be read ahead of time. That stays as it is.
--   * service_role is untouched.

-- 1. Schema usage (idempotent; already present, kept so this file stands alone)
GRANT USAGE ON SCHEMA public TO authenticated;

-- 2. The minimum reads the private-room flow performs directly
GRANT SELECT ON TABLE public.multiplayer_players TO authenticated;  -- room lobby + realtime scores
GRANT SELECT ON TABLE public.user_profiles       TO authenticated;  -- display_name / level / total_xp

-- 3. Prove the grant landed and that nothing else widened.
DO $$
DECLARE
    v_missing  TEXT;
    v_overwide TEXT;
BEGIN
    SELECT string_agg(t.tbl, ', ' ORDER BY t.tbl) INTO v_missing
    FROM (VALUES ('multiplayer_players'), ('user_profiles')) AS t(tbl)
    WHERE NOT has_table_privilege('authenticated', format('public.%s', t.tbl)::regclass, 'SELECT');
    IF v_missing IS NOT NULL THEN
        RAISE EXCEPTION 'authenticated still cannot read: %', v_missing;
    END IF;

    SELECT string_agg(t.problem, ', ' ORDER BY t.problem) INTO v_overwide
    FROM (
        -- anon must still be unable to read any multiplayer or profile table
        SELECT 'anon gained read access to ' || t.tbl AS problem
        FROM (VALUES ('multiplayer_players'), ('multiplayer_rooms'), ('user_profiles'), ('users')) AS t(tbl)
        WHERE has_table_privilege('anon', format('public.%s', t.tbl)::regclass, 'SELECT')

        UNION ALL
        -- authenticated must not have gained any write privilege
        SELECT 'authenticated gained a write privilege on ' || t.tbl
        FROM (VALUES ('multiplayer_players'), ('multiplayer_rooms'), ('user_profiles'), ('users')) AS t(tbl)
        WHERE has_table_privilege('authenticated', format('public.%s', t.tbl)::regclass, 'INSERT')
           OR has_table_privilege('authenticated', format('public.%s', t.tbl)::regclass, 'UPDATE')
           OR has_table_privilege('authenticated', format('public.%s', t.tbl)::regclass, 'DELETE')

        UNION ALL
        -- the anti-cheat and admin protections must still hold
        SELECT 'match_questions answers became readable'
        WHERE has_table_privilege('authenticated', 'public.match_questions'::regclass, 'SELECT')
           OR has_table_privilege('anon', 'public.match_questions'::regclass, 'SELECT')

        UNION ALL
        SELECT 'users table-level SELECT was granted (email/role exposed)'
        WHERE has_table_privilege('authenticated', 'public.users'::regclass, 'SELECT')

        UNION ALL
        SELECT 'users.role became client-readable'
        WHERE has_column_privilege('authenticated', 'public.users'::regclass, 'role', 'SELECT')
           OR has_column_privilege('authenticated', 'public.users'::regclass, 'role', 'UPDATE')
    ) AS t;
    IF v_overwide IS NOT NULL THEN
        RAISE EXCEPTION 'grants are wider than intended - %', v_overwide;
    END IF;

    -- Row level security must still be enabled on every table this migration touched.
    SELECT string_agg(c.relname, ', ' ORDER BY c.relname) INTO v_missing
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
      AND c.relname IN ('multiplayer_players', 'user_profiles')
      AND NOT c.relrowsecurity;
    IF v_missing IS NOT NULL THEN
        RAISE EXCEPTION 'row level security is disabled on: %', v_missing;
    END IF;
END
$$;
