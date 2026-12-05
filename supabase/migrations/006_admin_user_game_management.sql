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
-- IMPORTANT privilege-semantics note: a column-level REVOKE never cancels a TABLE-level grant
-- (PostgreSQL checks "table privilege OR column privilege"). Because Supabase grants ALL on new
-- tables to anon/authenticated, migration 005's `REVOKE UPDATE (role)` alone did NOT stop a
-- player from running PATCH /rest/v1/users?id=eq.<self> with {"role":"admin"} — a verified
-- local audit reproduced the escalation. The table-level revokes below close it for real.
REVOKE SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON public.users FROM anon, authenticated;
GRANT SELECT (id, player_code, created_at) ON public.users TO authenticated;
GRANT UPDATE (last_seen_at) ON public.users TO authenticated;
-- Result: clients can read public player codes (friend search), touch only their own
-- last_seen_at (RLS "Users update own user row"), and can never write role / email / ids.
-- Sign-up rows are created by the SECURITY DEFINER trigger; admin changes go through admin RPCs.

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
-- 2e. Admin-only read policies for telemetry / connection peaks now delegate to
--     is_current_user_admin() (SECURITY DEFINER) instead of sub-selecting users.role, which
--     clients can no longer read after the privilege lock above. Behaviour is unchanged:
--     admins read everything, players read nothing.
-- =============================================================================================
DROP POLICY IF EXISTS "Admins read telemetry events" ON public.backend_telemetry_events;
CREATE POLICY "Admins read telemetry events" ON public.backend_telemetry_events
    FOR SELECT TO authenticated
    USING (public.is_current_user_admin());

DROP POLICY IF EXISTS "Admins read connection peaks" ON public.backend_connection_peaks;
CREATE POLICY "Admins read connection peaks" ON public.backend_connection_peaks
    FOR SELECT TO authenticated
    USING (public.is_current_user_admin());

-- =============================================================================================
-- 2f. Multiplayer integrity: only participants of a match may submit answers or finalize it.
--     (get_match_questions_safe already enforced this; submit_match_answer / finalize_match
--     did not — a local audit showed a non-participant could inject results and finalize
--     other players' matches.) Function bodies are migration 004's plus the participant guard.
-- =============================================================================================
CREATE OR REPLACE FUNCTION public.submit_match_answer(
    p_match_id UUID,
    p_question_index INT,
    p_submitted_answer INT,
    p_response_time_ms BIGINT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_q RECORD;
    v_match RECORD;
    v_correct BOOLEAN;
    v_points INT := 0;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'submit_answer', 45);

    SELECT * INTO v_match FROM public.multiplayer_matches WHERE id = p_match_id;
    IF v_match IS NULL OR v_match.status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Match is not active';
    END IF;

    -- Participant guard: the caller must be a player in the match's room.
    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players
        WHERE room_id = v_match.room_id AND user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a participant of this match';
    END IF;

    -- Anti-cheat: enforce realistic human latency floor and match timeout
    IF p_response_time_ms < 200 THEN
        RAISE EXCEPTION 'Response timing rejected by anti-cheat check';
    END IF;
    IF NOW() > v_match.started_at + (v_match.time_limit_seconds * INTERVAL '1 second') THEN
        UPDATE public.multiplayer_matches SET status = 'COMPLETED', ended_at = NOW() WHERE id = p_match_id;
        RAISE EXCEPTION 'Match time limit expired';
    END IF;

    SELECT * INTO v_q FROM public.match_questions
    WHERE match_id = p_match_id AND question_index = p_question_index;
    IF v_q IS NULL THEN RAISE EXCEPTION 'Question not found'; END IF;

    v_correct := (p_submitted_answer = v_q.correct_answer);
    IF v_correct THEN
        v_points := 10 + GREATEST(0, LEAST(10, (5000 - p_response_time_ms)::INT / 500));
    END IF;

    INSERT INTO public.match_results (match_id, user_id, question_index, submitted_answer, is_correct, response_time_ms, points_awarded)
    VALUES (p_match_id, v_user, p_question_index, p_submitted_answer, v_correct, p_response_time_ms, v_points);

    UPDATE public.multiplayer_players
    SET score = score + v_points,
        correct_count = correct_count + CASE WHEN v_correct THEN 1 ELSE 0 END,
        current_question_index = p_question_index + 1,
        last_heartbeat = NOW(),
        is_connected = TRUE
    WHERE room_id = v_match.room_id AND user_id = v_user;

    RETURN jsonb_build_object(
        'is_correct', v_correct,
        'correct_answer', v_q.correct_answer,
        'points_awarded', v_points
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.finalize_match(p_match_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_match RECORD;
    v_winner RECORD;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;

    SELECT * INTO v_match FROM public.multiplayer_matches
    WHERE id = p_match_id
    FOR UPDATE;

    IF v_match IS NULL THEN RAISE EXCEPTION 'Match not found'; END IF;

    -- Participant guard: only players of this match may finalize it.
    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players
        WHERE room_id = v_match.room_id AND user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a participant of this match';
    END IF;

    SELECT * INTO v_winner
    FROM public.multiplayer_players
    WHERE room_id = v_match.room_id
    ORDER BY score DESC, correct_count DESC, joined_at ASC
    LIMIT 1;

    IF NOT v_match.rewards_distributed THEN
        UPDATE public.multiplayer_matches
        SET status = 'COMPLETED', ended_at = NOW(), rewards_distributed = TRUE, winner_id = v_winner.user_id
        WHERE id = p_match_id;

        UPDATE public.multiplayer_rooms
        SET status = 'FINISHED', updated_at = NOW()
        WHERE id = v_match.room_id;

        IF v_winner.user_id IS NOT NULL THEN
            INSERT INTO public.reward_claims (user_id, claim_key, xp_granted, coins_granted, diamonds_granted)
            VALUES (v_winner.user_id, 'match_win_' || p_match_id::TEXT, 80, 60, 1)
            ON CONFLICT (user_id, claim_key) DO NOTHING;

            UPDATE public.user_profiles
            SET total_xp = total_xp + 80,
                coins = coins + 60,
                diamonds = diamonds + 1,
                level = 1 + ((total_xp + 80) / 250),
                updated_at = NOW()
            WHERE user_id = v_winner.user_id;

            UPDATE public.user_statistics
            SET multiplayer_wins = multiplayer_wins + 1,
                multiplayer_matches_played = multiplayer_matches_played + 1,
                updated_at = NOW()
            WHERE user_id = v_winner.user_id;
        END IF;
    END IF;

    RETURN jsonb_build_object(
        'match_id', p_match_id,
        'winner_id', v_winner.user_id,
        'winner_name', v_winner.display_name,
        'winner_score', COALESCE(v_winner.score, 0)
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
REVOKE UPDATE (role) ON public.users FROM anon, authenticated;  -- redundant after table-level revoke, kept for clarity

-- Verification (run manually in the SQL Editor after applying):
--   SELECT public.is_current_user_admin();                       -- as admin: t, as player: f
--   SELECT public.admin_list_users(10, 0, '');                   -- as player: ERROR Forbidden
--   SELECT column_name, privilege_type FROM information_schema.column_privileges
--    WHERE table_name = 'users' AND grantee = 'authenticated';   -- id, player_code, created_at
