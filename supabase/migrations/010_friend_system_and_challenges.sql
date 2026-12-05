-- =====================================================================================
-- TABLE MASTER 25 — Migration 010
-- Working Find Friend by Player ID, friend requests, and real-time friend challenges
-- =====================================================================================
--
-- WHY THIS MIGRATION EXISTS
--   Every part of the friend system was broken at the database level, not in the UI. Verified
--   against the live project (rezwxgyjnpwvcpredsfj) before writing this file:
--
--   1. NO PRIVILEGES. `public.friends` and `public.friend_requests` were
--      `anon=Dxtm | authenticated=Dxtm`. In a PostgreSQL ACL, r=SELECT, w=UPDATE, a=INSERT,
--      d=DELETE; `Dxtm` is TRUNCATE + REFERENCES + TRIGGER (+ MAINTAIN). There is no r, no a, no w
--      and no d, so EVERY client read and write on both tables failed with
--      "permission denied for table ...". Sending or reading a friend request could never work.
--   2. THE PLAYER SEARCH READ A TABLE NOBODY MAY READ. The app searched
--      `/users?or=(player_code.ilike.*X*,email.ilike.*X*)`. `public.users` is `anon=m |
--      authenticated=m` — MAINTAIN only, no SELECT — so that search always returned 403. Its
--      `email.ilike` predicate would also have leaked email addresses had it worked.
--   3. NO WAY TO ACCEPT. `public.friends` has SELECT and DELETE policies but NO INSERT policy, so
--      RLS denies creating a friendship outright, and no accept/reject function existed anywhere
--      (`pg_proc` had only `get_friends_leaderboard`).
--   4. A REJECTION WAS PERMANENT. `friend_requests` carries
--      `friend_requests_sender_id_receiver_id_key UNIQUE (sender_id, receiver_id)` (confirmed live)
--      and rows are never deleted, so after one REJECTED row a second request could never be
--      inserted. send_friend_request() therefore RESETS the existing row instead of inserting.
--   5. NOTHING WAS STREAMED. Migration 002 added `friend_requests` to the `supabase_realtime`
--      publication and migration 004 deliberately dropped it again to save Free Plan quota, so no
--      friend event could ever reach another phone.
--   6. NO CHALLENGE FEATURE EXISTED AT ALL. There was no invitation table, no function and no
--      client call — nothing in `pg_proc` matched invit%/challenge%.
--
-- WHAT THIS MIGRATION DOES
--   * Grants SELECT (and only SELECT) on the three social tables to `authenticated`. All writes go
--     through the SECURITY DEFINER functions below, so no client can insert or update a friendship,
--     a request or an invitation directly. RLS stays on everywhere and no policy is weakened.
--   * Adds `friend_requests.responded_at` and the new `public.game_invitations` table.
--   * Adds find_player_by_code, send_friend_request, respond_to_friend_request, list_friends,
--     list_friend_requests, send_game_invitation, respond_to_game_invitation,
--     cancel_game_invitation, list_game_invitations and invitation_expiry_seconds.
--   * Re-adds `friend_requests` to the Realtime publication and adds `friends` and
--     `game_invitations`, with REPLICA IDENTITY FULL so UPDATE/DELETE events keep their filters.
--     The quota concern behind migration 004 is respected: these tables change only when a player
--     acts, unlike `multiplayer_players`, which is already published and takes a heartbeat UPDATE
--     per player every ~10 seconds.
--
-- PRIVACY — WHAT IS DELIBERATELY NOT EXPOSED
--   * `public.users` keeps its existing grants (no SELECT for anon or authenticated) and gets no
--     new policy. It is read only inside SECURITY DEFINER functions that return `player_code` and
--     nothing else from it.
--   * No function in this file ever returns `users.email` or `users.role`. Search is by Player ID
--     only, and a result carries display name, player code, avatar/skin id and level — the same
--     fields the friends leaderboard already shows.
--   * `match_questions.correct_answer` remains unreadable and unpublished.
--
-- REUSE — NO PARALLEL MATCH ENGINE
--   Accepting a challenge creates ONE room through the existing `create_private_room`, seats both
--   players, then calls migration 008's existing `start_match`. A challenge therefore produces
--   exactly the same server-authoritative match as a host pressing START: one match row, one shared
--   `starts_at`, one 20-question set, a host-only idempotent start, and the
--   `uq_one_active_match_per_room` index behind it. Neither player presses Start afterwards.
--
-- HOW TO CALL THESE FUNCTIONS
--   They are plpgsql, hence VOLATILE, and some of them write. PostgREST refuses to invoke a
--   VOLATILE function with GET, so every client must call them as
--   POST /rest/v1/rpc/<function_name> with a JSON body of the arguments.
--
-- STYLE NOTE
--   Lookups use scalar variables (with %TYPE where a column type is involved) and explicit
--   IS NULL / FOUND checks. A bare `RECORD` that a SELECT INTO never filled raises
--   "record ... is not assigned yet" the moment a field is read, which would break the common
--   first-time path (no existing request row, no existing profile row).
-- =====================================================================================

-- -------------------------------------------------------------------------------------
-- 1. How long an invitation stays open
-- -------------------------------------------------------------------------------------
-- Declared first: the game_invitations table below uses it in a column DEFAULT, and a DEFAULT is
-- resolved when the table is created.
CREATE OR REPLACE FUNCTION public.invitation_expiry_seconds()
RETURNS INT
LANGUAGE sql
STABLE
SET search_path = public, extensions, pg_temp
AS $$
    -- Three minutes: long enough to read and answer, short enough that a sender is never left
    -- staring at WAITING FOR OPPONENT forever.
    SELECT 180;
$$;

-- -------------------------------------------------------------------------------------
-- 2. friend_requests: when a request was answered
-- -------------------------------------------------------------------------------------
ALTER TABLE public.friend_requests
    ADD COLUMN IF NOT EXISTS responded_at TIMESTAMPTZ;

COMMENT ON COLUMN public.friend_requests.responded_at IS
    'When the receiver accepted or rejected. NULL while PENDING.';
COMMENT ON COLUMN public.friend_requests.status IS
    'PENDING / ACCEPTED / REJECTED. Rows are never deleted, so send_friend_request() resets a '
    'REJECTED row back to PENDING instead of inserting a duplicate: '
    'friend_requests_sender_id_receiver_id_key makes a second row impossible.';

CREATE INDEX IF NOT EXISTS idx_friend_requests_sender
    ON public.friend_requests (sender_id, status);

-- -------------------------------------------------------------------------------------
-- 3. game_invitations: a friend challenge
-- -------------------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS public.game_invitations (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    sender_id     UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    receiver_id   UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    game_mode     TEXT NOT NULL DEFAULT 'ONLY_TABLE'
                  CHECK (game_mode IN ('ONLY_TABLE', 'BALLOON_POPUP')),
    balloon_speed INT  NOT NULL DEFAULT 3 CHECK (balloon_speed BETWEEN 1 AND 5),
    status        TEXT NOT NULL DEFAULT 'PENDING'
                  CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'CANCELLED', 'EXPIRED')),
    -- Filled in by respond_to_game_invitation when the challenge becomes a real match.
    room_id       UUID REFERENCES public.multiplayer_rooms(id) ON DELETE SET NULL,
    match_id      UUID REFERENCES public.multiplayer_matches(id) ON DELETE SET NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at    TIMESTAMPTZ NOT NULL
                  DEFAULT NOW() + (public.invitation_expiry_seconds() * INTERVAL '1 second'),
    responded_at  TIMESTAMPTZ,
    CONSTRAINT game_invitation_not_self CHECK (sender_id <> receiver_id)
);

-- One live invitation per ordered pair: two competing taps cannot create two invitations, and a
-- second challenge while one is pending is reported instead of duplicated.
CREATE UNIQUE INDEX IF NOT EXISTS uq_one_pending_invitation_per_pair
    ON public.game_invitations (sender_id, receiver_id)
    WHERE status = 'PENDING';

CREATE INDEX IF NOT EXISTS idx_invitations_receiver ON public.game_invitations (receiver_id, status);
CREATE INDEX IF NOT EXISTS idx_invitations_sender   ON public.game_invitations (sender_id, status);

COMMENT ON TABLE public.game_invitations IS
    'Friend challenges. Accepting one creates a room and starts a match through migration 008 '
    'start_match(), so both phones share one match id, one question set and one starts_at.';
COMMENT ON COLUMN public.game_invitations.expires_at IS
    'Invitations never stay pending forever. list_game_invitations() and '
    'respond_to_game_invitation() expire stale rows lazily, so no cron job is required.';

-- -------------------------------------------------------------------------------------
-- 4. Privileges: SELECT only. Every write goes through a SECURITY DEFINER function.
-- -------------------------------------------------------------------------------------
GRANT USAGE ON SCHEMA public TO authenticated;

GRANT SELECT ON TABLE public.friends          TO authenticated;
GRANT SELECT ON TABLE public.friend_requests  TO authenticated;
GRANT SELECT ON TABLE public.game_invitations TO authenticated;

-- `anon` gets nothing: an unauthenticated caller must not enumerate friendships, pending requests
-- or invitations.
REVOKE ALL ON TABLE public.friends          FROM anon;
REVOKE ALL ON TABLE public.friend_requests  FROM anon;
REVOKE ALL ON TABLE public.game_invitations FROM anon;

-- -------------------------------------------------------------------------------------
-- 5. Row Level Security
-- -------------------------------------------------------------------------------------
ALTER TABLE public.game_invitations ENABLE ROW LEVEL SECURITY;

-- `friends` and `friend_requests` already have their SELECT policies from migration 002 (own rows
-- only). Only the invitation policy is new. No policy is dropped or weakened, and no INSERT or
-- UPDATE policy is added: direct client writes stay impossible.
DROP POLICY IF EXISTS "Invitations visible to both players" ON public.game_invitations;
CREATE POLICY "Invitations visible to both players"
    ON public.game_invitations FOR SELECT TO authenticated
    USING (auth.uid() = sender_id OR auth.uid() = receiver_id);

-- -------------------------------------------------------------------------------------
-- 6. find_player_by_code — the ONLY way to look another player up
-- -------------------------------------------------------------------------------------
-- Replaces the app's direct read of /users, which (a) was denied because `users` has no SELECT
-- grant and (b) searched email.ilike as well. Returns the display name, Player ID, avatar and level
-- of one player plus what the caller's relationship to them already is, so the UI can show
-- PLAYER NOT FOUND / SEND FRIEND REQUEST / already friends / awaiting their answer.
-- It never returns an email address, a role or any other account detail.
CREATE OR REPLACE FUNCTION public.find_player_by_code(p_player_code TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me       UUID := auth.uid();
    v_raw      TEXT := UPPER(TRIM(COALESCE(p_player_code, '')));
    v_prefixed TEXT;
    v_uid      UUID;
    v_code     TEXT;
    v_name     public.user_profiles.display_name%TYPE;
    v_avatar   public.user_profiles.avatar_id%TYPE;
    v_skin     public.user_profiles.robot_skin_id%TYPE;
    v_level    public.user_profiles.level%TYPE;
    v_xp       public.user_profiles.total_xp%TYPE;
    v_relation TEXT := 'NONE';
    v_req_id     UUID;
    v_req_status TEXT;
    v_req_sender UUID;
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;
    IF v_raw = '' THEN
        RAISE EXCEPTION 'Enter a Player ID to search for.';
    END IF;
    -- Enumeration guard: a Player ID is not a secret, but it must not be brute-forceable.
    PERFORM public.enforce_rate_limit(v_me, 'find_player', 30);

    -- Accept both "TM25-752C4B" and "752C4B".
    v_prefixed := CASE WHEN LEFT(v_raw, 5) = 'TM25-' THEN v_raw ELSE 'TM25-' || v_raw END;

    SELECT u.id, u.player_code INTO v_uid, v_code
    FROM public.users u
    WHERE u.player_code = v_prefixed OR u.player_code = v_raw
    LIMIT 1;

    IF v_uid IS NULL THEN
        -- Same shape as a hit, so the client renders PLAYER NOT FOUND without special-casing.
        RETURN jsonb_build_object('found', FALSE, 'searched_code', v_prefixed);
    END IF;

    -- No profile row is not an error: the COALESCEs below supply the defaults.
    SELECT p.display_name, p.avatar_id, p.robot_skin_id, p.level, p.total_xp
    INTO v_name, v_avatar, v_skin, v_level, v_xp
    FROM public.user_profiles p
    WHERE p.user_id = v_uid;

    IF v_uid = v_me THEN
        v_relation := 'SELF';
    ELSIF EXISTS (
        SELECT 1 FROM public.friends f
        WHERE (f.user_id = v_me AND f.friend_id = v_uid)
           OR (f.user_id = v_uid AND f.friend_id = v_me)
    ) THEN
        v_relation := 'ALREADY_FRIENDS';
    ELSE
        SELECT r.id, r.status, r.sender_id INTO v_req_id, v_req_status, v_req_sender
        FROM public.friend_requests r
        WHERE (r.sender_id = v_me AND r.receiver_id = v_uid)
           OR (r.sender_id = v_uid AND r.receiver_id = v_me)
        ORDER BY r.created_at DESC
        LIMIT 1;

        IF v_req_id IS NOT NULL THEN
            v_relation := CASE
                WHEN v_req_status = 'PENDING' AND v_req_sender = v_me THEN 'REQUEST_SENT'
                WHEN v_req_status = 'PENDING'                        THEN 'REQUEST_RECEIVED'
                ELSE v_req_status
            END;
        END IF;
    END IF;

    RETURN jsonb_build_object(
        'found',         TRUE,
        'user_id',       v_uid,
        'player_code',   v_code,
        'display_name',  COALESCE(v_name, 'Player'),
        'avatar_id',     v_avatar,
        'robot_skin_id', v_skin,
        'level',         COALESCE(v_level, 1),
        'total_xp',      COALESCE(v_xp, 0),
        'is_self',       v_uid = v_me,
        'relationship',  v_relation,
        'request_id',    v_req_id
    );
END;
$$;

-- -------------------------------------------------------------------------------------
-- 7. send_friend_request
-- -------------------------------------------------------------------------------------
-- Idempotent and duplicate-proof: an existing PENDING request is reported, not duplicated; an
-- ACCEPTED pair is reported as already friends; a REJECTED row is reset to PENDING, which is what
-- makes "ask again after a rejection" possible despite UNIQUE(sender_id, receiver_id).
CREATE OR REPLACE FUNCTION public.send_friend_request(p_receiver_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me             UUID := auth.uid();
    v_recv_code      TEXT;
    v_name           public.user_profiles.display_name%TYPE;
    v_avatar         public.user_profiles.avatar_id%TYPE;
    v_level          public.user_profiles.level%TYPE;
    v_existing_id    UUID;
    v_existing_stat  TEXT;
    v_reverse_id     UUID;
    v_id             UUID;
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;
    PERFORM public.enforce_rate_limit(v_me, 'friend_request', 20);

    IF p_receiver_id IS NULL THEN
        RAISE EXCEPTION 'PLAYER NOT FOUND';
    END IF;
    IF p_receiver_id = v_me THEN
        RAISE EXCEPTION 'You cannot send a friend request to yourself.';
    END IF;

    SELECT u.player_code INTO v_recv_code FROM public.users u WHERE u.id = p_receiver_id;
    IF v_recv_code IS NULL THEN
        RAISE EXCEPTION 'PLAYER NOT FOUND';
    END IF;

    SELECT p.display_name, p.avatar_id, p.level INTO v_name, v_avatar, v_level
    FROM public.user_profiles p WHERE p.user_id = p_receiver_id;

    IF EXISTS (
        SELECT 1 FROM public.friends f
        WHERE (f.user_id = v_me AND f.friend_id = p_receiver_id)
           OR (f.user_id = p_receiver_id AND f.friend_id = v_me)
    ) THEN
        RETURN jsonb_build_object(
            'status', 'ALREADY_FRIENDS',
            'receiver_id', p_receiver_id,
            'receiver_code', v_recv_code,
            'receiver_name', COALESCE(v_name, 'Player'),
            'avatar_id', v_avatar,
            'message', 'You are already friends with ' || COALESCE(v_name, 'that player') || '.'
        );
    END IF;

    -- Lock the pair row so two simultaneous taps cannot both insert.
    SELECT r.id, r.status INTO v_existing_id, v_existing_stat
    FROM public.friend_requests r
    WHERE r.sender_id = v_me AND r.receiver_id = p_receiver_id
    FOR UPDATE;

    -- They already asked us: answer that request instead of creating a crossed pair.
    SELECT r.id INTO v_reverse_id
    FROM public.friend_requests r
    WHERE r.sender_id = p_receiver_id AND r.receiver_id = v_me AND r.status = 'PENDING';

    IF v_reverse_id IS NOT NULL THEN
        RETURN jsonb_build_object(
            'status', 'THEY_ALREADY_ASKED',
            'request_id', v_reverse_id,
            'receiver_id', p_receiver_id,
            'receiver_code', v_recv_code,
            'receiver_name', COALESCE(v_name, 'Player'),
            'avatar_id', v_avatar,
            'message', COALESCE(v_name, 'That player') ||
                       ' already sent you a request. Accept it in your requests list.'
        );
    END IF;

    IF v_existing_id IS NOT NULL AND v_existing_stat = 'PENDING' THEN
        RETURN jsonb_build_object(
            'status', 'ALREADY_PENDING',
            'request_id', v_existing_id,
            'receiver_id', p_receiver_id,
            'receiver_code', v_recv_code,
            'receiver_name', COALESCE(v_name, 'Player'),
            'avatar_id', v_avatar,
            'message', 'Your friend request is already waiting for ' ||
                       COALESCE(v_name, 'that player') || '.'
        );
    END IF;

    IF v_existing_id IS NOT NULL THEN
        -- A REJECTED row is reused: UNIQUE(sender_id, receiver_id) forbids a second row.
        UPDATE public.friend_requests
        SET status = 'PENDING', created_at = NOW(), responded_at = NULL
        WHERE id = v_existing_id
        RETURNING id INTO v_id;
    ELSE
        INSERT INTO public.friend_requests (sender_id, receiver_id, status)
        VALUES (v_me, p_receiver_id, 'PENDING')
        RETURNING id INTO v_id;
    END IF;

    RETURN jsonb_build_object(
        'status', 'SENT',
        'request_id', v_id,
        'receiver_id', p_receiver_id,
        'receiver_code', v_recv_code,
        'receiver_name', COALESCE(v_name, 'Player'),
        'avatar_id', v_avatar,
        'level', COALESCE(v_level, 1),
        'message', 'FRIEND REQUEST SENT'
    );
END;
$$;

-- -------------------------------------------------------------------------------------
-- 8. respond_to_friend_request — accept or reject, atomically
-- -------------------------------------------------------------------------------------
-- Only the receiver may answer, only a PENDING request may change, and a repeat call returns the
-- stored outcome instead of acting twice. Accepting inserts BOTH directions of the friendship in
-- the same transaction, so the two friends lists can never disagree.
CREATE OR REPLACE FUNCTION public.respond_to_friend_request(p_request_id UUID, p_accept BOOLEAN)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me           UUID := auth.uid();
    v_req_id       UUID;
    v_req_sender   UUID;
    v_req_receiver UUID;
    v_req_status   TEXT;
    v_code         TEXT;
    v_name         public.user_profiles.display_name%TYPE;
    v_avatar       public.user_profiles.avatar_id%TYPE;
    v_skin         public.user_profiles.robot_skin_id%TYPE;
    v_level        public.user_profiles.level%TYPE;
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;
    PERFORM public.enforce_rate_limit(v_me, 'respond_friend', 30);

    SELECT r.id, r.sender_id, r.receiver_id, r.status
    INTO v_req_id, v_req_sender, v_req_receiver, v_req_status
    FROM public.friend_requests r
    WHERE r.id = p_request_id
    FOR UPDATE;

    IF v_req_id IS NULL THEN
        RAISE EXCEPTION 'That friend request no longer exists.';
    END IF;
    IF v_req_receiver <> v_me THEN
        RAISE EXCEPTION 'Only the player who received this request can answer it.';
    END IF;

    SELECT u.player_code INTO v_code FROM public.users u WHERE u.id = v_req_sender;
    SELECT p.display_name, p.avatar_id, p.robot_skin_id, p.level
    INTO v_name, v_avatar, v_skin, v_level
    FROM public.user_profiles p WHERE p.user_id = v_req_sender;

    -- Already answered (a duplicate tap, a retry, or two phones): report the stored result.
    IF v_req_status <> 'PENDING' THEN
        RETURN jsonb_build_object(
            'status', v_req_status,
            'already_responded', TRUE,
            'request_id', v_req_id,
            'friend', jsonb_build_object(
                'user_id', v_req_sender,
                'player_code', v_code,
                'display_name', COALESCE(v_name, 'Player'),
                'avatar_id', v_avatar,
                'robot_skin_id', v_skin,
                'level', COALESCE(v_level, 1)
            )
        );
    END IF;

    UPDATE public.friend_requests
    SET status = CASE WHEN p_accept THEN 'ACCEPTED' ELSE 'REJECTED' END,
        responded_at = NOW()
    WHERE id = v_req_id;

    IF p_accept THEN
        -- Both directions in one transaction: a friendship is a pair, never a single row.
        -- ON CONFLICT targets friends_user_id_friend_id_key, confirmed present live.
        INSERT INTO public.friends (user_id, friend_id)
        VALUES (v_me, v_req_sender), (v_req_sender, v_me)
        ON CONFLICT (user_id, friend_id) DO NOTHING;
    END IF;

    RETURN jsonb_build_object(
        'status', CASE WHEN p_accept THEN 'ACCEPTED' ELSE 'REJECTED' END,
        'already_responded', FALSE,
        'request_id', v_req_id,
        'friend', jsonb_build_object(
            'user_id', v_req_sender,
            'player_code', v_code,
            'display_name', COALESCE(v_name, 'Player'),
            'avatar_id', v_avatar,
            'robot_skin_id', v_skin,
            'level', COALESCE(v_level, 1)
        )
    );
END;
$$;

-- -------------------------------------------------------------------------------------
-- 9. list_friends — the friends list both phones render
-- -------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.list_friends()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me UUID := auth.uid();
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;

    RETURN COALESCE((
        SELECT jsonb_agg(jsonb_build_object(
                   'user_id',       f.friend_id,
                   'player_code',   u.player_code,
                   'display_name',  COALESCE(p.display_name, 'Player'),
                   'avatar_id',     p.avatar_id,
                   'robot_skin_id', p.robot_skin_id,
                   'level',         COALESCE(p.level, 1),
                   'total_xp',      COALESCE(p.total_xp, 0),
                   'since',         to_char(f.created_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
               ) ORDER BY COALESCE(p.display_name, 'Player'), f.created_at)
        FROM public.friends f
        JOIN public.users u              ON u.id = f.friend_id
        LEFT JOIN public.user_profiles p ON p.user_id = f.friend_id
        WHERE f.user_id = v_me
    ), '[]'::jsonb);
END;
$$;

-- -------------------------------------------------------------------------------------
-- 10. list_friend_requests — incoming by default, outgoing on request
-- -------------------------------------------------------------------------------------
-- The sender's OUTGOING view is what tells them ACCEPTED or REJECTED without polling for rows they
-- are not allowed to see any other way.
CREATE OR REPLACE FUNCTION public.list_friend_requests(p_direction TEXT DEFAULT 'INCOMING')
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me  UUID := auth.uid();
    v_dir TEXT := UPPER(TRIM(COALESCE(p_direction, 'INCOMING')));
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;
    IF v_dir NOT IN ('INCOMING', 'OUTGOING') THEN
        RAISE EXCEPTION 'Direction must be INCOMING or OUTGOING.';
    END IF;

    RETURN COALESCE((
        SELECT jsonb_agg(jsonb_build_object(
                   'request_id',    r.id,
                   'direction',     v_dir,
                   'status',        r.status,
                   'other_user_id', CASE WHEN v_dir = 'INCOMING' THEN r.sender_id ELSE r.receiver_id END,
                   'player_code',   u.player_code,
                   'display_name',  COALESCE(p.display_name, 'Player'),
                   'avatar_id',     p.avatar_id,
                   'level',         COALESCE(p.level, 1),
                   'created_at',    to_char(r.created_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
                   'responded_at',  to_char(r.responded_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
               ) ORDER BY r.created_at DESC)
        FROM public.friend_requests r
        JOIN public.users u
          ON u.id = CASE WHEN v_dir = 'INCOMING' THEN r.sender_id ELSE r.receiver_id END
        LEFT JOIN public.user_profiles p
          ON p.user_id = CASE WHEN v_dir = 'INCOMING' THEN r.sender_id ELSE r.receiver_id END
        WHERE (v_dir = 'INCOMING' AND r.receiver_id = v_me)
           OR (v_dir = 'OUTGOING' AND r.sender_id = v_me)
    ), '[]'::jsonb);
END;
$$;

-- -------------------------------------------------------------------------------------
-- 11. send_game_invitation — challenge a friend
-- -------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.send_game_invitation(
    p_receiver_id   UUID,
    p_game_mode     TEXT DEFAULT 'ONLY_TABLE',
    p_balloon_speed INT  DEFAULT 3
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me          UUID := auth.uid();
    v_mode        TEXT := UPPER(TRIM(COALESCE(p_game_mode, 'ONLY_TABLE')));
    v_speed       INT  := COALESCE(p_balloon_speed, 3);
    v_recv_code   TEXT;
    v_name        public.user_profiles.display_name%TYPE;
    v_avatar      public.user_profiles.avatar_id%TYPE;
    v_exists_id   UUID;
    v_exists_mode TEXT;
    v_exists_spd  INT;
    v_exists_exp  TIMESTAMPTZ;
    v_reverse_id  UUID;
    v_id          UUID;
    v_expires     TIMESTAMPTZ;
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;
    PERFORM public.enforce_rate_limit(v_me, 'game_invitation', 12);

    IF v_mode NOT IN ('ONLY_TABLE', 'BALLOON_POPUP') THEN
        RAISE EXCEPTION 'Unknown game mode. Choose ONLY_TABLE or BALLOON_POPUP.';
    END IF;
    IF v_speed NOT BETWEEN 1 AND 5 THEN
        RAISE EXCEPTION 'Balloon speed must be between 1 (VERY LOW) and 5 (VERY HIGH).';
    END IF;
    IF p_receiver_id IS NULL OR p_receiver_id = v_me THEN
        RAISE EXCEPTION 'Choose a friend to challenge.';
    END IF;

    -- A challenge is only possible between friends.
    IF NOT EXISTS (
        SELECT 1 FROM public.friends f
        WHERE (f.user_id = v_me AND f.friend_id = p_receiver_id)
           OR (f.user_id = p_receiver_id AND f.friend_id = v_me)
    ) THEN
        RAISE EXCEPTION 'You can only challenge a player who is already in your friends list.';
    END IF;

    SELECT u.player_code INTO v_recv_code FROM public.users u WHERE u.id = p_receiver_id;
    SELECT p.display_name, p.avatar_id INTO v_name, v_avatar
    FROM public.user_profiles p WHERE p.user_id = p_receiver_id;

    -- Lazy expiry, so nothing stays PENDING forever and no cron job is needed.
    UPDATE public.game_invitations
    SET status = 'EXPIRED'
    WHERE status = 'PENDING'
      AND expires_at < NOW()
      AND (sender_id = v_me OR receiver_id = v_me);

    SELECT i.id, i.game_mode, i.balloon_speed, i.expires_at
    INTO v_exists_id, v_exists_mode, v_exists_spd, v_exists_exp
    FROM public.game_invitations i
    WHERE i.sender_id = v_me AND i.receiver_id = p_receiver_id AND i.status = 'PENDING'
    FOR UPDATE;

    IF v_exists_id IS NOT NULL THEN
        RETURN jsonb_build_object(
            'status', 'ALREADY_PENDING',
            'invitation_id', v_exists_id,
            'receiver_id', p_receiver_id,
            'receiver_code', v_recv_code,
            'receiver_name', COALESCE(v_name, 'Player'),
            'avatar_id', v_avatar,
            'game_mode', v_exists_mode,
            'balloon_speed', v_exists_spd,
            'expires_at', to_char(v_exists_exp, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
            'message', 'Your challenge is already waiting for ' ||
                       COALESCE(v_name, 'that player') || '.'
        );
    END IF;

    -- They challenged us first: answer that invitation rather than crossing two of them.
    SELECT i.id INTO v_reverse_id
    FROM public.game_invitations i
    WHERE i.sender_id = p_receiver_id AND i.receiver_id = v_me AND i.status = 'PENDING';

    IF v_reverse_id IS NOT NULL THEN
        RETURN jsonb_build_object(
            'status', 'THEY_ALREADY_CHALLENGED',
            'invitation_id', v_reverse_id,
            'receiver_id', p_receiver_id,
            'receiver_code', v_recv_code,
            'receiver_name', COALESCE(v_name, 'Player'),
            'message', COALESCE(v_name, 'That player') ||
                       ' already challenged you. Accept it in your invitations.'
        );
    END IF;

    INSERT INTO public.game_invitations (sender_id, receiver_id, game_mode, balloon_speed)
    VALUES (v_me, p_receiver_id, v_mode, v_speed)
    RETURNING id, expires_at INTO v_id, v_expires;

    RETURN jsonb_build_object(
        'status', 'SENT',
        'invitation_id', v_id,
        'receiver_id', p_receiver_id,
        'receiver_code', v_recv_code,
        'receiver_name', COALESCE(v_name, 'Player'),
        'avatar_id', v_avatar,
        'game_mode', v_mode,
        'balloon_speed', v_speed,
        'expires_at', to_char(v_expires, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'message', 'GAME REQUEST SENT - WAITING FOR OPPONENT'
    );
END;
$$;

-- -------------------------------------------------------------------------------------
-- 12. respond_to_game_invitation — accept or reject a challenge
-- -------------------------------------------------------------------------------------
-- Accepting is ONE atomic transaction that creates the room, seats both players, starts the match
-- through migration 008's start_match(), and records the room and match on the invitation. The
-- invitation row is locked FOR UPDATE and re-checked, so two competing accepts cannot both run, and
-- a repeat call returns the SAME room and match instead of creating a second one.
CREATE OR REPLACE FUNCTION public.respond_to_game_invitation(p_invitation_id UUID, p_accept BOOLEAN)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me           UUID := auth.uid();
    v_inv_id       UUID;
    v_inv_sender   UUID;
    v_inv_receiver UUID;
    v_inv_status   TEXT;
    v_inv_mode     TEXT;
    v_inv_speed    INT;
    v_inv_room     UUID;
    v_inv_match    UUID;
    v_inv_expires  TIMESTAMPTZ;
    v_chall_code   TEXT;
    v_room         JSONB;
    v_room_id      UUID;
    v_state        JSONB;
    v_match_id     UUID;
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;
    PERFORM public.enforce_rate_limit(v_me, 'respond_invitation', 20);

    SELECT i.id, i.sender_id, i.receiver_id, i.status, i.game_mode, i.balloon_speed,
           i.room_id, i.match_id, i.expires_at
    INTO v_inv_id, v_inv_sender, v_inv_receiver, v_inv_status, v_inv_mode, v_inv_speed,
         v_inv_room, v_inv_match, v_inv_expires
    FROM public.game_invitations i
    WHERE i.id = p_invitation_id
    FOR UPDATE;

    IF v_inv_id IS NULL THEN
        RAISE EXCEPTION 'That invitation no longer exists.';
    END IF;
    IF v_inv_receiver <> v_me THEN
        RAISE EXCEPTION 'Only the invited player can answer this invitation.';
    END IF;

    SELECT u.player_code INTO v_chall_code FROM public.users u WHERE u.id = v_inv_sender;

    -- Already answered: return the stored outcome. This is what makes a duplicate Realtime event,
    -- a double tap or a retry harmless - it can never create a second match.
    IF v_inv_status <> 'PENDING' THEN
        RETURN jsonb_build_object(
            'invitation_id', v_inv_id,
            'invitation_status', v_inv_status,
            'already_responded', TRUE,
            'challenger_id', v_inv_sender,
            'challenger_code', v_chall_code,
            'room_id', v_inv_room,
            'match_id', v_inv_match
        ) || CASE
            WHEN v_inv_status = 'ACCEPTED' AND v_inv_room IS NOT NULL
                THEN public.get_room_state(v_inv_room)
            ELSE '{}'::jsonb
        END;
    END IF;

    -- Never pending forever.
    IF v_inv_expires < NOW() THEN
        UPDATE public.game_invitations
        SET status = 'EXPIRED', responded_at = NOW()
        WHERE id = v_inv_id;
        RAISE EXCEPTION 'That invitation has expired. Ask your friend to send a new one.';
    END IF;

    IF NOT p_accept THEN
        UPDATE public.game_invitations
        SET status = 'REJECTED', responded_at = NOW()
        WHERE id = v_inv_id;
        RETURN jsonb_build_object(
            'invitation_id', v_inv_id,
            'invitation_status', 'REJECTED',
            'already_responded', FALSE,
            'challenger_id', v_inv_sender,
            'message', 'Invitation declined.'
        );
    END IF;

    -- Re-validate eligibility at accept time, not only when the invitation was sent: the
    -- friendship may have been removed in between.
    IF NOT EXISTS (
        SELECT 1 FROM public.friends f
        WHERE (f.user_id = v_me AND f.friend_id = v_inv_sender)
           OR (f.user_id = v_inv_sender AND f.friend_id = v_me)
    ) THEN
        UPDATE public.game_invitations
        SET status = 'CANCELLED', responded_at = NOW()
        WHERE id = v_inv_id;
        RAISE EXCEPTION 'You are no longer friends with that player, so the challenge cannot start.';
    END IF;

    -- One shared room. The player who accepts becomes the room host, which lets the existing
    -- host-only start_match() be reused unchanged instead of duplicating its logic.
    v_room    := public.create_private_room('FRIEND_1V1', v_inv_mode, v_inv_speed);
    v_room_id := (v_room->>'room_id')::uuid;

    -- Seat the challenger too, so start_match() sees two real players.
    INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
    SELECT v_room_id, v_inv_sender, COALESCE(p.display_name, 'Player')
    FROM public.user_profiles p
    WHERE p.user_id = v_inv_sender
    ON CONFLICT (room_id, user_id) DO NOTHING;

    -- A challenger with no profile row still gets a seat: two real players are required to start.
    IF NOT EXISTS (
        SELECT 1 FROM public.multiplayer_players
        WHERE room_id = v_room_id AND user_id = v_inv_sender
    ) THEN
        INSERT INTO public.multiplayer_players (room_id, user_id, display_name)
        VALUES (v_room_id, v_inv_sender, 'Player')
        ON CONFLICT (room_id, user_id) DO NOTHING;
    END IF;

    -- The same authoritative start as a host pressing START: one match, one starts_at, 20 shared
    -- questions, guarded by uq_one_active_match_per_room. If this raises, the whole accept rolls
    -- back and no half-built room is left behind.
    v_state    := public.start_match(v_room_id);
    v_match_id := NULLIF(v_state->>'match_id', '')::uuid;

    UPDATE public.game_invitations
    SET status = 'ACCEPTED', responded_at = NOW(), room_id = v_room_id, match_id = v_match_id
    WHERE id = v_inv_id;

    RETURN v_state || jsonb_build_object(
        'invitation_id', v_inv_id,
        'invitation_status', 'ACCEPTED',
        'already_responded', FALSE,
        'challenger_id', v_inv_sender,
        'challenger_code', v_chall_code
    );
END;
$$;

-- -------------------------------------------------------------------------------------
-- 13. cancel_game_invitation — the sender stops waiting
-- -------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.cancel_game_invitation(p_invitation_id UUID)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me         UUID := auth.uid();
    v_inv_id     UUID;
    v_inv_sender UUID;
    v_inv_status TEXT;
    v_inv_room   UUID;
    v_inv_match  UUID;
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;

    SELECT i.id, i.sender_id, i.status, i.room_id, i.match_id
    INTO v_inv_id, v_inv_sender, v_inv_status, v_inv_room, v_inv_match
    FROM public.game_invitations i
    WHERE i.id = p_invitation_id
    FOR UPDATE;

    IF v_inv_id IS NULL THEN
        RAISE EXCEPTION 'That invitation no longer exists.';
    END IF;

    -- Already answered: report it instead of undoing a match that exists.
    IF v_inv_status <> 'PENDING' THEN
        RETURN jsonb_build_object(
            'invitation_id', v_inv_id,
            'invitation_status', v_inv_status,
            'already_responded', TRUE,
            'room_id', v_inv_room,
            'match_id', v_inv_match
        );
    END IF;

    UPDATE public.game_invitations
    SET status = 'CANCELLED', responded_at = NOW()
    WHERE id = v_inv_id AND sender_id = v_me;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Only the player who sent this challenge can cancel it.';
    END IF;

    RETURN jsonb_build_object(
        'invitation_id', v_inv_id,
        'invitation_status', 'CANCELLED',
        'already_responded', FALSE,
        'message', 'Challenge cancelled.'
    );
END;
$$;

-- -------------------------------------------------------------------------------------
-- 14. list_game_invitations — both directions, with stale rows expired first
-- -------------------------------------------------------------------------------------
-- This is what the app calls on start-up, on resume and after every Realtime event, so an
-- invitation that arrived while the phone was offline or backgrounded is never lost.
CREATE OR REPLACE FUNCTION public.list_game_invitations()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, extensions, pg_temp
AS $$
DECLARE
    v_me UUID := auth.uid();
BEGIN
    IF v_me IS NULL THEN
        RAISE EXCEPTION 'Not authenticated';
    END IF;

    UPDATE public.game_invitations
    SET status = 'EXPIRED'
    WHERE status = 'PENDING'
      AND expires_at < NOW()
      AND (sender_id = v_me OR receiver_id = v_me);

    RETURN COALESCE((
        SELECT jsonb_agg(jsonb_build_object(
                   'invitation_id', i.id,
                   'direction',     CASE WHEN i.receiver_id = v_me THEN 'INCOMING' ELSE 'OUTGOING' END,
                   'status',        i.status,
                   'game_mode',     i.game_mode,
                   'balloon_speed', i.balloon_speed,
                   'other_user_id', CASE WHEN i.receiver_id = v_me THEN i.sender_id ELSE i.receiver_id END,
                   'player_code',   u.player_code,
                   'display_name',  COALESCE(p.display_name, 'Player'),
                   'avatar_id',     p.avatar_id,
                   'level',         COALESCE(p.level, 1),
                   'room_id',       i.room_id,
                   'match_id',      i.match_id,
                   'created_at',    to_char(i.created_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
                   'expires_at',    to_char(i.expires_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
                   'responded_at',  to_char(i.responded_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
                   'seconds_left',  GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (i.expires_at - NOW())))::INT)
               ) ORDER BY i.created_at DESC)
        FROM public.game_invitations i
        JOIN public.users u
          ON u.id = CASE WHEN i.receiver_id = v_me THEN i.sender_id ELSE i.receiver_id END
        LEFT JOIN public.user_profiles p
          ON p.user_id = CASE WHEN i.receiver_id = v_me THEN i.sender_id ELSE i.receiver_id END
        WHERE i.sender_id = v_me OR i.receiver_id = v_me
    ), '[]'::jsonb);
END;
$$;

-- -------------------------------------------------------------------------------------
-- 15. Realtime: publish the social tables and make their filters survive UPDATE/DELETE
-- -------------------------------------------------------------------------------------
DO $$
DECLARE
    v_table TEXT;
BEGIN
    -- Membership is checked first rather than relying on an exception code that differs between
    -- PostgreSQL versions.
    FOREACH v_table IN ARRAY ARRAY['friend_requests', 'friends', 'game_invitations'] LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_publication_tables
            WHERE pubname = 'supabase_realtime' AND tablename = v_table
        ) THEN
            EXECUTE format('ALTER PUBLICATION supabase_realtime ADD TABLE public.%I', v_table);
        END IF;
    END LOOP;
END $$;

-- PostgreSQL logical decoding only emits REPLICA IDENTITY columns in the old record, so with the
-- default (primary key) identity a `receiver_id=eq.X` filter drops every UPDATE and DELETE event.
-- This is the same fix migration 009 applied to the multiplayer tables.
ALTER TABLE public.friend_requests  REPLICA IDENTITY FULL;
ALTER TABLE public.friends          REPLICA IDENTITY FULL;
ALTER TABLE public.game_invitations REPLICA IDENTITY FULL;

-- -------------------------------------------------------------------------------------
-- 16. Function privileges: signed-in players only, never anon, never PUBLIC
-- -------------------------------------------------------------------------------------
REVOKE ALL ON FUNCTION public.invitation_expiry_seconds()               FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.find_player_by_code(TEXT)                 FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.send_friend_request(UUID)                 FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.respond_to_friend_request(UUID, BOOLEAN)  FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.list_friends()                            FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.list_friend_requests(TEXT)                FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.send_game_invitation(UUID, TEXT, INT)     FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.respond_to_game_invitation(UUID, BOOLEAN) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.cancel_game_invitation(UUID)              FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.list_game_invitations()                   FROM PUBLIC, anon;

GRANT EXECUTE ON FUNCTION public.find_player_by_code(TEXT)                 TO authenticated;
GRANT EXECUTE ON FUNCTION public.send_friend_request(UUID)                 TO authenticated;
GRANT EXECUTE ON FUNCTION public.respond_to_friend_request(UUID, BOOLEAN)  TO authenticated;
GRANT EXECUTE ON FUNCTION public.list_friends()                            TO authenticated;
GRANT EXECUTE ON FUNCTION public.list_friend_requests(TEXT)                TO authenticated;
GRANT EXECUTE ON FUNCTION public.send_game_invitation(UUID, TEXT, INT)     TO authenticated;
GRANT EXECUTE ON FUNCTION public.respond_to_game_invitation(UUID, BOOLEAN) TO authenticated;
GRANT EXECUTE ON FUNCTION public.cancel_game_invitation(UUID)              TO authenticated;
GRANT EXECUTE ON FUNCTION public.list_game_invitations()                   TO authenticated;

-- -------------------------------------------------------------------------------------
-- 17. Self-check: fail loudly (and roll the migration back) if any part did not land
-- -------------------------------------------------------------------------------------
-- to_regprocedure resolves a signature and ignores parameter NAMES, which
-- pg_get_function_identity_arguments would have included.
DO $$
DECLARE
    v_missing TEXT;
    v_count   INT;
BEGIN
    SELECT string_agg(x.fn, ', ') INTO v_missing
    FROM (VALUES
        ('invitation_expiry_seconds()'),
        ('find_player_by_code(text)'),
        ('send_friend_request(uuid)'),
        ('respond_to_friend_request(uuid,boolean)'),
        ('list_friends()'),
        ('list_friend_requests(text)'),
        ('send_game_invitation(uuid,text,integer)'),
        ('respond_to_game_invitation(uuid,boolean)'),
        ('cancel_game_invitation(uuid)'),
        ('list_game_invitations()')
    ) AS x(fn)
    WHERE to_regprocedure('public.' || x.fn) IS NULL;

    IF v_missing IS NOT NULL THEN
        RAISE EXCEPTION 'Migration 010 incomplete. Missing functions: %', v_missing;
    END IF;

    SELECT count(*) INTO v_count
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relname = 'game_invitations' AND c.relrowsecurity;
    IF v_count <> 1 THEN
        RAISE EXCEPTION 'game_invitations must have row level security enabled';
    END IF;

    SELECT count(*) INTO v_count
    FROM pg_publication_tables
    WHERE pubname = 'supabase_realtime'
      AND tablename IN ('friend_requests', 'friends', 'game_invitations');
    IF v_count <> 3 THEN
        RAISE EXCEPTION 'The social tables must all be in supabase_realtime (found %)', v_count;
    END IF;

    SELECT count(*) INTO v_count
    FROM information_schema.columns
    WHERE table_schema = 'public' AND table_name = 'game_invitations'
      AND column_name IN ('sender_id', 'receiver_id', 'game_mode', 'balloon_speed', 'status',
                          'room_id', 'match_id', 'expires_at', 'responded_at');
    IF v_count <> 9 THEN
        RAISE EXCEPTION 'game_invitations is missing columns (found % of 9)', v_count;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_indexes
        WHERE schemaname = 'public' AND indexname = 'uq_one_pending_invitation_per_pair'
    ) THEN
        RAISE EXCEPTION 'uq_one_pending_invitation_per_pair was not created';
    END IF;

    -- The unique constraints the functions rely on for ON CONFLICT and for pair locking.
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'friends_user_id_friend_id_key'
    ) OR NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'friend_requests_sender_id_receiver_id_key'
    ) THEN
        RAISE EXCEPTION 'The friends/friend_requests unique constraints the functions rely on are missing';
    END IF;

    -- `authenticated` may READ the social tables but must never write them directly, and
    -- `public.users` must stay unreadable because it holds email addresses.
    IF NOT has_table_privilege('authenticated', 'public.friends', 'SELECT')
       OR NOT has_table_privilege('authenticated', 'public.friend_requests', 'SELECT')
       OR NOT has_table_privilege('authenticated', 'public.game_invitations', 'SELECT') THEN
        RAISE EXCEPTION 'authenticated is missing SELECT on a social table';
    END IF;
    IF has_table_privilege('authenticated', 'public.friends', 'INSERT')
       OR has_table_privilege('authenticated', 'public.friend_requests', 'INSERT')
       OR has_table_privilege('authenticated', 'public.game_invitations', 'INSERT') THEN
        RAISE EXCEPTION 'Clients must not write the social tables directly; writes go through the functions';
    END IF;
    IF has_table_privilege('authenticated', 'public.users', 'SELECT') THEN
        RAISE EXCEPTION 'public.users must not become readable: it holds email addresses';
    END IF;
    IF has_table_privilege('anon', 'public.game_invitations', 'SELECT') THEN
        RAISE EXCEPTION 'anon must not be able to read invitations';
    END IF;
    IF NOT has_function_privilege('authenticated', 'public.find_player_by_code(text)', 'EXECUTE')
       OR has_function_privilege('anon', 'public.find_player_by_code(text)', 'EXECUTE') THEN
        RAISE EXCEPTION 'find_player_by_code must be executable by authenticated only';
    END IF;
END $$;
