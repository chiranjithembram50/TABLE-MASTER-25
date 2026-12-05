-- TABLE MASTER 25: Migration 006 - Admin User & Game Management RPCs + Privacy Hardening
-- Requires 001–005 (uses public.users.role and public.is_current_user_admin()).
-- Non-breaking and additive: no tables or columns are created, no data is deleted,
-- RLS stays enabled everywhere. Safe to re-run (CREATE OR REPLACE / IF NOT EXISTS).

-- =============================================================================================
-- 1. PRIVACY HARDENING — players must only read the columns of public.users needed for
--    friend lookup (player code). Email addresses and roles are private: the previous
--    setup allowed ANY signed-in player to read every user's email through PostgREST.
--    SECURITY DEFINER functions and the owner are unaffected by these grants.
-- =============================================================================================
REVOKE SELECT ON public.users FROM anon, authenticated;
GRANT SELECT (id, player_code, created_at) ON public.users TO authenticated;

-- Column-level privilege note: the UPDATE policy "Users update own user row" remains, but
-- migration 005 already revoked UPDATE (role) so players can never promote themselves.

-- =============================================================================================
-- 2. ADMIN-ONLY RPCs — every function re-checks the role server-side via
--    public.is_current_user_admin() (SECURITY DEFINER, auth.uid() based). The Android
--    client additionally hides these features unless the backend verified the role.
-- =============================================================================================

-- 2a. User management: paginated, searchable list of accounts (no passwords, no tokens).
CREATE OR REPLACE FUNCTION public.admin_list_users(
    p_limit INT DEFAULT 50,
    p_offset INT DEFAULT 0,
    p_search TEXT DEFAULT ''
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF NOT public.is_current_user_admin() THEN
        RAISE EXCEPTION 'Forbidden: Admin role required';
    END IF;

    RETURN COALESCE(
        (
            SELECT jsonb_agg(row_to_json(x) ORDER BY x.created_at DESC)
            FROM (
                SELECT
                    u.id,
                    u.email,
                    u.player_code,
                    u.role,
                    u.created_at,
                    u.last_seen_at,
                    COALESCE(p.display_name, 'Player')  AS display_name,
                    COALESCE(p.level, 1)                AS level,
                    COALESCE(p.total_xp, 0)             AS total_xp,
                    COALESCE(s.total_questions, 0)      AS total_questions
                FROM public.users u
                LEFT JOIN public.user_profiles p ON p.user_id = u.id
                LEFT JOIN public.user_statistics s ON s.user_id = u.id
                WHERE p_search = ''
                   OR u.player_code ILIKE '%' || p_search || '%'
                   OR u.email ILIKE '%' || p_search || '%'
                   OR p.display_name ILIKE '%' || p_search || '%'
                ORDER BY u.created_at DESC
                LIMIT GREATEST(1, LEAST(COALESCE(p_limit, 50), 200))
                OFFSET GREATEST(0, COALESCE(p_offset, 0))
            ) x
        ),
        '[]'::jsonb
    );
END;
$$;

-- 2b. User management: grant / revoke admin. Guards: admins only, cannot change own
--     role, cannot demote the last remaining admin, role values are constrained.
CREATE OR REPLACE FUNCTION public.admin_set_user_role(p_user_id UUID, p_role TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_caller UUID := auth.uid();
    v_target_role TEXT;
    v_admin_count INT;
BEGIN
    IF NOT public.is_current_user_admin() THEN
        RAISE EXCEPTION 'Forbidden: Admin role required';
    END IF;
    IF p_role IS NULL OR p_role NOT IN ('player', 'admin') THEN
        RAISE EXCEPTION 'Invalid role: must be ''player'' or ''admin''';
    END IF;
    IF p_user_id IS NULL OR p_user_id = v_caller THEN
        RAISE EXCEPTION 'You cannot change the role of your own account';
    END IF;

    SELECT role INTO v_target_role FROM public.users WHERE id = p_user_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'User not found';
    END IF;

    IF v_target_role = 'admin' AND p_role = 'player' THEN
        SELECT COUNT(*) INTO v_admin_count FROM public.users WHERE role = 'admin';
        IF v_admin_count <= 1 THEN
            RAISE EXCEPTION 'At least one admin account must remain';
        END IF;
    END IF;

    UPDATE public.users SET role = p_role WHERE id = p_user_id;

    -- Audit trail in the Postgres log only (backend_telemetry_events has a CHECK constraint on
    -- event types used for the admin metrics, so it is intentionally not used for audit rows).
    RAISE NOTICE 'admin_set_user_role: % changed % from % to %', v_caller, p_user_id, v_target_role, p_role;

    RETURN jsonb_build_object('ok', true, 'user_id', p_user_id, 'role', p_role);
END;
$$;

-- 2c. Game management: recent multiplayer matches with player / answer counts.
CREATE OR REPLACE FUNCTION public.admin_list_recent_matches(p_limit INT DEFAULT 30)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF NOT public.is_current_user_admin() THEN
        RAISE EXCEPTION 'Forbidden: Admin role required';
    END IF;

    RETURN COALESCE(
        (
            SELECT jsonb_agg(row_to_json(x) ORDER BY x.started_at DESC)
            FROM (
                SELECT
                    m.id,
                    r.mode,
                    m.status,
                    m.started_at,
                    m.ended_at,
                    (SELECT COUNT(*) FROM public.multiplayer_players mp WHERE mp.room_id = m.room_id) AS player_count,
                    (SELECT COUNT(*) FROM public.match_results mr WHERE mr.match_id = m.id)       AS answers_submitted
                FROM public.multiplayer_matches m
                JOIN public.multiplayer_rooms r ON r.id = m.room_id
                ORDER BY m.started_at DESC
                LIMIT GREATEST(1, LEAST(COALESCE(p_limit, 30), 200))
            ) x
        ),
        '[]'::jsonb
    );
END;
$$;

-- 2d. Game management: per-table accuracy across all players (identifies hard tables).
CREATE OR REPLACE FUNCTION public.admin_game_stats()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF NOT public.is_current_user_admin() THEN
        RAISE EXCEPTION 'Forbidden: Admin role required';
    END IF;

    RETURN COALESCE(
        (
            SELECT jsonb_agg(row_to_json(x) ORDER BY x.table_number)
            FROM (
                SELECT
                    q.table_number,
                    COUNT(*)::BIGINT                                              AS attempts,
                    COUNT(*) FILTER (WHERE q.is_correct)::BIGINT                   AS correct,
                    COALESCE(
                        ROUND(100.0 * COUNT(*) FILTER (WHERE q.is_correct) / NULLIF(COUNT(*), 0))::INT,
                        0
                    )                                                              AS accuracy_percent
                FROM public.question_history q
                GROUP BY q.table_number
            ) x
        ),
        '[]'::jsonb
    );
END;
$$;

-- =============================================================================================
-- 3. EXECUTE privileges — admin RPCs are callable by authenticated users only; the
--    internal role check (not the grant) is what authorises the operation.
-- =============================================================================================
REVOKE ALL ON FUNCTION public.admin_list_users(INT, INT, TEXT) FROM anon, public, authenticated;
REVOKE ALL ON FUNCTION public.admin_set_user_role(UUID, TEXT)      FROM anon, public, authenticated;
REVOKE ALL ON FUNCTION public.admin_list_recent_matches(INT)       FROM anon, public, authenticated;
REVOKE ALL ON FUNCTION public.admin_game_stats()                   FROM anon, public, authenticated;

GRANT EXECUTE ON FUNCTION public.admin_list_users(INT, INT, TEXT) TO authenticated;
GRANT EXECUTE ON FUNCTION public.admin_set_user_role(UUID, TEXT)  TO authenticated;
GRANT EXECUTE ON FUNCTION public.admin_list_recent_matches(INT)   TO authenticated;
GRANT EXECUTE ON FUNCTION public.admin_game_stats()               TO authenticated;

-- =============================================================================================
-- 4. DEFENCE IN DEPTH — make sure the admin helper itself is not executable by anon and
--    that the role column can never be written by clients (idempotent re-statement of 005).
-- =============================================================================================
REVOKE ALL ON FUNCTION public.is_current_user_admin() FROM anon, public;
GRANT EXECUTE ON FUNCTION public.is_current_user_admin() TO authenticated;
REVOKE UPDATE (role) ON public.users FROM anon, authenticated;

-- Verification (run manually in the SQL Editor after applying):
--   SELECT public.is_current_user_admin();                       -- as admin: t, as player: f
--   SELECT public.admin_list_users(10, 0, '');                   -- as player: ERROR Forbidden
--   SELECT column_name, privilege_type FROM information_schema.column_privileges
--    WHERE table_name = 'users' AND grantee = 'authenticated';   -- id, player_code, created_at
