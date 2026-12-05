-- TABLE MASTER 25: Migration 008 - Server-authoritative match start, room game mode,
--                                    balloon speed, and disconnect / forfeit handling
-- ------------------------------------------------------------------------------------------------
-- WHY THIS MIGRATION EXISTS (root cause, verified against the live database)
--
--   Two players could join the same room, yet only ONE phone ever started the match.
--
--   The match was never started by an explicit action. It was created as a SIDE EFFECT of
--   join_room_by_code() / join_or_create_quick_match() at the moment the room filled, and its
--   match_id was returned ONLY in the response of the client whose call filled the room.
--   The other client - normally the host, whose create_private_room() returned
--   'match_id': NULL - kept that null snapshot for the whole session because:
--     * the app never re-read the room from the server,
--     * its poll loop only fetched questions when the CAPTURED matchId was already non-null,
--     * the Realtime channel subscribed ONLY to multiplayer_players, so neither the
--       multiplayer_rooms status UPDATE nor the multiplayer_matches INSERT produced an event,
--     * and even if it had subscribed, "authenticated" held NO SELECT grant on
--       multiplayer_rooms or multiplayer_matches, so Realtime's RLS check would have
--       filtered every event out anyway.
--
--   Live evidence from this project (2026-12-05):
--     room F02E1B  match started 17:31:15 - the joiner answered all 20 questions and was
--                  recorded as winner; the HOST answered zero and their player row was later
--                  deleted, so nothing recorded that they were ever in the match.
--     rooms 67D60E and 62C1C6 - both had 2 players and a started match with 20 generated
--                  questions, and ZERO answers from either device.
--
--   A second defect made this worse: "Matches visible to participants" compared a column to
--   ITSELF (mp.room_id = mp.room_id) with no correlation to the match row, so it did not
--   restrict anything.
--
-- WHAT THIS MIGRATION DOES
--   1. Adds the shared room configuration the brief requires: game_mode (ONLY_TABLE /
--      BALLOON_POPUP), balloon_speed (1..5) and starts_at, the SERVER-authoritative
--      countdown timestamp both phones read.
--   2. Adds real presence states to multiplayer_players (CONNECTED / DISCONNECTED / OFFLINE /
--      LEFT) so a delayed Realtime event is never mistaken for a departure.
--   3. Grants SELECT on multiplayer_rooms and multiplayer_matches to "authenticated" ONLY,
--      and fixes the two RLS policies so those grants expose a player's own rooms and
--      matches - nothing else. Realtime needs this grant to deliver events at all.
--   4. Adds start_match(): host-only, atomic (SELECT ... FOR UPDATE), idempotent, and the
--      single place a match is created for a private room.
--   5. Adds get_room_state(): one authoritative snapshot for opening a room, reconnecting,
--      or recovering from a delayed event.
--   6. Adds set_room_game_mode(), heartbeat_room(), mark_room_disconnected().
--   7. Rewrites leave_or_disconnect_room() so leaving an already-started match is RECORDED
--      instead of deleting the player row.
--   8. Rewrites finalize_match() to support a win by forfeit, to store the result centrally,
--      and to make it impossible for both players to be declared the winner.
--   9. Stops join_room_by_code() from auto-starting a private room, so the host can choose
--      the game mode and speed and then press START.
--
-- WHAT THIS MIGRATION DELIBERATELY DOES NOT DO
--   * No table is created or dropped. No column is removed or retyped.
--   * Scoring, XP, coins, diamonds, achievements and reward amounts are untouched.
--   * generate_match_questions() and submit_match_answer() are untouched, so question
--     generation, anti-cheat timing and point values behave exactly as before.
--   * match_questions stays unreadable by direct SELECT (policy USING (false)); questions are
--     still served only through get_match_questions_safe(), which never returns correct_answer.
--   * public.users is not granted anything. No email address becomes readable.
--   * "anon" receives nothing. Every read below requires a signed-in player.
--   * service_role is untouched.
--   * join_or_create_quick_match() keeps its existing auto-start behaviour for Quick Match,
--     so matchmaking between strangers is not changed.

-- =====================================================================================
-- 1. Shared room configuration
-- =====================================================================================
ALTER TABLE public.multiplayer_rooms
    ADD COLUMN IF NOT EXISTS game_mode     TEXT        NOT NULL DEFAULT 'ONLY_TABLE',
    ADD COLUMN IF NOT EXISTS balloon_speed INT         NOT NULL DEFAULT 3,
    ADD COLUMN IF NOT EXISTS starts_at     TIMESTAMPTZ;

-- Drop first so re-running against a table created without them cannot leave a stale CHECK.
ALTER TABLE public.multiplayer_rooms DROP CONSTRAINT IF EXISTS multiplayer_rooms_game_mode_check;
ALTER TABLE public.multiplayer_rooms
    ADD CONSTRAINT multiplayer_rooms_game_mode_check
    CHECK (game_mode IN ('ONLY_TABLE', 'BALLOON_POPUP'));

ALTER TABLE public.multiplayer_rooms DROP CONSTRAINT IF EXISTS multiplayer_rooms_balloon_speed_check;
ALTER TABLE public.multiplayer_rooms
    ADD CONSTRAINT multiplayer_rooms_balloon_speed_check
    CHECK (balloon_speed BETWEEN 1 AND 5);

COMMENT ON COLUMN public.multiplayer_rooms.game_mode IS
    'The ONLY two modes a room can be created with: ONLY_TABLE (normal table questions) or BALLOON_POPUP.';
COMMENT ON COLUMN public.multiplayer_rooms.balloon_speed IS
    '1=VERY LOW, 2=LOW, 3=MEDIUM (default), 4=HIGH, 5=VERY HIGH. Meaningful only when game_mode=BALLOON_POPUP, and identical for both players.';
COMMENT ON COLUMN public.multiplayer_rooms.starts_at IS
    'Server-authoritative match start timestamp. Both phones count down to THIS value, never to a local timer.';

-- =====================================================================================
-- 2. Player presence states
-- =====================================================================================
ALTER TABLE public.multiplayer_players
    ADD COLUMN IF NOT EXISTS player_state      TEXT        NOT NULL DEFAULT 'CONNECTED',
    ADD COLUMN IF NOT EXISTS state_changed_at  TIMESTAMPTZ NOT NULL DEFAULT NOW();

ALTER TABLE public.multiplayer_players DROP CONSTRAINT IF EXISTS multiplayer_players_player_state_check;
ALTER TABLE public.multiplayer_players
    ADD CONSTRAINT multiplayer_players_player_state_check
    CHECK (player_state IN ('CONNECTED', 'DISCONNECTED', 'OFFLINE', 'LEFT'));

COMMENT ON COLUMN public.multiplayer_players.player_state IS
    'CONNECTED = heartbeating. DISCONNECTED = connection lost, grace period running, may still return. OFFLINE = grace period elapsed, confirmed offline, opponent may win by forfeit. LEFT = the player explicitly exited.';

-- is_connected stays in sync with player_state so existing readers keep working.
UPDATE public.multiplayer_players
SET player_state = CASE WHEN is_connected THEN 'CONNECTED' ELSE 'DISCONNECTED' END
WHERE player_state = 'CONNECTED' AND NOT is_connected;

-- =====================================================================================
-- 3. Centrally stored match result
-- =====================================================================================
ALTER TABLE public.multiplayer_matches
    ADD COLUMN IF NOT EXISTS result_reason TEXT;

ALTER TABLE public.multiplayer_matches DROP CONSTRAINT IF EXISTS multiplayer_matches_result_reason_check;
ALTER TABLE public.multiplayer_matches
    ADD CONSTRAINT multiplayer_matches_result_reason_check
    CHECK (result_reason IS NULL OR result_reason IN ('SCORE', 'FORFEIT', 'NO_WINNER'));

COMMENT ON COLUMN public.multiplayer_matches.result_reason IS
    'SCORE = highest score won. FORFEIT = the opponent left or was confirmed offline. NO_WINNER = nobody was left to win. Stored once, centrally, and returned identically to every device.';

-- One live match per room. Guarantees two competing start requests cannot create two matches.
CREATE UNIQUE INDEX IF NOT EXISTS uq_one_active_match_per_room
    ON public.multiplayer_matches (room_id)
    WHERE status = 'ACTIVE';

CREATE INDEX IF NOT EXISTS idx_room_players_state ON public.multiplayer_players (room_id, player_state);
CREATE INDEX IF NOT EXISTS idx_rooms_status_expires ON public.multiplayer_rooms (status, expires_at);

-- =====================================================================================
-- 4. Grants + RLS. Realtime applies RLS, so without SELECT these tables emit nothing.
-- =====================================================================================
GRANT USAGE ON SCHEMA public TO authenticated;
GRANT SELECT ON TABLE public.multiplayer_rooms   TO authenticated;
GRANT SELECT ON TABLE public.multiplayer_matches TO authenticated;

-- Was: USING (EXISTS (... WHERE mp.room_id = mp.room_id ...)) - a column compared to itself,
-- which restricted nothing. Now correlated to the match's own room.
DROP POLICY IF EXISTS "Matches visible to participants" ON public.multiplayer_matches;
CREATE POLICY "Matches visible to participants" ON public.multiplayer_matches
    FOR SELECT TO authenticated
    USING (EXISTS (
        SELECT 1 FROM public.multiplayer_players mp
        WHERE mp.room_id = multiplayer_matches.room_id
          AND mp.user_id = auth.uid()
    ));

-- Tightened from USING (true): a signed-in player now sees only rooms they are actually in.
-- No client reads multiplayer_rooms over REST (join/leave/start all go through RPCs), so this
-- narrows exposure without breaking anything, and still lets Realtime deliver a participant's
-- own room changes.
DROP POLICY IF EXISTS "Rooms visible to authenticated players" ON public.multiplayer_rooms;
CREATE POLICY "Rooms visible to their participants" ON public.multiplayer_rooms
    FOR SELECT TO authenticated
    USING (EXISTS (
        SELECT 1 FROM public.multiplayer_players mp
        WHERE mp.room_id = multiplayer_rooms.id
          AND mp.user_id = auth.uid()
    ));

-- =====================================================================================
-- 5. Presence grace period, in one place
-- =====================================================================================
-- 45 seconds at a 10 second client heartbeat: a single delayed Realtime event, a brief
-- network blip or a slow phone can never cause a false "opponent offline".
CREATE OR REPLACE FUNCTION public.room_offline_grace_seconds()
RETURNS INT
LANGUAGE sql
STABLE
SET search_path = public, extensions, pg_temp
AS $$
    SELECT 45;
$$;

-- =====================================================================================
-- 6. get_room_state - ONE authoritative snapshot
-- =====================================================================================
-- Called when a room is opened, when Realtime reconnects, when the app returns from the
-- background, and after any event the client cannot interpret. It is the answer to "the
-- event was delayed or missed": the server, not the phone, decides what is true.
CREATE OR REPLACE FUNCTION public.get_room_state(p_room_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_room RECORD;
    v_match RECORD;
    v_grace INT := public.room_offline_grace_seconds();
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;

    SELECT * INTO v_room FROM public.multiplayer_rooms WHERE id = p_room_id;
    IF v_room.id IS NULL THEN RAISE EXCEPTION 'Room not found'; END IF;

    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players
        WHERE room_id = p_room_id AND user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a member of this room';
    END IF;

    SELECT * INTO v_match FROM public.multiplayer_matches
    WHERE room_id = p_room_id ORDER BY started_at DESC LIMIT 1;

    RETURN jsonb_build_object(
        'room_id',        v_room.id,
        'room_code',      v_room.room_code,
        'status',         v_room.status,
        'mode',           v_room.mode,
        'game_mode',      v_room.game_mode,
        'balloon_speed',  v_room.balloon_speed,
        'starts_at',      to_char(v_room.starts_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'server_now',     to_char(NOW() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'host_id',        v_room.host_id,
        'is_host',        (v_room.host_id = v_user),
        'max_players',    v_room.max_players,
        'current_players',v_room.current_players,
        'expires_at',     to_char(v_room.expires_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'offline_grace_seconds', v_grace,
        'match_id',       v_match.id,
        'match_status',   v_match.status,
        'total_questions',v_match.total_questions,
        'winner_id',      v_match.winner_id,
        'result_reason',  v_match.result_reason,
        'players', COALESCE((
            SELECT jsonb_agg(jsonb_build_object(
                       'user_id',       p.user_id,
                       'display_name',  p.display_name,
                       'score',         p.score,
                       'correct_count', p.correct_count,
                       'question_index',p.current_question_index,
                       'is_connected',  p.is_connected,
                       'player_state',  p.player_state,
                       'is_host',       (p.user_id = v_room.host_id),
                       'is_self',       (p.user_id = v_user)
                   ) ORDER BY p.joined_at ASC)
            FROM public.multiplayer_players p
            WHERE p.room_id = p_room_id
        ), '[]'::jsonb)
    );
END;
$$;

-- =====================================================================================
-- 7. set_room_game_mode - host only, and locked once the match starts
-- =====================================================================================
CREATE OR REPLACE FUNCTION public.set_room_game_mode(
    p_room_id UUID,
    p_game_mode TEXT,
    p_balloon_speed INT DEFAULT 3
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_room RECORD;
    v_speed INT := COALESCE(p_balloon_speed, 3);
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'set_room_mode', 30);

    IF p_game_mode NOT IN ('ONLY_TABLE', 'BALLOON_POPUP') THEN
        RAISE EXCEPTION 'Unknown game mode. Choose ONLY_TABLE or BALLOON_POPUP.';
    END IF;
    IF v_speed NOT BETWEEN 1 AND 5 THEN
        RAISE EXCEPTION 'Balloon speed must be between 1 (VERY LOW) and 5 (VERY HIGH).';
    END IF;

    -- Locks the row, so this cannot race with start_match().
    SELECT * INTO v_room FROM public.multiplayer_rooms WHERE id = p_room_id FOR UPDATE;
    IF v_room.id IS NULL THEN RAISE EXCEPTION 'Room not found'; END IF;

    IF v_room.host_id <> v_user THEN
        RAISE EXCEPTION 'Only the room host can choose the game mode.';
    END IF;
    IF v_room.status <> 'WAITING' OR v_room.starts_at IS NOT NULL THEN
        RAISE EXCEPTION 'The match has already started, so the game mode and speed are locked.';
    END IF;
    IF EXISTS (SELECT 1 FROM public.multiplayer_matches WHERE room_id = p_room_id) THEN
        RAISE EXCEPTION 'The match has already started, so the game mode and speed are locked.';
    END IF;

    UPDATE public.multiplayer_rooms
    SET game_mode     = p_game_mode,
        balloon_speed = v_speed,
        updated_at    = NOW()
    WHERE id = p_room_id;

    RETURN public.get_room_state(p_room_id);
END;
$$;

-- =====================================================================================
-- 8. start_match - THE only way a private room's match begins
-- =====================================================================================
-- Atomic:      SELECT ... FOR UPDATE serialises competing requests on the room row.
-- Idempotent:  a second call returns the SAME match; it never creates another one and never
--              resets questions, scores or the start timestamp.
-- Authorised:  only the host may start, and only with at least two players actually present.
CREATE OR REPLACE FUNCTION public.start_match(p_room_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_room RECORD;
    v_match RECORD;
    v_present INT;
    v_start TIMESTAMPTZ;
    v_countdown INT := 5;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'start_match', 12);

    SELECT * INTO v_room FROM public.multiplayer_rooms WHERE id = p_room_id FOR UPDATE;
    IF v_room.id IS NULL THEN RAISE EXCEPTION 'Room not found'; END IF;

    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players WHERE room_id = p_room_id AND user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a member of this room';
    END IF;

    IF v_room.host_id <> v_user THEN
        RAISE EXCEPTION 'Only the room host can start the match.';
    END IF;

    IF v_room.status IN ('FINISHED', 'CANCELLED') THEN
        RAISE EXCEPTION 'This room is closed. Please create a new room.';
    END IF;

    -- Already started: return the existing match untouched. This is what makes a duplicate
    -- network request, a double tap or a retry harmless.
    IF v_room.starts_at IS NOT NULL OR v_room.status IN ('COUNTDOWN', 'ACTIVE') THEN
        RETURN public.get_room_state(p_room_id);
    END IF;

    -- Real players only. A departed player does not count, and nobody is ever simulated.
    SELECT COUNT(*) INTO v_present
    FROM public.multiplayer_players
    WHERE room_id = p_room_id
      AND player_state IN ('CONNECTED', 'DISCONNECTED');

    IF v_present < 2 THEN
        RAISE EXCEPTION 'Waiting for a second player to join before the match can start.';
    END IF;

    -- One shared, server-issued start time. Both phones count down to this instant.
    v_start := NOW() + (v_countdown * INTERVAL '1 second');

    SELECT * INTO v_match FROM public.multiplayer_matches
    WHERE room_id = p_room_id AND status = 'ACTIVE'
    FOR UPDATE;

    IF v_match.id IS NULL THEN
        INSERT INTO public.multiplayer_matches (room_id, total_questions, time_limit_seconds, status, started_at)
        VALUES (p_room_id, 20, 180, 'ACTIVE', v_start)
        RETURNING * INTO v_match;
        PERFORM public.generate_match_questions(v_match.id, 20);
    ELSE
        -- Reuse the existing match; never regenerate questions, which would desync the players.
        UPDATE public.multiplayer_matches SET started_at = v_start, status = 'ACTIVE'
        WHERE id = v_match.id;
        IF NOT EXISTS (SELECT 1 FROM public.match_questions WHERE match_id = v_match.id) THEN
            PERFORM public.generate_match_questions(v_match.id, 20);
        END IF;
    END IF;

    UPDATE public.multiplayer_rooms
    SET status     = 'COUNTDOWN',
        starts_at  = v_start,
        updated_at = NOW()
    WHERE id = p_room_id;

    -- Everyone present at the start begins connected and level.
    UPDATE public.multiplayer_players
    SET is_connected     = TRUE,
        player_state     = 'CONNECTED',
        last_heartbeat   = NOW(),
        state_changed_at = NOW()
    WHERE room_id = p_room_id
      AND player_state <> 'LEFT';

    RETURN public.get_room_state(p_room_id);
END;
$$;

-- =====================================================================================
-- 9. heartbeat_room - presence, and the ONLY place a player is confirmed OFFLINE
-- =====================================================================================
-- Confirms stale opponents in the same call, so the decision is made from server time and
-- from every participant's heartbeat - never from one phone's opinion about another's.
CREATE OR REPLACE FUNCTION public.heartbeat_room(p_room_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user  UUID := auth.uid();
    v_grace INT := public.room_offline_grace_seconds();
    v_room  RECORD;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;

    SELECT id, status INTO v_room FROM public.multiplayer_rooms WHERE id = p_room_id;
    IF v_room.id IS NULL THEN RAISE EXCEPTION 'Room not found'; END IF;

    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players WHERE room_id = p_room_id AND user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a member of this room';
    END IF;

    -- Reconnecting inside the grace period restores the player exactly where they were:
    -- score, correct_count and current_question_index are never touched here.
    UPDATE public.multiplayer_players
    SET is_connected     = TRUE,
        player_state     = 'CONNECTED',
        last_heartbeat   = NOW(),
        state_changed_at = CASE WHEN player_state <> 'CONNECTED' THEN NOW() ELSE state_changed_at END
    WHERE room_id = p_room_id AND user_id = v_user AND player_state <> 'LEFT';

    -- DISCONNECTED -> OFFLINE only after the grace period has really elapsed.
    UPDATE public.multiplayer_players
    SET player_state     = 'OFFLINE',
        is_connected     = FALSE,
        state_changed_at = NOW()
    WHERE room_id = p_room_id
      AND user_id <> v_user
      AND player_state = 'DISCONNECTED'
      AND last_heartbeat < NOW() - (v_grace * INTERVAL '1 second');

    -- A player whose heartbeats simply stopped (killed app, lost network) is first marked
    -- DISCONNECTED, then OFFLINE on a later call once the grace period has elapsed.
    UPDATE public.multiplayer_players
    SET player_state     = 'DISCONNECTED',
        is_connected     = FALSE,
        state_changed_at = NOW()
    WHERE room_id = p_room_id
      AND user_id <> v_user
      AND player_state = 'CONNECTED'
      AND last_heartbeat < NOW() - (v_grace * INTERVAL '1 second');

    -- Move the room to ACTIVE once the shared countdown has elapsed.
    UPDATE public.multiplayer_rooms
    SET status = 'ACTIVE', updated_at = NOW()
    WHERE id = p_room_id AND status = 'COUNTDOWN' AND starts_at IS NOT NULL AND starts_at <= NOW();

    RETURN public.get_room_state(p_room_id);
END;
$$;

-- =====================================================================================
-- 10. mark_room_disconnected - a temporary loss, NOT a departure
-- =====================================================================================
CREATE OR REPLACE FUNCTION public.mark_room_disconnected(p_room_id UUID)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user UUID := auth.uid();
BEGIN
    IF v_user IS NULL THEN RETURN; END IF;
    UPDATE public.multiplayer_players
    SET is_connected     = FALSE,
        player_state     = 'DISCONNECTED',
        state_changed_at = NOW()
    WHERE room_id = p_room_id
      AND user_id = v_user
      AND player_state = 'CONNECTED';
END;
$$;

-- =====================================================================================
-- 11. leave_or_disconnect_room - an explicit exit is RECORDED, not erased
-- =====================================================================================
-- Before: a permanent leave DELETEd the player row, which destroyed the record of who was in
-- the match, made the opponent's forfeit unprovable, and left the remaining phone with no
-- explanation. Now the row is kept and marked LEFT once a match exists; it is still deleted
-- for a room that never started, so lobbies do not fill up with abandoned seats.
CREATE OR REPLACE FUNCTION public.leave_or_disconnect_room(p_room_id UUID, p_permanent BOOLEAN DEFAULT TRUE)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_started BOOLEAN;
BEGIN
    IF v_user IS NULL THEN RETURN; END IF;

    SELECT EXISTS (SELECT 1 FROM public.multiplayer_matches WHERE room_id = p_room_id)
      INTO v_started;

    IF p_permanent THEN
        IF v_started THEN
            UPDATE public.multiplayer_players
            SET is_connected     = FALSE,
                player_state     = 'LEFT',
                state_changed_at = NOW()
            WHERE room_id = p_room_id AND user_id = v_user;
        ELSE
            DELETE FROM public.multiplayer_players WHERE room_id = p_room_id AND user_id = v_user;
        END IF;

        UPDATE public.multiplayer_rooms
        SET status = CASE
                WHEN status = 'WAITING' AND NOT EXISTS (
                    SELECT 1 FROM public.multiplayer_players WHERE room_id = p_room_id
                ) THEN 'CANCELLED'
                ELSE status
            END,
            updated_at = NOW()
        WHERE id = p_room_id;
    ELSE
        UPDATE public.multiplayer_players
        SET is_connected     = FALSE,
            player_state     = 'DISCONNECTED',
            state_changed_at = NOW()
        WHERE room_id = p_room_id AND user_id = v_user AND player_state <> 'LEFT';
    END IF;
END;
$$;

-- =====================================================================================
-- 12. create_private_room - now carries the shared game configuration
-- =====================================================================================
-- Signature grows from (text) to (text, text, int); every parameter has a default, so the
-- existing one-argument call from the app keeps working unchanged.
DROP FUNCTION IF EXISTS public.create_private_room(TEXT);

CREATE OR REPLACE FUNCTION public.create_private_room(
    p_mode TEXT DEFAULT 'FRIEND_1V1',
    p_game_mode TEXT DEFAULT 'ONLY_TABLE',
    p_balloon_speed INT DEFAULT 3
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user UUID := auth.uid();
    v_name TEXT;
    v_code TEXT;
    v_max_players INT;
    v_room RECORD;
    v_attempt INT;
    v_speed INT := COALESCE(p_balloon_speed, 3);
    v_game_mode TEXT := COALESCE(p_game_mode, 'ONLY_TABLE');
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;
    PERFORM public.enforce_rate_limit(v_user, 'create_room', 12);

    IF v_game_mode NOT IN ('ONLY_TABLE', 'BALLOON_POPUP') THEN
        RAISE EXCEPTION 'Unknown game mode. Choose ONLY_TABLE or BALLOON_POPUP.';
    END IF;
    IF v_speed NOT BETWEEN 1 AND 5 THEN
        RAISE EXCEPTION 'Balloon speed must be between 1 (VERY LOW) and 5 (VERY HIGH).';
    END IF;

    SELECT display_name INTO v_name FROM public.user_profiles WHERE user_id = v_user;
    v_name := COALESCE(v_name, 'Player');
    v_max_players := CASE
        WHEN p_mode = 'GROUP_4' THEN 4
        WHEN p_mode = 'GROUP_8' THEN 8
        WHEN p_mode = 'GROUP_10' THEN 10
        ELSE 2
    END;

    -- Secure room code from the CSPRNG, schema-qualified (see migration 006), retried on
    -- collision instead of failing.
    FOR v_attempt IN 1..5 LOOP
        BEGIN
            v_code := UPPER(SUBSTRING(ENCODE(extensions.gen_random_bytes(4), 'hex'), 1, 6));
            INSERT INTO public.multiplayer_rooms
                (room_code, host_id, mode, max_players, status, game_mode, balloon_speed)
            VALUES
                (v_code, v_user, p_mode, v_max_players, 'WAITING', v_game_mode, v_speed)
            RETURNING * INTO v_room;
            EXIT;
        EXCEPTION
            WHEN unique_violation THEN
                IF v_attempt = 5 THEN
                    RAISE EXCEPTION 'Could not allocate a unique room code. Please try again.';
                END IF;
        END;
    END LOOP;

    INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
    VALUES (v_room.id, v_user, v_name);

    -- match_id stays NULL here on purpose: the match is created by start_match(), when the
    -- host presses START, so BOTH phones learn about it from the same server row.
    RETURN jsonb_build_object(
        'room_id',       v_room.id,
        'room_code',     v_room.room_code,
        'match_id',      NULL,
        'status',        'WAITING',
        'host_id',       v_room.host_id,
        'is_host',       TRUE,
        'game_mode',     v_room.game_mode,
        'balloon_speed', v_room.balloon_speed,
        'starts_at',     NULL
    );
END;
$$;

-- =====================================================================================
-- 13. join_room_by_code - no more accidental auto-start of a private room
-- =====================================================================================
-- The old body created the match the instant the room filled and returned its id to the
-- joiner alone. That was the synchronisation bug. A private room now waits for the host's
-- explicit start_match(); reconnecting to a room that already started still returns the
-- existing match so nothing is lost.
CREATE OR REPLACE FUNCTION public.join_room_by_code(p_room_code TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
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
      AND status IN ('WAITING', 'COUNTDOWN', 'ACTIVE')
    FOR UPDATE;

    IF v_room.id IS NULL THEN RAISE EXCEPTION 'Room not found or expired'; END IF;

    IF NOT EXISTS (SELECT 1 FROM public.multiplayer_players WHERE room_id = v_room.id AND user_id = v_user) THEN
        IF v_room.current_players >= v_room.max_players THEN
            RAISE EXCEPTION 'Room is already full';
        END IF;
        IF v_room.status <> 'WAITING' THEN
            RAISE EXCEPTION 'That match has already started. Ask your friend for a new room code.';
        END IF;
        INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
        VALUES (v_room.id, v_user, v_name);
    ELSE
        -- Reconnect: restore presence, keep score and progress.
        UPDATE public.multiplayer_players
        SET is_connected     = TRUE,
            player_state     = CASE WHEN player_state = 'LEFT' THEN 'LEFT' ELSE 'CONNECTED' END,
            last_heartbeat   = NOW(),
            state_changed_at = NOW()
        WHERE room_id = v_room.id AND user_id = v_user;
    END IF;

    SELECT id INTO v_match_id FROM public.multiplayer_matches
    WHERE room_id = v_room.id ORDER BY started_at DESC LIMIT 1;

    RETURN jsonb_build_object(
        'room_id',       v_room.id,
        'room_code',     v_room.room_code,
        'match_id',      v_match_id,
        'status',        (SELECT status FROM public.multiplayer_rooms WHERE id = v_room.id),
        'host_id',       v_room.host_id,
        'is_host',       (v_room.host_id = v_user),
        'game_mode',     v_room.game_mode,
        'balloon_speed', v_room.balloon_speed,
        'starts_at',     to_char(
                            (SELECT starts_at FROM public.multiplayer_rooms WHERE id = v_room.id)
                            AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
    );
END;
$$;

-- =====================================================================================
-- 14. finalize_match - forfeit support, one winner, stored centrally
-- =====================================================================================
-- Keeps the existing rewards guard and reward amounts exactly as they were, and adds:
--   * a participant check,
--   * a win by forfeit when the opponent LEFT or was confirmed OFFLINE,
--   * NO_WINNER when nobody is left, so both players can never be declared the winner,
--   * a stored result that every later call returns unchanged.
CREATE OR REPLACE FUNCTION public.finalize_match(p_match_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_user   UUID := auth.uid();
    v_match  RECORD;
    v_winner RECORD;
    v_active INT;
    v_gone   INT;
    v_reason TEXT;
BEGIN
    IF v_user IS NULL THEN RAISE EXCEPTION 'Not authenticated'; END IF;

    SELECT * INTO v_match FROM public.multiplayer_matches WHERE id = p_match_id FOR UPDATE;
    IF v_match.id IS NULL THEN RAISE EXCEPTION 'Match not found'; END IF;

    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players
        WHERE room_id = v_match.room_id AND user_id = v_user
    ) THEN
        RAISE EXCEPTION 'Not a participant in this match';
    END IF;

    -- Already finalised: return the STORED result. Recomputing could name a different winner
    -- if scores moved afterwards, which is how two devices end up disagreeing.
    IF v_match.rewards_distributed OR v_match.status = 'COMPLETED' THEN
        SELECT * INTO v_winner FROM public.multiplayer_players
        WHERE room_id = v_match.room_id AND user_id = v_match.winner_id;

        RETURN jsonb_build_object(
            'match_id',      p_match_id,
            'winner_id',     v_match.winner_id,
            'winner_name',   v_winner.display_name,
            'winner_score',  COALESCE(v_winner.score, 0),
            'result_reason', COALESCE(v_match.result_reason, 'SCORE'),
            'already_final', TRUE
        );
    END IF;

    SELECT COUNT(*) INTO v_active FROM public.multiplayer_players
    WHERE room_id = v_match.room_id AND player_state NOT IN ('LEFT', 'OFFLINE');

    SELECT COUNT(*) INTO v_gone FROM public.multiplayer_players
    WHERE room_id = v_match.room_id AND player_state IN ('LEFT', 'OFFLINE');

    IF v_active = 0 THEN
        -- Nobody is left to win. No winner, no rewards - and never two winners.
        v_reason := 'NO_WINNER';
        UPDATE public.multiplayer_matches
        SET status = 'COMPLETED', ended_at = NOW(), rewards_distributed = TRUE,
            winner_id = NULL, result_reason = v_reason
        WHERE id = p_match_id;
        UPDATE public.multiplayer_rooms SET status = 'FINISHED', updated_at = NOW()
        WHERE id = v_match.room_id;

        RETURN jsonb_build_object(
            'match_id', p_match_id, 'winner_id', NULL, 'winner_name', NULL,
            'winner_score', 0, 'result_reason', v_reason, 'already_final', FALSE
        );
    END IF;

    IF v_active = 1 AND v_gone > 0 THEN
        -- Win by forfeit: the one remaining player wins regardless of score.
        v_reason := 'FORFEIT';
        SELECT * INTO v_winner FROM public.multiplayer_players
        WHERE room_id = v_match.room_id AND player_state NOT IN ('LEFT', 'OFFLINE')
        LIMIT 1;
    ELSE
        -- Normal result: highest score, then accuracy, then earliest join.
        v_reason := 'SCORE';
        SELECT * INTO v_winner FROM public.multiplayer_players
        WHERE room_id = v_match.room_id AND player_state NOT IN ('LEFT', 'OFFLINE')
        ORDER BY score DESC, correct_count DESC, joined_at ASC
        LIMIT 1;
    END IF;

    UPDATE public.multiplayer_matches
    SET status = 'COMPLETED', ended_at = NOW(), rewards_distributed = TRUE,
        winner_id = v_winner.user_id, result_reason = v_reason
    WHERE id = p_match_id;

    UPDATE public.multiplayer_rooms SET status = 'FINISHED', updated_at = NOW()
    WHERE id = v_match.room_id;

    -- Reward amounts, claim key and profile/stat updates are unchanged from migration 004.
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

    RETURN jsonb_build_object(
        'match_id',      p_match_id,
        'winner_id',     v_winner.user_id,
        'winner_name',   v_winner.display_name,
        'winner_score',  COALESCE(v_winner.score, 0),
        'result_reason', v_reason,
        'already_final', FALSE
    );
END;
$$;

-- =====================================================================================
-- 15. Backfill + grants on the new functions
-- =====================================================================================
UPDATE public.multiplayer_rooms r
SET starts_at = m.started_at
FROM public.multiplayer_matches m
WHERE m.room_id = r.id AND r.starts_at IS NULL;

REVOKE ALL ON FUNCTION public.room_offline_grace_seconds()      FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.get_room_state(UUID)              FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.set_room_game_mode(UUID, TEXT, INT) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.start_match(UUID)                 FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.heartbeat_room(UUID)              FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.mark_room_disconnected(UUID)      FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.get_room_state(UUID)               TO authenticated;
GRANT EXECUTE ON FUNCTION public.set_room_game_mode(UUID, TEXT, INT) TO authenticated;
GRANT EXECUTE ON FUNCTION public.start_match(UUID)                  TO authenticated;
GRANT EXECUTE ON FUNCTION public.heartbeat_room(UUID)               TO authenticated;
GRANT EXECUTE ON FUNCTION public.mark_room_disconnected(UUID)       TO authenticated;

-- =====================================================================================
-- 16. Prove the migration landed
-- =====================================================================================
DO $$
DECLARE
    v_missing TEXT;
BEGIN
    SELECT string_agg(f.name, ', ') INTO v_missing
    FROM (VALUES
        ('get_room_state'), ('set_room_game_mode'), ('start_match'),
        ('heartbeat_room'), ('mark_room_disconnected'), ('room_offline_grace_seconds')
    ) AS f(name)
    WHERE NOT EXISTS (
        SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public' AND p.proname = f.name
    );

    IF v_missing IS NOT NULL THEN
        RAISE EXCEPTION 'Migration 008 incomplete. Missing functions: %', v_missing;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'multiplayer_rooms' AND column_name = 'starts_at'
    ) THEN
        RAISE EXCEPTION 'Migration 008 incomplete: multiplayer_rooms.starts_at is missing';
    END IF;

    IF NOT has_table_privilege('authenticated', 'public.multiplayer_rooms', 'SELECT') THEN
        RAISE EXCEPTION 'Migration 008 incomplete: Realtime cannot read multiplayer_rooms';
    END IF;

    IF NOT has_table_privilege('authenticated', 'public.multiplayer_matches', 'SELECT') THEN
        RAISE EXCEPTION 'Migration 008 incomplete: Realtime cannot read multiplayer_matches';
    END IF;

    IF has_table_privilege('anon', 'public.multiplayer_rooms', 'SELECT') THEN
        RAISE EXCEPTION 'Migration 008 over-granted: anon must not read multiplayer_rooms';
    END IF;
END;
$$;
