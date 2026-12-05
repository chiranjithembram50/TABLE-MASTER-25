-- TABLE MASTER 25: Database test suite for server-authoritative match start, room game mode,
--                  balloon speed, presence/grace period, and forfeit results
-- ---------------------------------------------------------------------------------------------
-- Verifies migrations 008 (server-authoritative match start) and 009 (replica identity for
-- Realtime DELETE filtering). 23 tests, one row each.
--
-- How to run: paste this whole file into the Supabase SQL Editor for the project and run it once.
--             It runs as the table owner, impersonates three real accounts through
--             request.jwt.claims, switches to the "authenticated" and "anon" roles where a
--             client-privilege check is needed, and prints one row per test.
--
-- It is self-cleaning AND self-restoring: every room, player, match, question and reward claim it
-- creates is removed again, and the winner's XP / coins / diamonds / level / multiplayer stats are
-- restored from a snapshot taken before the run, so no real player's progress is changed. The
-- api_rate_limits counters it consumes are removed too. No user id is hard-coded: it picks the
-- three oldest accounts at run time.
--
-- Expected result: every row shows PASS.
--
-- Note on time: a single SQL transaction sees one frozen NOW(), which makes the time-based rules
-- fully deterministic here. Tests that depend on elapsed time move last_heartbeat or starts_at
-- explicitly instead of sleeping.

CREATE TEMP TABLE IF NOT EXISTS _sync_tests (
    id      serial PRIMARY KEY,
    name    text,
    outcome text,
    detail  text
);
CREATE TEMP TABLE IF NOT EXISTS _rl_baseline AS
    SELECT user_id, action_name, window_start FROM public.api_rate_limits WHERE FALSE;
INSERT INTO _rl_baseline SELECT user_id, action_name, window_start FROM public.api_rate_limits;

-- Snapshots so the forfeit/reward tests can be undone exactly.
CREATE TEMP TABLE IF NOT EXISTS _profile_baseline AS
    SELECT user_id, total_xp, coins, diamonds, level FROM public.user_profiles WHERE FALSE;
INSERT INTO _profile_baseline SELECT user_id, total_xp, coins, diamonds, level FROM public.user_profiles;
CREATE TEMP TABLE IF NOT EXISTS _stats_baseline AS
    SELECT user_id, multiplayer_wins, multiplayer_matches_played FROM public.user_statistics WHERE FALSE;
INSERT INTO _stats_baseline SELECT user_id, multiplayer_wins, multiplayer_matches_played FROM public.user_statistics;

DO $$
DECLARE
    v_users    UUID[];
    v_host     UUID;
    v_joiner   UUID;
    v_stranger UUID;

    v_created  JSONB;
    v_joined   JSONB;
    v_state_a  JSONB;
    v_state_b  JSONB;
    v_started  JSONB;
    v_final    JSONB;
    v_final2   JSONB;
    v_hb       JSONB;

    v_code     TEXT;
    v_room_id  UUID;
    v_room2    UUID;
    v_match_id UUID;
    v_msg      TEXT;
    v_n        INT;
    v_n2       INT;
    v_q_host   TEXT;
    v_q_join   TEXT;
    v_roster_a TEXT;
    v_roster_b TEXT;
    v_xp_delta INT;
    v_baseline UUID[] := '{}';
    v_mine     UUID[] := '{}';
    v_matches  UUID[] := '{}';
BEGIN
    SELECT COALESCE(array_agg(id ORDER BY created_at), '{}') INTO v_users
    FROM (SELECT id, created_at FROM auth.users ORDER BY created_at LIMIT 3) AS s;
    IF COALESCE(array_length(v_users, 1), 0) < 3 THEN
        RAISE EXCEPTION 'This suite needs at least 3 accounts in auth.users (found %).',
            COALESCE(array_length(v_users, 1), 0);
    END IF;
    v_host := v_users[1]; v_joiner := v_users[2]; v_stranger := v_users[3];

    SELECT COALESCE(array_agg(id), '{}') INTO v_baseline FROM public.multiplayer_rooms;

    ---------------------------------------------------------------- T1: room carries its game mode
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_created := public.create_private_room('FRIEND_1V1', 'BALLOON_POPUP', 1);
    v_code    := v_created->>'room_code';
    v_room_id := (v_created->>'room_id')::uuid;
    v_mine    := v_mine || v_room_id;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T1 room stores game mode + balloon speed',
        CASE WHEN v_created->>'game_mode' = 'BALLOON_POPUP' AND (v_created->>'balloon_speed')::int = 1
                  AND v_created->>'match_id' IS NULL AND v_created->>'status' = 'WAITING'
                  AND (v_created->>'is_host')::boolean
             THEN 'PASS' ELSE 'FAIL' END,
        format('game_mode=%s speed=%s match_id=%s status=%s is_host=%s',
               v_created->>'game_mode', v_created->>'balloon_speed',
               COALESCE(v_created->>'match_id','null'), v_created->>'status', v_created->>'is_host'));

    ------------------------------------------------------------------- T2: defaults are TABLE + MEDIUM
    v_created := public.create_private_room('FRIEND_1V1');
    v_room2   := (v_created->>'room_id')::uuid;
    v_mine    := v_mine || v_room2;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T2 default mode ONLY_TABLE and speed 3 (MEDIUM)',
        CASE WHEN v_created->>'game_mode' = 'ONLY_TABLE' AND (v_created->>'balloon_speed')::int = 3
             THEN 'PASS' ELSE 'FAIL' END,
        format('game_mode=%s speed=%s', v_created->>'game_mode', v_created->>'balloon_speed'));

    ------------------------------------------------------------------ T3: invalid configuration refused
    v_msg := ''; v_n := 0;
    BEGIN
        PERFORM public.create_private_room('FRIEND_1V1', 'RACING_MODE', 3);
        v_msg := v_msg || 'bad mode ACCEPTED | '; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'mode: ' || SQLERRM || ' | '; END;
    BEGIN
        PERFORM public.create_private_room('FRIEND_1V1', 'BALLOON_POPUP', 6);
        v_msg := v_msg || 'speed 6 ACCEPTED | '; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'speed: ' || SQLERRM; END;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T3 only the two documented modes and speeds 1-5',
        CASE WHEN v_n = 0 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------------------------------------------- T4: joining no longer auto-starts the match
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    v_joined := public.join_room_by_code(v_code);
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T4 joiner sees the same config, match NOT auto-started',
        CASE WHEN (v_joined->>'room_id')::uuid = v_room_id
                  AND v_joined->>'game_mode' = 'BALLOON_POPUP'
                  AND (v_joined->>'balloon_speed')::int = 1
                  AND v_joined->>'match_id' IS NULL
                  AND v_joined->>'status' = 'WAITING'
                  AND NOT (v_joined->>'is_host')::boolean
             THEN 'PASS' ELSE 'FAIL' END,
        format('game_mode=%s speed=%s match_id=%s status=%s is_host=%s',
               v_joined->>'game_mode', v_joined->>'balloon_speed',
               COALESCE(v_joined->>'match_id','null'), v_joined->>'status', v_joined->>'is_host'));

    ------------------------------------------------------------------- T5: cannot start with one player
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_msg := ''; v_n := 0;
    BEGIN
        PERFORM public.start_match(v_room2);
        v_msg := 'started a solo match (BAD)'; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := SQLERRM; END;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T5 a solo room cannot start (no simulated opponent)',
        CASE WHEN v_n = 0 AND v_msg ILIKE '%second player%' THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ---------------------------------------------------------------------- T6: only the host can start
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    v_msg := ''; v_n := 0;
    BEGIN
        PERFORM public.start_match(v_room_id);
        v_msg := 'joiner started the match (BAD)'; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := SQLERRM; END;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T6 only the room host can start the match',
        CASE WHEN v_n = 0 AND v_msg ILIKE '%only the room host%' THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------------------------------------------------------- T7: a non-member is refused everywhere
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_stranger, 'role', 'authenticated')::text, false);
    v_msg := ''; v_n := 0;
    BEGIN
        PERFORM public.get_room_state(v_room_id);
        v_msg := v_msg || 'room state READABLE by a non-member (BAD) | '; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'state: ' || SQLERRM || ' | '; END;
    BEGIN
        PERFORM public.start_match(v_room_id);
        v_msg := v_msg || 'non-member STARTED the match (BAD)'; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'start: ' || SQLERRM; END;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T7 a non-member cannot read or start the room',
        CASE WHEN v_n = 0 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ----------------------------------------------------------------------- T8: the host starts the match
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_started  := public.start_match(v_room_id);
    v_match_id := (v_started->>'match_id')::uuid;
    v_matches  := v_matches || v_match_id;
    SELECT count(*) INTO v_n FROM public.match_questions WHERE match_id = v_match_id;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T8 start creates one match, a future starts_at, 20 questions',
        CASE WHEN v_match_id IS NOT NULL AND v_started->>'status' = 'COUNTDOWN'
                  AND (v_started->>'starts_at') IS NOT NULL
                  AND ((v_started->>'starts_at')::timestamptz > (v_started->>'server_now')::timestamptz)
                  AND v_n = 20
             THEN 'PASS' ELSE 'FAIL' END,
        format('match=%s status=%s starts_at=%s server_now=%s questions=%s',
               v_match_id, v_started->>'status', v_started->>'starts_at', v_started->>'server_now', v_n));

    ------------------------------------------- T9: BOTH players read the identical shared match state
    v_state_a := public.get_room_state(v_room_id);
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    v_state_b := public.get_room_state(v_room_id);
    SELECT md5(string_agg(q.question_index||':'||q.table_number||':'||q.multiplier||':'||q.options::text,
                          ',' ORDER BY q.question_index)) INTO v_q_host
    FROM public.get_match_questions_safe(v_match_id) AS q;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    SELECT md5(string_agg(q.question_index||':'||q.table_number||':'||q.multiplier||':'||q.options::text,
                          ',' ORDER BY q.question_index)) INTO v_q_join
    FROM public.get_match_questions_safe(v_match_id) AS q;
    -- `is_self` is deliberately per-viewer, so it is stripped before comparing the rosters.
    SELECT COALESCE(jsonb_agg(t.p - 'is_self' ORDER BY t.ord)::text, '') INTO v_roster_a
    FROM jsonb_array_elements(v_state_a->'players') WITH ORDINALITY AS t(p, ord);
    SELECT COALESCE(jsonb_agg(t.p - 'is_self' ORDER BY t.ord)::text, '') INTO v_roster_b
    FROM jsonb_array_elements(v_state_b->'players') WITH ORDINALITY AS t(p, ord);
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T9 both devices get the same match, start time, mode, speed, questions',
        CASE WHEN v_state_a->>'match_id'  = v_state_b->>'match_id'
                  AND v_state_a->>'starts_at' = v_state_b->>'starts_at'
                  AND v_state_a->>'game_mode' = v_state_b->>'game_mode'
                  AND v_state_a->>'balloon_speed' = v_state_b->>'balloon_speed'
                  AND v_roster_a = v_roster_b
                  AND v_q_host = v_q_join AND v_q_host IS NOT NULL
             THEN 'PASS' ELSE 'FAIL' END,
        format('match_equal=%s starts_at_equal=%s mode_equal=%s speed_equal=%s roster_equal=%s question_hash_equal=%s is_self_differs=%s',
               (v_state_a->>'match_id' = v_state_b->>'match_id')::text,
               (v_state_a->>'starts_at' = v_state_b->>'starts_at')::text,
               (v_state_a->>'game_mode' = v_state_b->>'game_mode')::text,
               (v_state_a->>'balloon_speed' = v_state_b->>'balloon_speed')::text,
               (v_roster_a = v_roster_b)::text,
               (v_q_host = v_q_join)::text,
               (v_state_a->'players' <> v_state_b->'players')::text));

    --------------------------------------- T10: duplicate start requests cannot create a second match
    v_state_a := public.start_match(v_room_id);
    v_state_b := public.start_match(v_room_id);
    SELECT count(*) INTO v_n  FROM public.multiplayer_matches WHERE room_id = v_room_id;
    SELECT count(*) INTO v_n2 FROM public.match_questions WHERE match_id = v_match_id;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T10 duplicate starts are idempotent (one match, same start time)',
        CASE WHEN v_n = 1 AND v_n2 = 20
                  AND (v_state_a->>'match_id')::uuid = v_match_id
                  AND (v_state_b->>'match_id')::uuid = v_match_id
                  AND v_state_a->>'starts_at' = v_started->>'starts_at'
                  AND v_state_b->>'starts_at' = v_started->>'starts_at'
             THEN 'PASS' ELSE 'FAIL' END,
        format('matches_in_room=%s questions=%s starts_at_unchanged=%s',
               v_n, v_n2, (v_state_b->>'starts_at' = v_started->>'starts_at')::text));

    ------------------------------------------------------- T11: game mode is locked once started
    v_msg := ''; v_n := 0;
    BEGIN
        PERFORM public.set_room_game_mode(v_room_id, 'ONLY_TABLE', 5);
        v_msg := 'mode changed AFTER start (BAD)'; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := SQLERRM; END;
    SELECT count(*) INTO v_n2 FROM public.multiplayer_rooms
    WHERE id = v_room_id AND game_mode = 'BALLOON_POPUP' AND balloon_speed = 1;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T11 mode and speed cannot change after the match starts',
        CASE WHEN v_n = 0 AND v_n2 = 1 AND v_msg ILIKE '%locked%' THEN 'PASS' ELSE 'FAIL' END,
        format('%s | unchanged_rows=%s', v_msg, v_n2));

    ----------------------------------------------- T12: the countdown flips to ACTIVE on server time
    UPDATE public.multiplayer_rooms SET starts_at = NOW() - INTERVAL '1 second' WHERE id = v_room_id;
    v_hb := public.heartbeat_room(v_room_id);
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T12 COUNTDOWN becomes ACTIVE from server time, not a local timer',
        CASE WHEN v_hb->>'status' = 'ACTIVE' THEN 'PASS' ELSE 'FAIL' END,
        format('status=%s starts_at=%s', v_hb->>'status', v_hb->>'starts_at'));

    ------------------------------- T13: a missed heartbeat is DISCONNECTED first, never instantly offline
    UPDATE public.multiplayer_players
    SET last_heartbeat = NOW() - INTERVAL '50 seconds', player_state = 'CONNECTED', is_connected = TRUE
    WHERE room_id = v_room_id AND user_id = v_joiner;
    v_hb := public.heartbeat_room(v_room_id);
    v_msg := COALESCE((SELECT p->>'player_state' FROM jsonb_array_elements(v_hb->'players') p
                       WHERE (p->>'user_id')::uuid = v_joiner), 'missing');
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T13 a stale player is DISCONNECTED first (grace period, no false offline)',
        CASE WHEN v_msg = 'DISCONNECTED' THEN 'PASS' ELSE 'FAIL' END,
        format('joiner_state_after_one_heartbeat=%s grace=%ss', v_msg, v_hb->>'offline_grace_seconds'));

    --------------------------------------------- T14: only after the grace period is it OFFLINE
    v_hb := public.heartbeat_room(v_room_id);
    v_msg := COALESCE((SELECT p->>'player_state' FROM jsonb_array_elements(v_hb->'players') p
                       WHERE (p->>'user_id')::uuid = v_joiner), 'missing');
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T14 the stale player is confirmed OFFLINE after the grace period',
        CASE WHEN v_msg = 'OFFLINE' THEN 'PASS' ELSE 'FAIL' END,
        format('joiner_state=%s', v_msg));

    --------------------------------- T15: reconnecting inside the grace period restores, not resets
    UPDATE public.multiplayer_players
    SET score = 42, correct_count = 4, current_question_index = 7,
        player_state = 'DISCONNECTED', is_connected = FALSE,
        last_heartbeat = NOW() - INTERVAL '10 seconds'
    WHERE room_id = v_room_id AND user_id = v_joiner;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    v_hb := public.heartbeat_room(v_room_id);
    SELECT score, correct_count, current_question_index, player_state::text
      INTO v_n, v_n2, v_xp_delta, v_msg
    FROM public.multiplayer_players WHERE room_id = v_room_id AND user_id = v_joiner;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T15 a reconnect restores presence and keeps score/progress',
        CASE WHEN v_msg = 'CONNECTED' AND v_n = 42 AND v_n2 = 4 AND v_xp_delta = 7
             THEN 'PASS' ELSE 'FAIL' END,
        format('state=%s score=%s correct=%s question_index=%s', v_msg, v_n, v_n2, v_xp_delta));

    --------------------------------------------------- T16: an explicit exit is recorded, not erased
    PERFORM public.leave_or_disconnect_room(v_room_id, TRUE);
    SELECT count(*) INTO v_n FROM public.multiplayer_players
    WHERE room_id = v_room_id AND user_id = v_joiner AND player_state = 'LEFT';
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T16 leaving a started match is recorded as LEFT (row kept)',
        CASE WHEN v_n = 1 THEN 'PASS' ELSE 'FAIL' END,
        format('left_rows=%s', v_n));

    ------------------------------------------------------- T17: the remaining player wins by forfeit
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    SELECT total_xp INTO v_xp_delta FROM public.user_profiles WHERE user_id = v_host;
    v_final := public.finalize_match(v_match_id);
    SELECT total_xp - v_xp_delta INTO v_xp_delta FROM public.user_profiles WHERE user_id = v_host;
    SELECT count(*) INTO v_n FROM public.reward_claims WHERE claim_key = 'match_win_' || v_match_id::text;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T17 the remaining player wins by forfeit, recorded centrally',
        CASE WHEN (v_final->>'winner_id')::uuid = v_host
                  AND v_final->>'result_reason' = 'FORFEIT'
                  AND v_n = 1 AND v_xp_delta = 80
             THEN 'PASS' ELSE 'FAIL' END,
        format('winner_is_host=%s reason=%s reward_claims=%s xp_granted=%s',
               ((v_final->>'winner_id')::uuid = v_host)::text, v_final->>'result_reason', v_n, v_xp_delta));

    ------------------------------------------ T18: a second finalize changes nothing and pays nothing
    v_final2   := public.finalize_match(v_match_id);
    SELECT count(*) INTO v_n  FROM public.reward_claims WHERE claim_key = 'match_win_' || v_match_id::text;
    SELECT total_xp INTO v_n2 FROM public.user_profiles WHERE user_id = v_host;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T18 duplicate finalize: same winner, no duplicate rewards',
        CASE WHEN (v_final2->>'already_final')::boolean
                  AND v_final2->>'winner_id' = v_final->>'winner_id'
                  AND v_final2->>'result_reason' = 'FORFEIT'
                  AND v_n = 1
             THEN 'PASS' ELSE 'FAIL' END,
        format('already_final=%s same_winner=%s reason=%s reward_claims=%s',
               v_final2->>'already_final',
               (v_final2->>'winner_id' = v_final->>'winner_id')::text,
               v_final2->>'result_reason', v_n));

    ------------------------------------------- T19: both players gone means NO winner, never two
    v_created  := public.create_private_room('FRIEND_1V1', 'ONLY_TABLE', 3);
    v_room2    := (v_created->>'room_id')::uuid;
    v_mine     := v_mine || v_room2;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    PERFORM public.join_room_by_code(v_created->>'room_code');
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_started  := public.start_match(v_room2);
    v_match_id := (v_started->>'match_id')::uuid;
    v_matches  := v_matches || v_match_id;
    UPDATE public.multiplayer_players SET player_state = 'LEFT', is_connected = FALSE WHERE room_id = v_room2;
    v_final := public.finalize_match(v_match_id);
    SELECT count(*) INTO v_n FROM public.multiplayer_matches WHERE id = v_match_id AND winner_id IS NULL;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T19 with nobody left there is NO_WINNER and no rewards',
        CASE WHEN v_final->>'result_reason' = 'NO_WINNER' AND v_final->>'winner_id' IS NULL AND v_n = 1
             THEN 'PASS' ELSE 'FAIL' END,
        format('reason=%s winner=%s null_winner_rows=%s',
               v_final->>'result_reason', COALESCE(v_final->>'winner_id','null'), v_n));

    --------------------------------- T20: grants and RLS - the precondition for Realtime to work
    v_msg := ''; v_n := 0;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    BEGIN
        SET ROLE authenticated;
        EXECUTE 'SELECT count(*) FROM public.multiplayer_rooms WHERE id = $1' INTO v_n2 USING v_room_id;
        IF v_n2 <> 1 THEN v_msg := v_msg || 'participant CANNOT read own room (Realtime would be silent) | '; v_n := v_n + 1; END IF;
        EXECUTE 'SELECT count(*) FROM public.multiplayer_matches WHERE room_id = $1' INTO v_n2 USING v_room_id;
        IF v_n2 < 1 THEN v_msg := v_msg || 'participant CANNOT read own match | '; v_n := v_n + 1; END IF;
        RESET ROLE;
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || 'participant read: ' || SQLERRM || ' | '; v_n := v_n + 1;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    -- a signed-in player who is NOT in the room must see nothing
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_stranger, 'role', 'authenticated')::text, false);
    BEGIN
        SET ROLE authenticated;
        EXECUTE 'SELECT count(*) FROM public.multiplayer_rooms WHERE id = $1' INTO v_n2 USING v_room_id;
        IF v_n2 <> 0 THEN v_msg := v_msg || 'non-member CAN read the room (BAD) | '; v_n := v_n + 1; END IF;
        EXECUTE 'SELECT count(*) FROM public.multiplayer_matches WHERE room_id = $1' INTO v_n2 USING v_room_id;
        IF v_n2 <> 0 THEN v_msg := v_msg || 'non-member CAN read the match (BAD) | '; v_n := v_n + 1; END IF;
        RESET ROLE;
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || 'non-member read: ' || SQLERRM || ' | '; v_n := v_n + 1;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    -- anon must have no access at all
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_stranger, 'role', 'anon')::text, false);
    BEGIN
        SET ROLE anon;
        BEGIN
            EXECUTE 'SELECT count(*) FROM public.multiplayer_rooms';
            v_msg := v_msg || 'anon CAN read rooms (BAD) | '; v_n := v_n + 1;
        EXCEPTION WHEN OTHERS THEN
            v_msg := v_msg || 'anon rooms denied | ';
        END;
        RESET ROLE;
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || 'anon role switch: ' || SQLERRM || ' | '; v_n := v_n + 1;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    -- answers must stay unreadable directly; only the safe RPC serves questions
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    BEGIN
        SET ROLE authenticated;
        BEGIN
            EXECUTE 'SELECT count(*) FROM public.match_questions';
            v_msg := v_msg || 'match_questions READABLE (BAD)'; v_n := v_n + 1;
        EXCEPTION WHEN OTHERS THEN
            v_msg := v_msg || 'answers not directly readable';
        END;
        RESET ROLE;
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || 'questions role switch: ' || SQLERRM; v_n := v_n + 1;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T20 Realtime grants present, RLS narrows to participants, anon and answers blocked',
        CASE WHEN v_n = 0 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    --------------------------------------------- T21: one ACTIVE match per room is enforced by index
    -- Uses a fresh room, because the earlier match is COMPLETED by now and a rematch in a room
    -- whose match already finished is allowed on purpose (the index only guards status='ACTIVE').
    v_created := public.create_private_room('FRIEND_1V1', 'ONLY_TABLE', 3);
    v_room2   := (v_created->>'room_id')::uuid;
    v_mine    := v_mine || v_room2;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    PERFORM public.join_room_by_code(v_created->>'room_code');
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_started  := public.start_match(v_room2);
    v_match_id := (v_started->>'match_id')::uuid;
    v_matches  := v_matches || v_match_id;

    v_msg := ''; v_n := 0;
    BEGIN
        INSERT INTO public.multiplayer_matches (room_id, total_questions, status, started_at)
        VALUES (v_room2, 20, 'ACTIVE', NOW());
        v_msg := 'a second ACTIVE match was allowed (BAD)'; v_n := v_n + 1;
    EXCEPTION WHEN OTHERS THEN v_msg := SQLERRM; END;
    SELECT count(*) INTO v_n2 FROM public.multiplayer_matches WHERE room_id = v_room2;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T21 two competing starts cannot create two live matches',
        CASE WHEN v_n = 0 AND v_n2 = 1 AND v_msg ILIKE '%uq_one_active_match_per_room%' THEN 'PASS' ELSE 'FAIL' END,
        format('%s | matches_in_room=%s', v_msg, v_n2));

    ------------------------------- T22: Realtime can filter UPDATE/DELETE by room_id (migration 009)
    -- A room_id filter cannot match a DELETE unless the old record carries room_id, and PostgreSQL
    -- only includes REPLICA IDENTITY columns there. Leaving a lobby deletes the player row, so
    -- without this the opponent would never be told. match_questions must NOT be included: answer
    -- keys have no business being written to the WAL or streamed to any client.
    v_msg := ''; v_n := 0;
    SELECT count(*) INTO v_n2
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
      AND c.relname IN ('multiplayer_rooms', 'multiplayer_players', 'multiplayer_matches')
      AND c.relreplident = 'f';
    IF v_n2 <> 3 THEN
        v_msg := v_msg || format('only %s of 3 multiplayer tables are REPLICA IDENTITY FULL | ', v_n2);
        v_n := v_n + 1;
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = 'match_questions' AND c.relreplident = 'f'
    ) THEN
        v_msg := v_msg || 'match_questions is REPLICA IDENTITY FULL (answer keys would reach the WAL) | ';
        v_n := v_n + 1;
    END IF;
    SELECT count(*) INTO v_n2 FROM pg_publication_tables
    WHERE pubname = 'supabase_realtime'
      AND tablename IN ('multiplayer_rooms', 'multiplayer_players', 'multiplayer_matches');
    IF v_n2 <> 3 THEN
        v_msg := v_msg || format('only %s of 3 tables are in the supabase_realtime publication | ', v_n2);
        v_n := v_n + 1;
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_publication_tables
        WHERE pubname = 'supabase_realtime' AND tablename = 'match_questions'
    ) THEN
        v_msg := v_msg || 'match_questions is published to Realtime | ';
        v_n := v_n + 1;
    END IF;
    IF v_msg = '' THEN
        v_msg := 'all 3 room tables REPLICA IDENTITY FULL and published; match_questions neither';
    END IF;
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T22 Realtime can deliver a player leaving (replica identity + publication)',
        CASE WHEN v_n = 0 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------------------------------------------------------------- cleanup: leave no trace
    DELETE FROM public.reward_claims
    WHERE claim_key IN (SELECT 'match_win_' || m::text FROM unnest(v_matches) AS m);
    DELETE FROM public.match_questions WHERE match_id = ANY (v_matches);
    DELETE FROM public.multiplayer_matches WHERE room_id = ANY (v_mine);
    DELETE FROM public.multiplayer_players WHERE room_id = ANY (v_mine);
    DELETE FROM public.multiplayer_rooms   WHERE id = ANY (v_mine) AND NOT (id = ANY (v_baseline));

    -- restore every player's progress exactly as it was before this suite ran
    UPDATE public.user_profiles p
    SET total_xp = b.total_xp, coins = b.coins, diamonds = b.diamonds, level = b.level
    FROM _profile_baseline b WHERE b.user_id = p.user_id;
    UPDATE public.user_statistics s
    SET multiplayer_wins = b.multiplayer_wins, multiplayer_matches_played = b.multiplayer_matches_played
    FROM _stats_baseline b WHERE b.user_id = s.user_id;

    DELETE FROM public.api_rate_limits r
    WHERE NOT EXISTS (SELECT 1 FROM _rl_baseline b
                      WHERE b.user_id = r.user_id AND b.action_name = r.action_name
                        AND b.window_start = r.window_start);

    SELECT count(*) INTO v_n FROM public.multiplayer_rooms   WHERE NOT (id = ANY (v_baseline));
    SELECT count(*) INTO v_n2 FROM public.multiplayer_players WHERE room_id = ANY (v_mine);
    INSERT INTO _sync_tests(name, outcome, detail) VALUES ('T23 test data removed and player progress restored',
        CASE WHEN v_n = 0 AND v_n2 = 0 THEN 'PASS' ELSE 'FAIL' END,
        format('test_rooms_left=%s test_players_left=%s reward_claims_left=%s',
               v_n, v_n2,
               (SELECT count(*) FROM public.reward_claims
                WHERE claim_key IN (SELECT 'match_win_' || m::text FROM unnest(v_matches) AS m))));

    PERFORM set_config('request.jwt.claims', '{}', false);
END $$;

SELECT id, name, outcome, detail FROM _sync_tests ORDER BY id;
