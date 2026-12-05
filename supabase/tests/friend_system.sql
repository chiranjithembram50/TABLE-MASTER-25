-- =====================================================================================
-- TABLE MASTER 25 — live database tests for migration 010
-- Find Friend by Player ID · friend requests · friend challenges
-- =====================================================================================
--
-- HOW TO RUN
--   Execute this whole file against the live project (rezwxgyjnpwvcpredsfj) with the Supabase
--   connector's execute_query. It is one call: a TEMP table, one DO block, one final SELECT that
--   returns the pass/fail summary.
--
-- WHAT MAKES THESE REAL TESTS AND NOT SIMULATION
--   The suite impersonates THREE REAL signed-up accounts by setting `request.jwt.claims` and
--   `role = authenticated` exactly the way PostgREST does for a phone that has logged in, so
--   auth.uid(), the table GRANTs, RLS and the SECURITY DEFINER boundary are all exercised for
--   real. Nothing is stubbed: find_player_by_code really reads public.users, respond_to_friend_
--   request really inserts into public.friends, and accepting a challenge really creates a room,
--   two player rows, a match and 20 questions through migration 008's start_match().
--
-- WHAT IT STILL DOES NOT PROVE
--   It runs inside ONE database transaction, so NOW() is frozen and no Realtime event is actually
--   delivered to a websocket. Two phones on two networks are not tested here; see
--   FRIEND_SYSTEM_REPORT.md for exactly what was and was not verified.
--
-- CLEANUP
--   Every row the suite creates is deleted again, and the last test asserts that friends,
--   friend_requests and game_invitations are back to the 0 rows they had before.
-- =====================================================================================

CREATE TEMP TABLE IF NOT EXISTS t_friend_test (
    n      INT,
    name   TEXT,
    passed BOOLEAN,
    detail TEXT
) ON COMMIT DROP;

GRANT ALL ON t_friend_test TO PUBLIC;

DO $do$
DECLARE
    -- Real accounts, ids read from the live public.users table.
    v_u1 CONSTANT UUID := '752c4b92-baba-4a76-ba5a-c68647383eee'; -- hembramchiranjit0  TM25-752C4B
    v_u2 CONSTANT UUID := 'c1a06bda-40a9-45a1-81a5-e3fa235354de'; -- chiranjithembram65 TM25-C1A06B
    v_u3 CONSTANT UUID := 'a7996934-cc94-4f04-8b57-bd695cf20c0b'; -- bhaganhembram98    TM25-A79969

    v_n       INT := 0;
    v_r       JSONB;
    v_err     TEXT;
    v_req     UUID;
    v_inv     UUID;
    v_room    UUID;
    v_match   UUID;
    v_state1  JSONB;
    v_state2  JSONB;
    v_start   TIMESTAMPTZ;
    v_rooms   UUID[] := '{}';
    v_cnt     INT;
    v_cnt2    INT;
    v_cnt3    INT;
    v_friends_before INT;
    v_requests_before INT;
    v_invs_before INT;
BEGIN
    SELECT count(*) INTO v_friends_before  FROM public.friends;
    SELECT count(*) INTO v_requests_before FROM public.friend_requests;
    SELECT count(*) INTO v_invs_before     FROM public.game_invitations;

    -- =================================================================================
    -- PART 3 — FIND FRIEND BY PLAYER ID
    -- =================================================================================

    -- T1: a full Player ID finds exactly that player, with the public fields only.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.find_player_by_code('TM25-C1A06B');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T1 full Player ID finds the player',
        (v_r->>'found')::boolean IS TRUE
            AND v_r->>'user_id' = v_u2::text
            AND v_r->>'player_code' = 'TM25-C1A06B'
            AND v_r->>'display_name' = 'chiranjithembram65'
            AND (v_r->>'is_self')::boolean IS FALSE
            AND v_r->>'relationship' = 'NONE',
        left(v_r::text, 260));

    -- T2: the short form works too, and matching is not case sensitive.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.find_player_by_code('  c1a06b ');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T2 short, lower-case and padded Player ID also finds the player',
        (v_r->>'found')::boolean IS TRUE AND v_r->>'user_id' = v_u2::text,
        left(v_r::text, 200));

    -- T3: an unknown Player ID is reported, not an error and not a partial match.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.find_player_by_code('TM25-ZZZZZZ');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T3 unknown Player ID returns found=false (PLAYER NOT FOUND)',
        (v_r->>'found')::boolean IS FALSE AND v_r->>'searched_code' = 'TM25-ZZZZZZ',
        v_r::text);

    -- T4: PRIVACY. The result must never carry an email address, a role or any other account
    --     detail, because public.users holds them and only player_code may leave it.
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T4 search result exposes no email, role or secret key',
        NOT (v_r ? 'email') AND NOT (v_r ? 'role') AND NOT (v_r ? 'password')
            AND position('email' in lower(v_r::text)) = 0,
        v_r::text);

    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.find_player_by_code('TM25-C1A06B');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T4b a successful search exposes no email either',
        NOT (v_r ? 'email') AND NOT (v_r ? 'role')
            AND position('@' in v_r::text) = 0
            AND position('email' in lower(v_r::text)) = 0,
        left(v_r::text, 260));

    -- T5: searching your own Player ID is recognised, so the UI can block a self request.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.find_player_by_code('TM25-752C4B');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T5 own Player ID is reported as SELF',
        (v_r->>'is_self')::boolean IS TRUE AND v_r->>'relationship' = 'SELF',
        left(v_r::text, 200));

    -- T6: an empty search is refused instead of returning the whole player base.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.find_player_by_code('   ');
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T6 an empty Player ID cannot enumerate players',
        v_err IS NOT NULL AND position('Enter a Player ID' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- T7: an anonymous caller cannot search at all.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', '', TRUE);
        PERFORM set_config('role', 'anon', TRUE);
        PERFORM public.find_player_by_code('TM25-C1A06B');
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T7 anon cannot search for players',
        v_err IS NOT NULL AND (position('permission denied' in v_err) > 0
                               OR position('Not authenticated' in v_err) > 0),
        coalesce(v_err, 'no error raised'));

    -- T8: the old client call - a direct read of /users - is still impossible. This is the
    --     privacy guarantee: no grant was added to public.users.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM u.email FROM public.users u WHERE u.player_code = 'TM25-C1A06B';
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T8 public.users stays unreadable to clients (no email leak)',
        v_err IS NOT NULL AND position('permission denied' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- =================================================================================
    -- PART 4 — FRIEND REQUESTS
    -- =================================================================================

    -- T9: you cannot friend yourself.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.send_friend_request(v_u1);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T9 a self friend request is refused',
        v_err IS NOT NULL AND position('yourself' in lower(v_err)) > 0,
        coalesce(v_err, 'no error raised'));

    -- T10: a request to a player who does not exist is refused.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.send_friend_request('00000000-0000-0000-0000-000000000000'::uuid);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T10 a request to an unknown player is refused',
        v_err IS NOT NULL AND position('PLAYER NOT FOUND' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- T11: the happy path. This is the call that ALWAYS failed before migration 010, because
    --      `authenticated` had no INSERT privilege on friend_requests.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_friend_request(v_u2);
    PERFORM set_config('role', 'postgres', TRUE);
    v_req := NULLIF(v_r->>'request_id', '')::uuid;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T11 U1 sends U2 a friend request (SENT)',
        v_r->>'status' = 'SENT' AND v_req IS NOT NULL
            AND v_r->>'message' = 'FRIEND REQUEST SENT'
            AND v_r->>'receiver_code' = 'TM25-C1A06B',
        left(v_r::text, 260));

    -- T12: the row really exists in Supabase with both ids and status PENDING.
    SELECT count(*) INTO v_cnt FROM public.friend_requests
    WHERE id = v_req AND sender_id = v_u1 AND receiver_id = v_u2 AND status = 'PENDING';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T12 the request is a real row with sender and receiver ids',
        v_cnt = 1, 'rows=' || v_cnt);

    -- T13: sending it again does not create a second request.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_friend_request(v_u2);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt FROM public.friend_requests
    WHERE sender_id = v_u1 AND receiver_id = v_u2;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T13 a duplicate request is reported, never duplicated',
        v_r->>'status' = 'ALREADY_PENDING' AND v_cnt = 1,
        (v_r->>'status') || ' rows=' || v_cnt);

    -- T14: the other direction does not create a crossed pair.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_friend_request(v_u1);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt FROM public.friend_requests
    WHERE (sender_id = v_u1 AND receiver_id = v_u2) OR (sender_id = v_u2 AND receiver_id = v_u1);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T14 a reverse request is reported, not crossed',
        v_r->>'status' = 'THEY_ALREADY_ASKED' AND v_cnt = 1,
        (v_r->>'status') || ' rows=' || v_cnt);

    -- T15: the receiver really sees it as an incoming PENDING request.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.list_friend_requests('INCOMING');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T15 U2 sees the incoming request with name and Player ID',
        jsonb_array_length(v_r) = 1
            AND v_r->0->>'status' = 'PENDING'
            AND v_r->0->>'player_code' = 'TM25-752C4B'
            AND v_r->0->>'display_name' = 'hembramchiranjit0'
            AND v_r->0->>'request_id' = v_req::text,
        left(v_r::text, 260));

    -- T16: the sender sees the same request as OUTGOING and still PENDING.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.list_friend_requests('OUTGOING');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T16 U1 sees it as outgoing and pending',
        jsonb_array_length(v_r) = 1 AND v_r->0->>'status' = 'PENDING'
            AND v_r->0->>'player_code' = 'TM25-C1A06B',
        left(v_r::text, 200));

    -- T17: only the receiver may answer.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u3)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.respond_to_friend_request(v_req, TRUE);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T17 a third player cannot answer someone else''s request',
        v_err IS NOT NULL AND position('Only the player who received' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- T18: rejecting creates no friendship and records the status.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.respond_to_friend_request(v_req, FALSE);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt FROM public.friends
    WHERE user_id IN (v_u1, v_u2) OR friend_id IN (v_u1, v_u2);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T18 rejecting sets REJECTED and creates no friendship',
        v_r->>'status' = 'REJECTED' AND (v_r->>'already_responded')::boolean IS FALSE AND v_cnt = 0,
        (v_r->>'status') || ' friend_rows=' || v_cnt);

    -- T19: after a rejection the sender can ask again. This is the bug that
    --      UNIQUE(sender_id, receiver_id) caused: the old design could never re-insert.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_friend_request(v_u2);
    PERFORM set_config('role', 'postgres', TRUE);
    v_req := NULLIF(v_r->>'request_id', '')::uuid;
    SELECT count(*) INTO v_cnt FROM public.friend_requests
    WHERE sender_id = v_u1 AND receiver_id = v_u2;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T19 asking again after a rejection works and reuses the row',
        v_r->>'status' = 'SENT' AND v_cnt = 1,
        (v_r->>'status') || ' rows=' || v_cnt);

    -- T20: accepting creates BOTH directions of the friendship atomically.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.respond_to_friend_request(v_req, TRUE);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt FROM public.friends WHERE user_id = v_u2 AND friend_id = v_u1;
    SELECT count(*) INTO v_cnt2 FROM public.friends WHERE user_id = v_u1 AND friend_id = v_u2;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T20 accepting sets ACCEPTED and writes both friendship directions',
        v_r->>'status' = 'ACCEPTED' AND v_cnt = 1 AND v_cnt2 = 1,
        (v_r->>'status') || ' u2->u1=' || v_cnt || ' u1->u2=' || v_cnt2);

    -- T21: both friends lists update, each showing the other's name and Player ID.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_state1 := public.list_friends();
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_state2 := public.list_friends();
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T21 both friends lists show the other player with name and Player ID',
        jsonb_array_length(v_state1) = 1 AND jsonb_array_length(v_state2) = 1
            AND v_state1->0->>'user_id' = v_u1::text
            AND v_state1->0->>'player_code' = 'TM25-752C4B'
            AND v_state1->0->>'display_name' = 'hembramchiranjit0'
            AND v_state2->0->>'user_id' = v_u2::text
            AND v_state2->0->>'player_code' = 'TM25-C1A06B'
            AND v_state2->0->>'display_name' = 'chiranjithembram65',
        left(v_state1::text, 150) || ' | ' || left(v_state2::text, 150));

    -- T22: the friends list carries no private data either.
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T22 the friends list exposes no email address',
        position('@' in v_state1::text) = 0 AND position('email' in lower(v_state1::text)) = 0,
        left(v_state1::text, 200));

    -- T23: a second accept is a no-op that reports the stored result.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.respond_to_friend_request(v_req, TRUE);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt FROM public.friends
    WHERE user_id IN (v_u1, v_u2) OR friend_id IN (v_u1, v_u2);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T23 a duplicate accept cannot create extra friendships',
        v_r->>'status' = 'ACCEPTED' AND (v_r->>'already_responded')::boolean IS TRUE AND v_cnt = 2,
        'already=' || (v_r->>'already_responded') || ' rows=' || v_cnt);

    -- T24: requesting an existing friend is reported, not re-sent.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_friend_request(v_u2);
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T24 requesting an existing friend reports ALREADY_FRIENDS',
        v_r->>'status' = 'ALREADY_FRIENDS',
        left(v_r::text, 200));

    -- T25: search now reflects the friendship, so the UI can hide the SEND button.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.find_player_by_code('TM25-C1A06B');
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T25 search reports the existing friendship',
        v_r->>'relationship' = 'ALREADY_FRIENDS',
        v_r->>'relationship');

    -- T26: clients still cannot write the social tables directly.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        INSERT INTO public.friends (user_id, friend_id) VALUES (v_u1, v_u3);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T26 a direct INSERT into friends is refused (writes go through the functions)',
        v_err IS NOT NULL AND position('permission denied' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- =================================================================================
    -- PART 5 — FRIEND CHALLENGE
    -- =================================================================================

    -- T27: a player who is not a friend cannot be challenged.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.send_game_invitation(v_u3, 'ONLY_TABLE', 3);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T27 only a friend can be challenged',
        v_err IS NOT NULL AND position('already in your friends list' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- T28: challenging a friend creates the invitation and the WAITING message.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_game_invitation(v_u2, 'BALLOON_POPUP', 4);
    PERFORM set_config('role', 'postgres', TRUE);
    v_inv := NULLIF(v_r->>'invitation_id', '')::uuid;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T28 U1 challenges U2 (GAME REQUEST SENT - WAITING FOR OPPONENT)',
        v_r->>'status' = 'SENT' AND v_inv IS NOT NULL
            AND v_r->>'message' = 'GAME REQUEST SENT - WAITING FOR OPPONENT'
            AND v_r->>'game_mode' = 'BALLOON_POPUP'
            AND (v_r->>'balloon_speed')::int = 4
            AND v_r->>'expires_at' IS NOT NULL,
        left(v_r::text, 260));

    -- T29: the invitation carries an expiry, so it cannot stay pending forever.
    SELECT count(*) INTO v_cnt FROM public.game_invitations
    WHERE id = v_inv AND status = 'PENDING'
      AND expires_at > NOW() AND expires_at <= NOW() + INTERVAL '181 seconds';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T29 the invitation expires in 3 minutes and is PENDING',
        v_cnt = 1, 'rows=' || v_cnt);

    -- T30: a second challenge does not create a second invitation.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_game_invitation(v_u2, 'ONLY_TABLE', 3);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt FROM public.game_invitations
    WHERE sender_id = v_u1 AND receiver_id = v_u2 AND status = 'PENDING';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T30 a duplicate challenge is reported, never duplicated',
        v_r->>'status' = 'ALREADY_PENDING' AND v_cnt = 1,
        (v_r->>'status') || ' rows=' || v_cnt);

    -- T31: the invited player sees the challenge with the challenger's name and Player ID.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.list_game_invitations();
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T31 U2 sees the incoming challenge with name, Player ID and game type',
        jsonb_array_length(v_r) = 1
            AND v_r->0->>'direction' = 'INCOMING'
            AND v_r->0->>'status' = 'PENDING'
            AND v_r->0->>'player_code' = 'TM25-752C4B'
            AND v_r->0->>'display_name' = 'hembramchiranjit0'
            AND v_r->0->>'game_mode' = 'BALLOON_POPUP'
            AND (v_r->0->>'seconds_left')::int > 0,
        left(v_r::text, 280));

    -- T32: the sender sees it as OUTGOING and PENDING (WAITING FOR OPPONENT).
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.list_game_invitations();
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T32 U1 sees the same challenge as outgoing and pending',
        jsonb_array_length(v_r) = 1 AND v_r->0->>'direction' = 'OUTGOING'
            AND v_r->0->>'status' = 'PENDING',
        left(v_r::text, 200));

    -- T33: the sender cannot answer their own invitation.
    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.respond_to_game_invitation(v_inv, TRUE);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T33 only the invited player can answer',
        v_err IS NOT NULL AND position('Only the invited player' in v_err) > 0,
        coalesce(v_err, 'no error raised'));

    -- T34: the sender can cancel while it is pending, and no match appears.
    SELECT count(*) INTO v_cnt FROM public.multiplayer_rooms;
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.cancel_game_invitation(v_inv);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt2 FROM public.multiplayer_rooms;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T34 the sender can cancel a pending challenge and no room is created',
        v_r->>'invitation_status' = 'CANCELLED' AND v_cnt2 = v_cnt,
        (v_r->>'invitation_status') || ' rooms ' || v_cnt || '->' || v_cnt2);

    -- T35: while a challenge is PENDING, only its sender may cancel it.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_game_invitation(v_u2, 'ONLY_TABLE', 3);
    PERFORM set_config('role', 'postgres', TRUE);
    v_inv := NULLIF(v_r->>'invitation_id', '')::uuid;

    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.cancel_game_invitation(v_inv);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);

    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.cancel_game_invitation(v_inv);
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T35 only the sender can cancel a pending challenge',
        v_err IS NOT NULL AND position('Only the player who sent' in v_err) > 0
            AND v_r->>'invitation_status' = 'CANCELLED',
        coalesce(v_err, 'receiver cancel did NOT raise') || ' | then ' || (v_r->>'invitation_status'));

    -- T36: REJECT path - a fresh challenge is declined and creates no match at all.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_game_invitation(v_u2, 'ONLY_TABLE', 3);
    PERFORM set_config('role', 'postgres', TRUE);
    v_inv := NULLIF(v_r->>'invitation_id', '')::uuid;
    SELECT count(*) INTO v_cnt FROM public.multiplayer_rooms;

    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.respond_to_game_invitation(v_inv, FALSE);
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt2 FROM public.multiplayer_rooms;
    SELECT count(*) INTO v_cnt3 FROM public.game_invitations
    WHERE id = v_inv AND status = 'REJECTED' AND room_id IS NULL AND match_id IS NULL;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T36 rejecting a challenge creates no room and no match',
        v_r->>'invitation_status' = 'REJECTED' AND v_cnt3 = 1 AND v_cnt2 = v_cnt,
        (v_r->>'invitation_status') || ' rooms ' || v_cnt || '->' || v_cnt2);

    -- T37: the sender is told the challenge was declined. The list is searched for THIS invitation
    --      rather than reading element 0: inside one transaction NOW() is frozen, so every row
    --      shares a created_at and ORDER BY created_at DESC cannot break the tie.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.list_game_invitations();
    PERFORM set_config('role', 'postgres', TRUE);
    SELECT count(*) INTO v_cnt
    FROM jsonb_array_elements(v_r) AS entry
    WHERE entry->>'invitation_id' = v_inv::text AND entry->>'status' = 'REJECTED';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T37 the sender sees REJECTED for that invitation',
        v_cnt = 1,
        'rejected_entries_for_invitation=' || v_cnt || ' of ' || jsonb_array_length(v_r));

    -- =================================================================================
    -- PART 5/6 — ACCEPT CREATES ONE SHARED, SERVER-AUTHORITATIVE MATCH
    -- =================================================================================

    SELECT count(*) INTO v_cnt FROM public.multiplayer_rooms;

    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_game_invitation(v_u2, 'BALLOON_POPUP', 5);
    PERFORM set_config('role', 'postgres', TRUE);
    v_inv := NULLIF(v_r->>'invitation_id', '')::uuid;

    -- T38: the accept. One call, one transaction: room + both players + match + 20 questions.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_state2 := public.respond_to_game_invitation(v_inv, TRUE);
    PERFORM set_config('role', 'postgres', TRUE);

    v_room  := NULLIF(v_state2->>'room_id', '')::uuid;
    v_match := NULLIF(v_state2->>'match_id', '')::uuid;
    v_rooms := v_rooms || v_room;

    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T38 accepting creates the match and returns the room state',
        v_state2->>'invitation_status' = 'ACCEPTED'
            AND (v_state2->>'already_responded')::boolean IS FALSE
            AND v_room IS NOT NULL AND v_match IS NOT NULL
            AND v_state2->>'status' = 'COUNTDOWN'
            AND v_state2->>'starts_at' IS NOT NULL
            AND (v_state2->>'match_status') = 'ACTIVE'
            AND (v_state2->>'total_questions')::int = 20
            AND (v_state2->>'game_mode') = 'BALLOON_POPUP'
            AND (v_state2->>'balloon_speed')::int = 5,
        left(v_state2::text, 320));

    -- T39: exactly ONE new room and ONE new match for the whole challenge.
    SELECT count(*) INTO v_cnt2 FROM public.multiplayer_rooms;
    SELECT count(*) INTO v_cnt3 FROM public.multiplayer_matches WHERE room_id = v_room;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T39 one challenge creates exactly one room and one match',
        v_cnt2 = v_cnt + 1 AND v_cnt3 = 1,
        'rooms ' || v_cnt || '->' || v_cnt2 || ' matches_for_room=' || v_cnt3);

    -- T40: both players are seated in that one room, both CONNECTED.
    SELECT count(*) INTO v_cnt FROM public.multiplayer_players
    WHERE room_id = v_room AND player_state = 'CONNECTED';
    SELECT count(*) INTO v_cnt2 FROM public.multiplayer_players
    WHERE room_id = v_room AND user_id IN (v_u1, v_u2);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T40 both players are in the same room and connected',
        v_cnt = 2 AND v_cnt2 = 2,
        'connected=' || v_cnt || ' members=' || v_cnt2);

    -- T41: one shared question set - 20 distinct indices, 1..20, one row per index.
    SELECT count(*) INTO v_cnt  FROM public.match_questions WHERE match_id = v_match;
    SELECT count(DISTINCT question_index) INTO v_cnt2 FROM public.match_questions WHERE match_id = v_match;
    SELECT max(question_index) - min(question_index) INTO v_cnt3
    FROM public.match_questions WHERE match_id = v_match;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T41 the match has exactly one contiguous 20-question set',
        v_cnt = 20 AND v_cnt2 = 20 AND v_cnt3 = 19,
        'rows=' || v_cnt || ' distinct=' || v_cnt2 || ' index_span=' || v_cnt3);

    -- T42: the OTHER phone, fetching independently, sees the identical match, start time and
    --      question count. This is what makes both phones count down together without either
    --      player pressing Start again.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_state1 := public.get_room_state(v_room);
    PERFORM set_config('role', 'postgres', TRUE);
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T42 the challenger independently sees the SAME match and start time',
        v_state1->>'match_id' = v_state2->>'match_id'
            AND v_state1->>'starts_at' = v_state2->>'starts_at'
            AND v_state1->>'status' = 'COUNTDOWN'
            AND (v_state1->>'total_questions')::int = 20
            AND v_state1->>'game_mode' = 'BALLOON_POPUP'
            AND (v_state1->>'is_host')::boolean IS FALSE
            AND jsonb_array_length(v_state1->'players') = 2,
        'starts_at ' || (v_state1->>'starts_at') || ' vs ' || (v_state2->>'starts_at'));

    -- T43: the start time is one stored server-issued instant in the future, and it is exactly
    --      what BOTH phones were told. Compared against the column, not against a parsed string,
    --      so the assertion cannot depend on the session time zone.
    SELECT starts_at INTO v_start FROM public.multiplayer_rooms WHERE id = v_room;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T43 starts_at is a single server-issued instant in the future',
        v_start IS NOT NULL AND v_start > NOW()
            AND to_char(v_start AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
                = (v_state1->>'starts_at')
            AND (v_state1->>'starts_at') = (v_state2->>'starts_at'),
        'stored=' || coalesce(v_start::text, 'NULL') || ' told=' || (v_state1->>'starts_at'));

    -- T44: the invitation stores the room and match, so a re-open can restore the game.
    SELECT count(*) INTO v_cnt FROM public.game_invitations
    WHERE id = v_inv AND status = 'ACCEPTED' AND room_id = v_room AND match_id = v_match;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T44 the invitation records the room and match it produced',
        v_cnt = 1, 'rows=' || v_cnt);

    -- T45: accepting twice - a duplicate Realtime event or a double tap - returns the SAME
    --      match and creates nothing new.
    SELECT count(*) INTO v_cnt  FROM public.multiplayer_rooms;
    SELECT count(*) INTO v_cnt2 FROM public.multiplayer_matches;
    SELECT count(*) INTO v_cnt3 FROM public.match_questions WHERE match_id = v_match;

    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.respond_to_game_invitation(v_inv, TRUE);
    PERFORM set_config('role', 'postgres', TRUE);

    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T45 a duplicate accept returns the same match and creates nothing new',
        (v_r->>'already_responded')::boolean IS TRUE
            AND v_r->>'room_id' = v_room::text
            AND v_r->>'match_id' = v_match::text
            AND v_r->>'match_id' = v_state2->>'match_id'
            AND (SELECT count(*) FROM public.multiplayer_rooms) = v_cnt
            AND (SELECT count(*) FROM public.multiplayer_matches) = v_cnt2
            AND (SELECT count(*) FROM public.match_questions WHERE match_id = v_match) = v_cnt3,
        'already=' || (v_r->>'already_responded') || ' same_match=' ||
            (v_r->>'match_id' = v_match::text)::text);

    -- T46: still exactly one ACTIVE match for that room (uq_one_active_match_per_room).
    SELECT count(*) INTO v_cnt FROM public.multiplayer_matches
    WHERE room_id = v_room AND status = 'ACTIVE';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T46 exactly one ACTIVE match exists for the room',
        v_cnt = 1, 'active_matches=' || v_cnt);

    -- T47: the accepter is the room host, so the existing host-only start_match stayed intact.
    SELECT count(*) INTO v_cnt FROM public.multiplayer_rooms WHERE id = v_room AND host_id = v_u2;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T47 the player who accepted became the room host',
        v_cnt = 1, 'rows=' || v_cnt);

    -- T48: no reward, XP or coin row was created by starting a match.
    SELECT count(*) INTO v_cnt FROM public.reward_claims
    WHERE user_id IN (v_u1, v_u2) AND claim_key LIKE 'match_win_%';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T48 accepting a challenge grants no XP, coins or reward claim',
        v_cnt = 0, 'reward_claims=' || v_cnt);

    -- T49: EXPIRY. A stale invitation is expired lazily and can no longer be accepted.
    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u1)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.send_game_invitation(v_u2, 'ONLY_TABLE', 3);
    PERFORM set_config('role', 'postgres', TRUE);
    v_inv := NULLIF(v_r->>'invitation_id', '')::uuid;
    -- NOW() is frozen inside one transaction, so the stale timestamp is set explicitly.
    UPDATE public.game_invitations SET expires_at = NOW() - INTERVAL '2 seconds' WHERE id = v_inv;

    PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
    PERFORM set_config('role', 'authenticated', TRUE);
    v_r := public.list_game_invitations();
    PERFORM set_config('role', 'postgres', TRUE);

    v_err := NULL;
    BEGIN
        PERFORM set_config('request.jwt.claims', jsonb_build_object('sub', v_u2)::text, TRUE);
        PERFORM set_config('role', 'authenticated', TRUE);
        PERFORM public.respond_to_game_invitation(v_inv, TRUE);
    EXCEPTION WHEN OTHERS THEN
        v_err := SQLERRM;
    END;
    PERFORM set_config('role', 'postgres', TRUE);

    SELECT count(*) INTO v_cnt FROM public.game_invitations WHERE id = v_inv AND status = 'EXPIRED';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T49 an expired challenge is EXPIRED and accepting it raises (migration 011)',
        v_cnt = 1 AND v_err IS NOT NULL AND position('expired' in lower(v_err)) > 0,
        'expired_rows=' || v_cnt || ' err=' || coalesce(v_err, 'none'));

    -- T50: Realtime is configured for all three social tables with REPLICA IDENTITY FULL, so
    --      UPDATE and DELETE events survive a receiver_id / user_id filter.
    SELECT count(*) INTO v_cnt FROM pg_publication_tables
    WHERE pubname = 'supabase_realtime'
      AND tablename IN ('friend_requests', 'friends', 'game_invitations');
    SELECT count(*) INTO v_cnt2 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relreplident = 'f'
      AND c.relname IN ('friend_requests', 'friends', 'game_invitations');
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T50 the social tables are published to Realtime with REPLICA IDENTITY FULL',
        v_cnt = 3 AND v_cnt2 = 3,
        'published=' || v_cnt || ' full_identity=' || v_cnt2);

    -- T51: RLS is still enabled on every social table, and no INSERT policy was added.
    SELECT count(*) INTO v_cnt FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relrowsecurity
      AND c.relname IN ('friends', 'friend_requests', 'game_invitations');
    -- No INSERT policy may exist on friends or game_invitations. friend_requests keeps the
    -- sender-only INSERT policy migration 002 gave it; that is the one legitimate write path and it
    -- is still unreachable, because `authenticated` holds no INSERT grant on the table.
    SELECT count(*) INTO v_cnt2 FROM pg_policies
    WHERE schemaname = 'public' AND tablename IN ('friends', 'game_invitations') AND cmd = 'INSERT';
    SELECT count(*) INTO v_cnt3 FROM pg_policies
    WHERE schemaname = 'public' AND tablename = 'friend_requests' AND cmd = 'INSERT'
      AND qual IS NULL AND with_check LIKE '%sender_id%';
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T51 RLS stays on and no client write path was added',
        v_cnt = 3 AND v_cnt2 = 0 AND v_cnt3 = 1
            AND NOT has_table_privilege('authenticated', 'public.friends', 'INSERT')
            AND NOT has_table_privilege('authenticated', 'public.friend_requests', 'INSERT')
            AND NOT has_table_privilege('authenticated', 'public.game_invitations', 'INSERT'),
        'rls_tables=' || v_cnt || ' new_insert_policies=' || v_cnt2 ||
        ' sender_only_request_policy=' || v_cnt3);

    -- =================================================================================
    -- CLEANUP - leave the database exactly as it was found
    -- =================================================================================
    DELETE FROM public.match_questions   WHERE match_id IN (SELECT id FROM public.multiplayer_matches WHERE room_id = ANY (v_rooms));
    DELETE FROM public.multiplayer_matches WHERE room_id = ANY (v_rooms);
    DELETE FROM public.multiplayer_players WHERE room_id = ANY (v_rooms);
    DELETE FROM public.multiplayer_rooms   WHERE id = ANY (v_rooms);
    DELETE FROM public.game_invitations
    WHERE sender_id IN (v_u1, v_u2, v_u3) OR receiver_id IN (v_u1, v_u2, v_u3);
    DELETE FROM public.friend_requests
    WHERE sender_id IN (v_u1, v_u2, v_u3) OR receiver_id IN (v_u1, v_u2, v_u3);
    DELETE FROM public.friends
    WHERE user_id IN (v_u1, v_u2, v_u3) OR friend_id IN (v_u1, v_u2, v_u3);
    DELETE FROM public.api_rate_limits
    WHERE user_id IN (v_u1, v_u2, v_u3)
      AND action_name IN ('find_player', 'friend_request', 'respond_friend',
                          'game_invitation', 'respond_invitation', 'create_room', 'start_match');

    SELECT count(*) INTO v_cnt  FROM public.friends;
    SELECT count(*) INTO v_cnt2 FROM public.friend_requests;
    SELECT count(*) INTO v_cnt3 FROM public.game_invitations;
    v_n := v_n + 1;
    INSERT INTO t_friend_test VALUES (v_n,
        'T52 cleanup: the social tables are back to their original counts',
        v_cnt = v_friends_before AND v_cnt2 = v_requests_before AND v_cnt3 = v_invs_before
            AND NOT EXISTS (SELECT 1 FROM public.multiplayer_rooms WHERE id = ANY (v_rooms)),
        'friends=' || v_cnt || '/' || v_friends_before ||
        ' requests=' || v_cnt2 || '/' || v_requests_before ||
        ' invitations=' || v_cnt3 || '/' || v_invs_before);
END
$do$;

SELECT count(*)                              AS tests,
       count(*) FILTER (WHERE passed)        AS passed,
       count(*) FILTER (WHERE NOT passed)    AS failed,
       coalesce(jsonb_agg(jsonb_build_object('n', n, 'name', name, 'detail', detail)
                          ORDER BY n) FILTER (WHERE NOT passed), '[]'::jsonb) AS failures
FROM t_friend_test;
