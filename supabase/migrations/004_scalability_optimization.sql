-- TABLE MASTER 25: Migration 004 - Supabase Free-Plan Scalability, Security, Rate-Limiting & Cleanup
-- Safe, non-breaking additive migration preserving existing tables and data.

-- 1. Optimize rooms for O(1) matchmaking queue lookups (avoiding correlated COUNT(*) subqueries)
ALTER TABLE public.multiplayer_rooms
    ADD COLUMN IF NOT EXISTS current_players INT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

ALTER TABLE public.multiplayer_matches
    ADD COLUMN IF NOT EXISTS rewards_distributed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS winner_id UUID REFERENCES public.users(id) ON DELETE SET NULL;

-- Backfill current_players safely for any existing rows
UPDATE public.multiplayer_rooms r
SET current_players = (SELECT COUNT(*) FROM public.multiplayer_players mp WHERE mp.room_id = r.id)
WHERE current_players = 0;

-- Keep current_players synchronized automatically via trigger
CREATE OR REPLACE FUNCTION public.sync_room_player_count()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE public.multiplayer_rooms
        SET current_players = current_players + 1, updated_at = NOW()
        WHERE id = NEW.room_id;
    ELSIF TG_OP = 'DELETE' THEN
        UPDATE public.multiplayer_rooms
        SET current_players = GREATEST(0, current_players - 1), updated_at = NOW()
        WHERE id = OLD.room_id;
    END IF;
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_sync_room_player_count ON public.multiplayer_players;
CREATE TRIGGER trg_sync_room_player_count
AFTER INSERT OR DELETE ON public.multiplayer_players
FOR EACH ROW EXECUTE FUNCTION public.sync_room_player_count();

-- 2. Additional Indexes for Leaderboards, Matchmaking, Friends & Cleanup
CREATE INDEX IF NOT EXISTS idx_leaderboard_daily ON public.leaderboard (daily_xp DESC);
CREATE INDEX IF NOT EXISTS idx_leaderboard_monthly ON public.leaderboard (monthly_xp DESC);
CREATE INDEX IF NOT EXISTS idx_leaderboard_accuracy ON public.leaderboard (accuracy_percent DESC);
CREATE INDEX IF NOT EXISTS idx_leaderboard_streak ON public.leaderboard (highest_streak DESC);
CREATE INDEX IF NOT EXISTS idx_rooms_queue_fast ON public.multiplayer_rooms (mode, skill_tier, created_at ASC)
    WHERE status = 'WAITING';
CREATE INDEX IF NOT EXISTS idx_rooms_cleanup ON public.multiplayer_rooms (status, expires_at);
CREATE INDEX IF NOT EXISTS idx_players_heartbeat ON public.multiplayer_players (room_id, is_connected, last_heartbeat);
CREATE INDEX IF NOT EXISTS idx_friends_lookup ON public.friends (user_id, friend_id);
CREATE INDEX IF NOT EXISTS idx_friend_requests_receiver ON public.friend_requests (receiver_id, status);
CREATE INDEX IF NOT EXISTS idx_users_player_code ON public.users (player_code);

-- 3. Rate Limiting & Duplicate Reward Idempotency Tables
CREATE TABLE IF NOT EXISTS public.api_rate_limits (
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    action_name TEXT NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    request_count INT NOT NULL DEFAULT 1,
    PRIMARY KEY (user_id, action_name, window_start)
);

ALTER TABLE public.api_rate_limits ENABLE ROW LEVEL SECURITY;

CREATE TABLE IF NOT EXISTS public.reward_claims (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    claim_key TEXT NOT NULL,
    xp_granted INT NOT NULL DEFAULT 0,
    coins_granted INT NOT NULL DEFAULT 0,
    diamonds_granted INT NOT NULL DEFAULT 0,
    claimed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, claim_key)
);

ALTER TABLE public.reward_claims ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Users read own reward claims" ON public.reward_claims FOR SELECT TO authenticated USING (auth.uid() = user_id);

-- Sliding-window per-minute rate limiter
CREATE OR REPLACE FUNCTION public.enforce_rate_limit(
    p_user_id UUID,
    p_action TEXT,
    p_max_per_minute INT
)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_bucket TIMESTAMPTZ := DATE_TRUNC('minute', NOW());
    v_count INT;
BEGIN
    INSERT INTO public.api_rate_limits (user_id, action_name, window_start, request_count)
    VALUES (p_user_id, p_action, v_bucket, 1)
    ON CONFLICT (user_id, action_name, window_start)
    DO UPDATE SET request_count = public.api_rate_limits.request_count + 1
    RETURNING request_count INTO v_count;

    IF v_count > p_max_per_minute THEN
        RAISE EXCEPTION 'Rate limit exceeded for % (max %/min)', p_action, p_max_per_minute;
    END IF;
END;
$$;

-- 4. Fix Security Holes Identified in Audit:
-- A) Never expose correct_answer column from match_questions directly via REST!
DROP POLICY IF EXISTS "Match questions visible to participants" ON public.match_questions;
CREATE POLICY "No direct client read of match_questions answers" ON public.match_questions
    FOR SELECT TO authenticated USING (false);

CREATE OR REPLACE FUNCTION public.get_match_questions_safe(p_match_id UUID)
RETURNS TABLE (
    question_index INT,
    table_number INT,
    multiplier INT,
    options JSONB
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_matches m
        JOIN public.multiplayer_players mp ON mp.room_id = m.room_id
        WHERE m.id = p_match_id AND mp.user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a participant in this match';
    END IF;

    RETURN QUERY
    SELECT mq.question_index, mq.table_number, mq.multiplier, mq.options
    FROM public.match_questions mq
    WHERE mq.match_id = p_match_id
    ORDER BY mq.question_index ASC;
END;
$$;

-- B) Prevent arbitrary client tampering on leaderboard table; allow read-only SELECT and server RPC updates
DROP POLICY IF EXISTS "Users update own leaderboard entry via sync" ON public.leaderboard;

-- 5. Optimized Matchmaking, Private Rooms, Reconnect & Cleanup RPCs
CREATE OR REPLACE FUNCTION public.join_or_create_quick_match(p_mode TEXT DEFAULT 'QUICK_1V1', p_skill_tier INT DEFAULT 1)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_name TEXT;
    v_room RECORD;
    v_match_id UUID;
    v_code TEXT;
    v_max_players INT;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'matchmaking', 20);

    -- Opportunistic lightweight cleanup of expired waiting rooms
    UPDATE public.multiplayer_rooms
    SET status = 'CANCELLED', updated_at = NOW()
    WHERE status = 'WAITING' AND expires_at < NOW();

    SELECT display_name INTO v_name FROM public.user_profiles WHERE user_id = v_user;
    v_name := COALESCE(v_name, 'Player');

    v_max_players := CASE
        WHEN p_mode = 'GROUP_4' THEN 4
        WHEN p_mode = 'GROUP_8' THEN 8
        WHEN p_mode = 'GROUP_10' THEN 10
        ELSE 2
    END;

    -- Fast indexed O(1) lookup using maintained current_players column
    SELECT r.* INTO v_room
    FROM public.multiplayer_rooms r
    WHERE r.status = 'WAITING'
      AND r.mode = p_mode
      AND r.expires_at > NOW()
      AND r.current_players < r.max_players
      AND ABS(r.skill_tier - p_skill_tier) <= 2
    ORDER BY r.created_at ASC
    LIMIT 1
    FOR UPDATE SKIP LOCKED;

    IF v_room IS NULL THEN
        v_code := UPPER(SUBSTRING(ENCODE(gen_random_bytes(4), 'hex'), 1, 6));
        INSERT INTO public.multiplayer_rooms (room_code, host_id, mode, max_players, skill_tier, status)
        VALUES (v_code, v_user, p_mode, v_max_players, p_skill_tier, 'WAITING')
        RETURNING * INTO v_room;
    END IF;

    INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
    VALUES (v_room.id, v_user, v_name)
    ON CONFLICT (room_id, user_id) DO UPDATE SET is_connected = TRUE, last_heartbeat = NOW();

    -- Re-check capacity after join
    IF (SELECT current_players FROM public.multiplayer_rooms WHERE id = v_room.id) >= v_room.max_players THEN
        UPDATE public.multiplayer_rooms SET status = 'ACTIVE', updated_at = NOW() WHERE id = v_room.id;
        INSERT INTO public.multiplayer_matches (room_id, total_questions, status)
        VALUES (v_room.id, 20, 'ACTIVE')
        RETURNING id INTO v_match_id;
        PERFORM public.generate_match_questions(v_match_id, 20);
    ELSE
        SELECT id INTO v_match_id FROM public.multiplayer_matches WHERE room_id = v_room.id LIMIT 1;
    END IF;

    RETURN jsonb_build_object(
        'room_id', v_room.id,
        'room_code', v_room.room_code,
        'match_id', v_match_id,
        'status', (SELECT status FROM public.multiplayer_rooms WHERE id = v_room.id)
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.create_private_room(p_mode TEXT DEFAULT 'FRIEND_1V1')
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_name TEXT;
    v_code TEXT;
    v_max_players INT;
    v_room RECORD;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'create_room', 12);
    SELECT display_name INTO v_name FROM public.user_profiles WHERE user_id = v_user;
    v_name := COALESCE(v_name, 'Player');
    v_max_players := CASE
        WHEN p_mode = 'GROUP_4' THEN 4
        WHEN p_mode = 'GROUP_8' THEN 8
        WHEN p_mode = 'GROUP_10' THEN 10
        ELSE 2
    END;
    v_code := UPPER(SUBSTRING(ENCODE(gen_random_bytes(4), 'hex'), 1, 6));
    INSERT INTO public.multiplayer_rooms (room_code, host_id, mode, max_players, status)
    VALUES (v_code, v_user, p_mode, v_max_players, 'WAITING')
    RETURNING * INTO v_room;

    INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
    VALUES (v_room.id, v_user, v_name);

    RETURN jsonb_build_object(
        'room_id', v_room.id,
        'room_code', v_room.room_code,
        'match_id', NULL,
        'status', 'WAITING'
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.join_room_by_code(p_room_code TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_name TEXT;
    v_room RECORD;
    v_match_id UUID;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'join_room', 20);
    SELECT display_name INTO v_name FROM public.user_profiles WHERE user_id = v_user;
    v_name := COALESCE(v_name, 'Player');

    SELECT * INTO v_room
    FROM public.multiplayer_rooms
    WHERE room_code = UPPER(TRIM(p_room_code))
      AND expires_at > NOW()
      AND status IN ('WAITING', 'ACTIVE')
    FOR UPDATE;

    IF v_room IS NULL THEN RAISE EXCEPTION 'Room not found or expired'; END IF;

    -- Allow reconnect if already in room, else check capacity
    IF NOT EXISTS (SELECT 1 FROM public.multiplayer_players WHERE room_id = v_room.id AND user_id = v_user) THEN
        IF v_room.current_players >= v_room.max_players THEN
            RAISE EXCEPTION 'Room is already full';
        END IF;
        INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
        VALUES (v_room.id, v_user, v_name);
    ELSE
        UPDATE public.multiplayer_players
        SET is_connected = TRUE, last_heartbeat = NOW()
        WHERE room_id = v_room.id AND user_id = v_user;
    END IF;

    IF (SELECT current_players FROM public.multiplayer_rooms WHERE id = v_room.id) >= v_room.max_players
       AND v_room.status = 'WAITING' THEN
        UPDATE public.multiplayer_rooms SET status = 'ACTIVE', updated_at = NOW() WHERE id = v_room.id;
        INSERT INTO public.multiplayer_matches (room_id, total_questions, status)
        VALUES (v_room.id, 20, 'ACTIVE')
        RETURNING id INTO v_match_id;
        PERFORM public.generate_match_questions(v_match_id, 20);
    ELSE
        SELECT id INTO v_match_id FROM public.multiplayer_matches WHERE room_id = v_room.id LIMIT 1;
    END IF;

    RETURN jsonb_build_object(
        'room_id', v_room.id,
        'room_code', v_room.room_code,
        'match_id', v_match_id,
        'status', (SELECT status FROM public.multiplayer_rooms WHERE id = v_room.id)
    );
END;
$$;

-- Rate-limited answer submission with server-side match timing check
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

-- Atomic idempotent match finalization (prevents duplicate winner rewards)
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

-- Disconnect / Leave / Reconnect Heartbeat
CREATE OR REPLACE FUNCTION public.leave_or_disconnect_room(p_room_id UUID, p_permanent BOOLEAN DEFAULT TRUE)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
BEGIN
    IF v_user IS NULL THEN RETURN; END IF;
    IF p_permanent THEN
        DELETE FROM public.multiplayer_players WHERE room_id = p_room_id AND user_id = v_user;
        UPDATE public.multiplayer_rooms
        SET status = CASE WHEN current_players <= 0 AND status = 'WAITING' THEN 'CANCELLED' ELSE status END,
            updated_at = NOW()
        WHERE id = p_room_id;
    ELSE
        UPDATE public.multiplayer_players
        SET is_connected = FALSE
        WHERE room_id = p_room_id AND user_id = v_user;
    END IF;
END;
$$;

-- Batch offline sync (prevents 1-by-1 REST writes and validates plausible XP bounds)
CREATE OR REPLACE FUNCTION public.sync_offline_progress(
    p_delta_questions INT,
    p_delta_correct INT,
    p_accuracy_percent INT,
    p_longest_streak INT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_q INT := GREATEST(0, LEAST(p_delta_questions, 250));
    v_c INT := GREATEST(0, LEAST(p_delta_correct, v_q));
    v_xp_gain INT := v_c * 12 + (v_q - v_c) * 2;
    v_coins_gain INT := v_c * 4;
    v_new_xp INT;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'offline_sync', 30);

    UPDATE public.user_profiles
    SET total_xp = total_xp + v_xp_gain,
        coins = coins + v_coins_gain,
        level = 1 + ((total_xp + v_xp_gain) / 250),
        updated_at = NOW()
    WHERE user_id = v_user
    RETURNING total_xp INTO v_new_xp;

    UPDATE public.user_statistics
    SET total_questions = total_questions + v_q,
        total_correct = total_correct + v_c,
        longest_streak = GREATEST(longest_streak, LEAST(p_longest_streak, 3650)),
        updated_at = NOW()
    WHERE user_id = v_user;

    UPDATE public.leaderboard l
    SET daily_xp = COALESCE(v_new_xp, daily_xp),
        weekly_xp = COALESCE(v_new_xp, weekly_xp),
        monthly_xp = COALESCE(v_new_xp, monthly_xp),
        all_time_xp = COALESCE(v_new_xp, all_time_xp),
        accuracy_percent = GREATEST(0, LEAST(100, p_accuracy_percent)),
        highest_streak = GREATEST(highest_streak, LEAST(p_longest_streak, 3650)),
        updated_at = NOW()
    WHERE l.user_id = v_user;

    RETURN jsonb_build_object(
        'synced_questions', v_q,
        'xp_granted', v_xp_gain,
        'all_time_xp', COALESCE(v_new_xp, 0)
    );
END;
$$;

-- Friends Leaderboard RPC (server-filtered, indexed)
CREATE OR REPLACE FUNCTION public.get_friends_leaderboard(p_limit INT DEFAULT 50)
RETURNS SETOF public.leaderboard
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT l.*
    FROM public.leaderboard l
    WHERE l.user_id = auth.uid()
       OR l.user_id IN (
           SELECT f.friend_id FROM public.friends f WHERE f.user_id = auth.uid()
           UNION
           SELECT f.user_id FROM public.friends f WHERE f.friend_id = auth.uid()
       )
    ORDER BY l.all_time_xp DESC
    LIMIT LEAST(GREATEST(p_limit, 1), 100);
$$;

-- Free-Plan Database Bloat Prevention Cleanup Function
CREATE OR REPLACE FUNCTION public.cleanup_abandoned_and_old_records()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_rooms_deleted INT;
    v_limits_deleted INT;
BEGIN
    DELETE FROM public.multiplayer_rooms
    WHERE status IN ('FINISHED', 'CANCELLED') AND updated_at < NOW() - INTERVAL '24 hours';
    GET DIAGNOSTICS v_rooms_deleted = ROW_COUNT;

    DELETE FROM public.api_rate_limits
    WHERE window_start < NOW() - INTERVAL '1 hour';
    GET DIAGNOSTICS v_limits_deleted = ROW_COUNT;

    RETURN jsonb_build_object(
        'rooms_pruned', v_rooms_deleted,
        'rate_limits_pruned', v_limits_deleted
    );
END;
$$;

-- Optimize Realtime Publication: keep ONLY active multiplayer room/player/match tables
-- (Remove friend_requests from continuous WAL streaming to save Free Plan Realtime quotas)
DO $$
BEGIN
    ALTER PUBLICATION supabase_realtime DROP TABLE public.friend_requests;
EXCEPTION
    WHEN undefined_object OR invalid_object_definition THEN NULL;
END $$;
