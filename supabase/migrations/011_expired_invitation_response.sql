-- =====================================================================================
-- TABLE MASTER 25 — Migration 011
-- An expired challenge must say so, not look like a answered one
-- =====================================================================================
--
-- Found by supabase/tests/friend_system.sql (test T49) after migration 010 was applied.
--
-- THE BUG
--   respond_to_game_invitation() handled every non-PENDING status with one branch that returned
--   the STORED outcome. That is right for ACCEPTED, REJECTED and CANCELLED: those were answered,
--   and returning the same room/match is what makes a duplicate Realtime event or a double tap
--   harmless. But it also swallowed EXPIRED, which was never answered at all. A player who tapped
--   ACCEPT on a stale GAME INVITATION card got a silent, successful-looking response with
--   room_id = null instead of being told the challenge had expired.
--
-- THE FIX
--   EXPIRED is now checked first and raises the same message the accept path already used, so the
--   UI can show "That invitation has expired. Ask your friend to send a new one." No match, no room
--   and no status change can come out of an expired invitation, exactly as before.
--
-- Migration 010 is left untouched on purpose: it is already recorded in this project's migration
-- history, and a fresh database gets the same end state by running 010 then 011.
-- =====================================================================================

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

    -- Expired is checked BEFORE the "already answered" branch: an expired invitation was never
    -- answered, so returning a stored result would look like success with no match behind it.
    IF v_inv_status = 'EXPIRED' OR (v_inv_status = 'PENDING' AND v_inv_expires < NOW()) THEN
        IF v_inv_status = 'PENDING' THEN
            UPDATE public.game_invitations
            SET status = 'EXPIRED', responded_at = NOW()
            WHERE id = v_inv_id;
        END IF;
        RAISE EXCEPTION 'That invitation has expired. Ask your friend to send a new one.';
    END IF;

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

-- Privileges are re-asserted because CREATE OR REPLACE FUNCTION keeps the existing ACL, but being
-- explicit costs nothing and documents the intent.
REVOKE ALL ON FUNCTION public.respond_to_game_invitation(UUID, BOOLEAN) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.respond_to_game_invitation(UUID, BOOLEAN) TO authenticated;

-- Self-check: the expired branch really is in the installed body.
DO $$
BEGIN
    IF position('That invitation has expired' in
                pg_get_functiondef('public.respond_to_game_invitation(uuid,boolean)'::regprocedure)) = 0 THEN
        RAISE EXCEPTION 'Migration 011 did not install the expired-invitation message';
    END IF;
    IF position('v_inv_status = ''EXPIRED''' in
                pg_get_functiondef('public.respond_to_game_invitation(uuid,boolean)'::regprocedure)) = 0 THEN
        RAISE EXCEPTION 'Migration 011 did not install the EXPIRED branch';
    END IF;
    IF NOT has_function_privilege('authenticated',
                                  'public.respond_to_game_invitation(uuid,boolean)', 'EXECUTE')
       OR has_function_privilege('anon',
                                 'public.respond_to_game_invitation(uuid,boolean)', 'EXECUTE') THEN
        RAISE EXCEPTION 'respond_to_game_invitation must be executable by authenticated only';
    END IF;
END $$;
