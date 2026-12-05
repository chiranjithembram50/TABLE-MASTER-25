-- TABLE MASTER 25: Database test suite for the private-room (Friends Challenge) flow
-- ---------------------------------------------------------------------------------
-- Verifies migrations 006 (room-code generation) and 007 (direct reads).
--
-- How to run: paste this whole file into the Supabase SQL Editor for the project and run it.
--             It runs as the table owner, switches to the "authenticated" and "anon" roles where
--             a client-privilege check is needed, and prints one row per test.
--
-- It is self-cleaning: every room, player, match and question it creates is deleted again at the
-- end, and the api_rate_limits counters it consumes are removed, so the database is left exactly
-- as it was found. It needs at least three accounts in auth.users, which it picks at run time
-- (the three oldest) - no user id is hard-coded in this file.
--
-- Expected result: every row shows PASS.

CREATE TEMP TABLE IF NOT EXISTS _room_tests (
    id      serial PRIMARY KEY,
    name    text,
    outcome text,
    detail  text
);
CREATE TEMP TABLE IF NOT EXISTS _rl_baseline AS
    SELECT user_id, action_name, window_start FROM public.api_rate_limits WHERE FALSE;
INSERT INTO _rl_baseline SELECT user_id, action_name, window_start FROM public.api_rate_limits;

DO $$
DECLARE
    -- the three test players are picked from the project at run time, so this file contains no
    -- real user ids and works on any project that has at least three accounts
    v_users    UUID[];
    v_host     UUID;
    v_joiner   UUID;
    v_stranger UUID;

    v_created  JSONB;
    v_joined   JSONB;
    v_qm       JSONB;
    v_code     TEXT;
    v_room_id  UUID;
    v_expired  UUID;
    v_msg      TEXT;
    v_n        INT;
    v_distinct INT;
    v_before   INT;
    v_after    INT;
    v_baseline UUID[];
    v_mine     UUID[] := '{}';
BEGIN
    SELECT COALESCE(array_agg(id ORDER BY created_at), '{}') INTO v_users
    FROM (SELECT id, created_at FROM auth.users ORDER BY created_at LIMIT 3) AS s;
    IF COALESCE(array_length(v_users, 1), 0) < 3 THEN
        RAISE EXCEPTION 'This suite needs at least 3 accounts in auth.users (found %). Sign up three test players first.',
            COALESCE(array_length(v_users, 1), 0);
    END IF;
    v_host     := v_users[1];
    v_joiner   := v_users[2];
    v_stranger := v_users[3];

    -- remember which rooms already existed so cleanup only removes this test's rows
    SELECT COALESCE(array_agg(id), '{}') INTO v_baseline FROM public.multiplayer_rooms;

    ------------------------------------------------------------------ T1: create a private room
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_created  := public.create_private_room('FRIEND_1V1');
    v_code     := v_created->>'room_code';
    v_room_id  := (v_created->>'room_id')::uuid;
    v_mine     := v_mine || v_room_id;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T1 create private room',
        CASE WHEN v_code IS NOT NULL AND v_room_id IS NOT NULL THEN 'PASS' ELSE 'FAIL' END,
        format('room_code=%s room_id=%s status=%s match_id=%s',
               v_code, v_room_id, v_created->>'status', COALESCE(v_created->>'match_id', 'null')));

    ------------------------------------------- T2: code format preserved, host auto-joined, WAITING
    SELECT count(*) INTO v_n FROM public.multiplayer_players WHERE room_id = v_room_id AND user_id = v_host;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T2 secure code is 6 upper-hex chars',
        CASE WHEN v_code ~ '^[0-9A-F]{6}$' AND length(v_code) = 6 AND v_n = 1
                  AND v_created->>'status' = 'WAITING' THEN 'PASS' ELSE 'FAIL' END,
        format('regex=%s length=%s host_member_rows=%s status=%s',
               (v_code ~ '^[0-9A-F]{6}$')::text, length(v_code), v_n, v_created->>'status'));

    ------------------------------- T3: a SECOND authenticated player joins with the shared code
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    v_joined := public.join_room_by_code(v_code);
    SELECT count(*) INTO v_n FROM public.multiplayer_players WHERE room_id = v_room_id;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T3 second player joins by code',
        CASE WHEN (v_joined->>'room_id')::uuid = v_room_id AND v_n = 2 THEN 'PASS' ELSE 'FAIL' END,
        format('same_room=%s players=%s status=%s match_id=%s',
               ((v_joined->>'room_id')::uuid = v_room_id)::text, v_n, v_joined->>'status',
               COALESCE(v_joined->>'match_id', 'null')));

    ------------------------------------------------------- T4: an unknown code is rejected
    BEGIN
        PERFORM public.join_room_by_code('ZZ9ZZ9');
        v_msg := 'NO ERROR RAISED';
    EXCEPTION WHEN OTHERS THEN v_msg := SQLERRM; END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T4 invalid room code rejected',
        CASE WHEN v_msg LIKE '%Room not found or expired%' THEN 'PASS' ELSE 'FAIL' END, v_msg);

    --------------------------- T5: the shared code still works lower-cased / padded, and reconnects
    BEGIN
        v_joined := public.join_room_by_code('  ' || lower(v_code) || '  ');
        v_msg := format('rejoined room=%s status=%s', v_joined->>'room_id', v_joined->>'status');
    EXCEPTION WHEN OTHERS THEN v_msg := 'ERROR: ' || SQLERRM; END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T5 lowercase/padded code + reconnect',
        CASE WHEN v_msg LIKE '%rejoined room=' || v_room_id::text || '%' THEN 'PASS' ELSE 'FAIL' END, v_msg);

    --------------------------------------------------- T6: an EXPIRED room code is rejected
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    v_created := public.create_private_room('FRIEND_1V1');
    v_expired := (v_created->>'room_id')::uuid;
    v_mine    := v_mine || v_expired;
    UPDATE public.multiplayer_rooms SET expires_at = NOW() - INTERVAL '2 minutes' WHERE id = v_expired;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    BEGIN
        PERFORM public.join_room_by_code(v_created->>'room_code');
        v_msg := 'NO ERROR RAISED';
    EXCEPTION WHEN OTHERS THEN v_msg := SQLERRM; END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T6 expired room code rejected',
        CASE WHEN v_msg LIKE '%Room not found or expired%' THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------------------------- T7: an unauthenticated caller can neither create nor join
    PERFORM set_config('request.jwt.claims', '{}', false);
    BEGIN
        PERFORM public.create_private_room('FRIEND_1V1');
        v_msg := 'CREATE: NO ERROR RAISED';
    EXCEPTION WHEN OTHERS THEN v_msg := 'CREATE: ' || SQLERRM; END;
    BEGIN
        PERFORM public.join_room_by_code(v_code);
        v_msg := v_msg || ' | JOIN: NO ERROR RAISED';
    EXCEPTION WHEN OTHERS THEN v_msg := v_msg || ' | JOIN: ' || SQLERRM; END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T7 unauthenticated caller rejected',
        CASE WHEN v_msg LIKE 'CREATE: Not authenticated%' AND v_msg LIKE '%JOIN: Not authenticated%'
             THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------- T8: a client cannot write rooms directly, and anon cannot read them at all
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_stranger, 'role', 'authenticated')::text, false);
    v_msg := '';
    BEGIN
        SET ROLE authenticated;
        BEGIN
            INSERT INTO public.multiplayer_rooms (room_code, host_id, mode, max_players, status)
            VALUES ('ABC123', v_stranger, 'FRIEND_1V1', 2, 'WAITING');
            v_msg := 'direct INSERT allowed (BAD)';
        EXCEPTION WHEN OTHERS THEN v_msg := 'direct INSERT: ' || SQLERRM; END;
        BEGIN
            UPDATE public.multiplayer_rooms SET status = 'CANCELLED' WHERE id = v_room_id;
            v_msg := v_msg || ' | direct UPDATE allowed (BAD)';
        EXCEPTION WHEN OTHERS THEN v_msg := v_msg || ' | direct UPDATE: ' || SQLERRM; END;
        RESET ROLE;
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || ' | role switch problem: ' || SQLERRM;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    -- confirm as the owner that the rejected writes really changed nothing: the room the client
    -- tried to cancel is still not cancelled, and no room was injected
    SELECT count(*) INTO v_after FROM public.multiplayer_rooms WHERE id = v_room_id AND status = 'CANCELLED';
    SELECT count(*) INTO v_before FROM public.multiplayer_rooms WHERE room_code = 'ABC123';
    v_msg := v_msg || format(' | target_room_cancelled_by_client=%s injected_rooms=%s', v_after, v_before);
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_stranger, 'role', 'anon')::text, false);
    BEGIN
        SET ROLE anon;
        SELECT count(*) INTO v_n FROM public.multiplayer_rooms;
        RESET ROLE;
        v_msg := v_msg || format(' | anon_visible_rooms=%s', v_n);
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || format(' | anon read: %s', SQLERRM);
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T8 RLS + grants block client writes',
        CASE WHEN v_msg NOT LIKE '%(BAD)%' AND v_after = 0 AND v_before = 0
                  AND (v_msg LIKE '%anon_visible_rooms=0%' OR v_msg LIKE '%anon read: permission denied%')
             THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------------------- T9: codes stay unique - UNIQUE index, duplicate rejected, 2000 draws
    SELECT count(*) INTO v_n FROM pg_indexes
    WHERE schemaname = 'public' AND tablename = 'multiplayer_rooms' AND indexdef LIKE '%UNIQUE%room_code%';
    BEGIN
        INSERT INTO public.multiplayer_rooms (room_code, host_id, mode, max_players, status)
        VALUES (v_code, v_host, 'FRIEND_1V1', 2, 'WAITING');
        v_msg := 'DUPLICATE ACCEPTED (BAD)';
    EXCEPTION WHEN unique_violation THEN v_msg := 'duplicate raised unique_violation';
    WHEN OTHERS THEN v_msg := 'duplicate raised: ' || SQLERRM; END;
    SELECT count(DISTINCT c) INTO v_distinct
    FROM (SELECT UPPER(SUBSTRING(ENCODE(extensions.gen_random_bytes(4), 'hex'), 1, 6)) AS c
          FROM generate_series(1, 2000)) AS s;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T9 room codes stay unique',
        CASE WHEN v_n = 1 AND v_msg LIKE '%unique_violation%' AND v_distinct = 2000 THEN 'PASS' ELSE 'FAIL' END,
        format('unique_index=%s | %s | distinct_of_2000=%s', v_n, v_msg, v_distinct));

    --------------------- T10: repeated concurrent-style creation through the RPC never collides
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_host, 'role', 'authenticated')::text, false);
    SELECT count(*) INTO v_before FROM public.multiplayer_rooms;
    FOR i IN 1..5 LOOP
        v_created := public.create_private_room('FRIEND_1V1');
        v_mine    := v_mine || (v_created->>'room_id')::uuid;
    END LOOP;
    SELECT count(*), count(DISTINCT room_code) INTO v_after, v_distinct FROM public.multiplayer_rooms;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T10 repeated creation, no duplicate codes',
        CASE WHEN v_after = v_before + 5 AND v_distinct = v_after THEN 'PASS' ELSE 'FAIL' END,
        format('rooms_before=%s rooms_after=%s distinct_codes=%s', v_before, v_after, v_distinct));

    ---------------------- T11: the other function that had the same defect also works again
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_stranger, 'role', 'authenticated')::text, false);
    BEGIN
        v_qm  := public.join_or_create_quick_match('QUICK_1V1', 1);
        v_msg := format('room_code=%s status=%s', v_qm->>'room_code', v_qm->>'status');
        v_mine := v_mine || (v_qm->>'room_id')::uuid;
    EXCEPTION WHEN OTHERS THEN v_msg := 'ERROR: ' || SQLERRM; END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T11 quick match room creation fixed too',
        CASE WHEN v_qm->>'room_code' ~ '^[0-9A-F]{6}$' THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ---------------- T12: randomness is still the pgcrypto CSPRNG, never a predictable source
    SELECT count(*) INTO v_n
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname IN ('create_private_room', 'join_or_create_quick_match')
      AND pg_get_functiondef(p.oid) LIKE '%extensions.gen_random_bytes(4)%'
      AND pg_get_functiondef(p.oid) NOT LIKE '%random()%'
      AND pg_get_functiondef(p.oid) NOT LIKE '%md5(%'
      AND pg_get_functiondef(p.oid) NOT LIKE '%clock_timestamp%';
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T12 still cryptographically secure',
        CASE WHEN v_n = 2 THEN 'PASS' ELSE 'FAIL' END,
        format('functions using extensions.gen_random_bytes with no predictable source=%s of 2', v_n));

    ------- T13: the app's direct room-lobby read works as a signed-in client (migration 007)
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    BEGIN
        SET ROLE authenticated;
        EXECUTE format(
            'SELECT count(*) FROM (SELECT id, room_id, user_id, display_name, score, correct_count, '
         || 'current_question_index, is_connected FROM public.multiplayer_players '
         || 'WHERE room_id = %L ORDER BY score DESC) AS lobby', v_room_id) INTO v_n;
        RESET ROLE;
        v_msg := format('lobby rows visible to a signed-in client=%s', v_n);
    EXCEPTION WHEN OTHERS THEN
        v_msg := 'lobby read: ' || SQLERRM; v_n := -1;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T13 app can read the room lobby',
        CASE WHEN v_n = 2 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------------------ T14: realtime is wired for the lobby table the app subscribes to
    SELECT count(*) INTO v_n
    FROM pg_publication p
    JOIN pg_publication_rel pr ON pr.prpubid = p.oid
    JOIN pg_class c ON c.oid = pr.prrelid
    WHERE p.pubname = 'supabase_realtime' AND c.relname = 'multiplayer_players';
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T14 realtime publication covers the lobby',
        CASE WHEN v_n = 1 THEN 'PASS' ELSE 'FAIL' END,
        format('multiplayer_players in supabase_realtime=%s', v_n));

    ------------- T15: anti-cheat preserved - answers stay unreadable to clients
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_joiner, 'role', 'authenticated')::text, false);
    BEGIN
        SET ROLE authenticated;
        EXECUTE 'SELECT count(*) FROM public.match_questions';
        RESET ROLE;
        v_msg := 'match_questions READABLE BY CLIENT (BAD)';
        v_n := 1;
    EXCEPTION WHEN OTHERS THEN
        v_msg := 'match_questions: ' || SQLERRM; v_n := 0;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T15 match answers still hidden',
        CASE WHEN v_n = 0 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ------- T16: migration 005 preserved - users.email and users.role stay client-unreadable
    v_msg := '';
    v_n := 0;
    BEGIN
        SET ROLE authenticated;
        BEGIN
            EXECUTE 'SELECT count(*) FROM (SELECT email FROM public.users) AS x';
            v_msg := v_msg || 'email READABLE (BAD) | '; v_n := v_n + 1;
        EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'email: ' || SQLERRM || ' | '; END;
        BEGIN
            EXECUTE 'SELECT count(*) FROM (SELECT role FROM public.users) AS x';
            v_msg := v_msg || 'role READABLE (BAD) | '; v_n := v_n + 1;
        EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'role: ' || SQLERRM || ' | '; END;
        BEGIN
            -- targets a non-existent id on purpose: even if the privilege check ever regressed,
            -- this statement could not modify a real player's role
            EXECUTE 'UPDATE public.users SET role = ''ADMIN'' WHERE id = $1'
                USING '00000000-0000-0000-0000-000000000000'::uuid;
            v_msg := v_msg || 'role UPDATE ALLOWED (BAD)'; v_n := v_n + 1;
        EXCEPTION WHEN OTHERS THEN v_msg := v_msg || 'role update: ' || SQLERRM; END;
        RESET ROLE;
    EXCEPTION WHEN OTHERS THEN
        v_msg := v_msg || 'role switch problem: ' || SQLERRM;
        BEGIN RESET ROLE; EXCEPTION WHEN OTHERS THEN NULL; END;
    END;
    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T16 email/role still protected',
        CASE WHEN v_n = 0 THEN 'PASS' ELSE 'FAIL' END, v_msg);

    ----------------------------------------------------------------- cleanup: leave no trace
    DELETE FROM public.match_questions
    WHERE match_id IN (SELECT id FROM public.multiplayer_matches WHERE room_id = ANY (v_mine));
    DELETE FROM public.multiplayer_matches WHERE room_id = ANY (v_mine);
    DELETE FROM public.multiplayer_players WHERE room_id = ANY (v_mine);
    DELETE FROM public.multiplayer_rooms   WHERE id = ANY (v_mine) AND NOT (id = ANY (v_baseline));
    DELETE FROM public.api_rate_limits r
    WHERE NOT EXISTS (SELECT 1 FROM _rl_baseline b
                      WHERE b.user_id = r.user_id AND b.action_name = r.action_name
                        AND b.window_start = r.window_start);

    INSERT INTO _room_tests(name, outcome, detail) VALUES ('T17 test data cleaned up',
        CASE WHEN (SELECT count(*) FROM public.multiplayer_rooms WHERE NOT (id = ANY (v_baseline))) = 0
                  AND (SELECT count(*) FROM public.multiplayer_players) = 0
             THEN 'PASS' ELSE 'FAIL' END,
        format('rooms_left=%s players_left=%s matches_left=%s questions_left=%s',
               (SELECT count(*) FROM public.multiplayer_rooms),
               (SELECT count(*) FROM public.multiplayer_players),
               (SELECT count(*) FROM public.multiplayer_matches),
               (SELECT count(*) FROM public.match_questions)));
END $$;

SELECT id, name, outcome, detail FROM _room_tests ORDER BY id;
