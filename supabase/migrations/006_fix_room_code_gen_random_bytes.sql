-- TABLE MASTER 25: Migration 006 - Fix room-code generation (gen_random_bytes not resolvable)
-- Non-breaking corrective migration. No table, index, policy, grant or trigger is changed.
-- Function signatures, SECURITY DEFINER, return types, room-code format (6 uppercase hex
-- characters from 4 cryptographically random bytes) and all game logic are preserved exactly.
--
-- SYMPTOM
--   Friends Challenge -> "Create & Share Room" fails with:
--     ERROR: function gen_random_bytes(integer) does not exist
--   The same error affects Quick Match whenever it has to create a new room.
--
-- ROOT CAUSE (verified against the live project rezwxgyjnpwvcpredsfj)
--   1. pgcrypto IS installed, but in the "extensions" schema:
--        pg_extension -> pgcrypto@extensions v1.3
--        pg_proc      -> extensions.gen_random_bytes(integer)   (the only one that exists)
--   2. The two room functions are SECURITY DEFINER and pin their own search_path:
--        public.create_private_room        proconfig = {search_path=public}
--        public.join_or_create_quick_match proconfig = {search_path=public}
--      A function's own SET search_path REPLACES the session value at runtime, so the
--      unqualified call gen_random_bytes(4) resolves against "public" only. "extensions"
--      is never searched and the call fails.
--   3. The bug is invisible in the SQL Editor because the session search_path there is
--      "$user", public, extensions - which does resolve the unqualified name.
--   4. A project-wide scan of every public function against every function that lives only
--      in "extensions" (excluding names also present in pg_catalog, e.g. gen_random_uuid,
--      which always resolves) found exactly these two functions and no others.
--
-- FIX
--   * Ensure pgcrypto exists in the schema Supabase uses for extensions.
--   * Call it schema-qualified: extensions.gen_random_bytes(4). This no longer depends on
--     any search_path at all.
--   * Also widen the pinned path to "public, extensions, pg_temp". Listing pg_temp LAST is
--     the recommended SECURITY DEFINER hardening: when it is absent PostgreSQL searches the
--     caller's temporary schema FIRST, which would let a session shadow an object.
--   * Retry a few times on the room_code UNIQUE index instead of surfacing a duplicate-key
--     error to a player. Randomness is unchanged - still pgcrypto's CSPRNG, never random()
--     and never a sequence or timestamp.

-- 1. pgcrypto must exist in the extensions schema (idempotent; already true on this project)
CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA extensions;

-- 2. Fail loudly rather than ship a function that cannot resolve its randomness source
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'extensions'
          AND p.proname = 'gen_random_bytes'
          AND pg_get_function_arguments(p.oid) = 'integer'
    ) THEN
        RAISE EXCEPTION
            'pgcrypto''s gen_random_bytes(integer) is not available in the "extensions" schema. '
            'Run: CREATE EXTENSION pgcrypto WITH SCHEMA extensions;';
    END IF;

    -- prove the qualified call resolves and returns 4 bytes
    IF octet_length(extensions.gen_random_bytes(4)) <> 4 THEN
        RAISE EXCEPTION 'extensions.gen_random_bytes(4) did not return 4 bytes';
    END IF;
END
$$;

-- 3. Private rooms (Friends Challenge -> "Create & Share Room")
CREATE OR REPLACE FUNCTION public.create_private_room(p_mode TEXT DEFAULT 'FRIEND_1V1')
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

    -- Secure room code: 4 cryptographically random bytes, hex-encoded, upper-cased, first 6
    -- characters - the same format and length as before, from the same CSPRNG. The call is
    -- schema-qualified so it resolves no matter which search_path is in effect. A collision
    -- with the room_code UNIQUE index is retried with fresh randomness instead of failing.
    FOR v_attempt IN 1..5 LOOP
        BEGIN
            v_code := UPPER(SUBSTRING(ENCODE(extensions.gen_random_bytes(4), 'hex'), 1, 6));
            INSERT INTO public.multiplayer_rooms (room_code, host_id, mode, max_players, status)
            VALUES (v_code, v_user, p_mode, v_max_players, 'WAITING')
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

    RETURN jsonb_build_object(
        'room_id', v_room.id,
        'room_code', v_room.room_code,
        'match_id', NULL,
        'status', 'WAITING'
    );
END;
$$;

-- 4. Quick Match (same latent failure whenever matchmaking has to open a new room)
CREATE OR REPLACE FUNCTION public.join_or_create_quick_match(p_mode TEXT DEFAULT 'QUICK_1V1', p_skill_tier INT DEFAULT 1)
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
    v_code TEXT;
    v_max_players INT;
    v_attempt INT;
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
        -- Same secure, unique code generation as create_private_room (schema-qualified).
        FOR v_attempt IN 1..5 LOOP
            BEGIN
                v_code := UPPER(SUBSTRING(ENCODE(extensions.gen_random_bytes(4), 'hex'), 1, 6));
                INSERT INTO public.multiplayer_rooms (room_code, host_id, mode, max_players, skill_tier, status)
                VALUES (v_code, v_user, p_mode, v_max_players, p_skill_tier, 'WAITING')
                RETURNING * INTO v_room;
                EXIT;
            EXCEPTION
                WHEN unique_violation THEN
                    IF v_attempt = 5 THEN
                        RAISE EXCEPTION 'Could not allocate a unique room code. Please try again.';
                    END IF;
            END;
        END LOOP;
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

-- 5. Verify the fix, and that this class of bug is gone project-wide.
--    Every assertion below aborts the migration instead of leaving a broken function live.
DO $$
DECLARE
    v_misconfigured TEXT;
    v_unqualified   TEXT;
    v_not_callable  TEXT;
    v_latent        TEXT;
    v_distinct      INT;
BEGIN
    -- 5a. both functions must pin a search_path that includes extensions
    SELECT string_agg(p.proname, ', ' ORDER BY p.proname) INTO v_misconfigured
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname IN ('create_private_room', 'join_or_create_quick_match')
      AND (p.proconfig IS NULL OR NOT EXISTS (
              SELECT 1 FROM unnest(p.proconfig) AS cfg
              WHERE cfg LIKE 'search_path=%extensions%'
          ));
    IF v_misconfigured IS NOT NULL THEN
        RAISE EXCEPTION 'search_path was not widened for: %', v_misconfigured;
    END IF;

    -- 5b. both must use the qualified call and contain no unqualified one
    SELECT string_agg(p.proname, ', ' ORDER BY p.proname) INTO v_unqualified
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname IN ('create_private_room', 'join_or_create_quick_match')
      AND (pg_get_functiondef(p.oid) NOT LIKE '%extensions.gen\_random\_bytes%' ESCAPE '\'
           OR pg_get_functiondef(p.oid) ~ '(^|[^.[:alnum:]_])gen_random_bytes[[:space:]]*\(');
    IF v_unqualified IS NOT NULL THEN
        RAISE EXCEPTION 'still calling the randomness source unqualified: %', v_unqualified;
    END IF;

    -- 5c. the app must still be able to call the room RPCs
    SELECT string_agg(p.proname, ', ' ORDER BY p.proname) INTO v_not_callable
    FROM pg_proc p
    JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
      AND p.proname IN ('create_private_room', 'join_or_create_quick_match', 'join_room_by_code')
      AND NOT has_function_privilege('authenticated', p.oid, 'EXECUTE');
    IF v_not_callable IS NOT NULL THEN
        RAISE EXCEPTION 'the authenticated role can no longer execute: %', v_not_callable;
    END IF;

    -- 5d. project-wide sweep: no public function may reference a function that exists ONLY
    --     in "extensions" while pinning a search_path that excludes that schema. Names that
    --     also exist in pg_catalog (gen_random_uuid, ...) are excluded because they always
    --     resolve implicitly.
    WITH ext_funcs AS (
        SELECT DISTINCT p.proname
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'extensions'
          AND NOT EXISTS (
              SELECT 1 FROM pg_proc c
              JOIN pg_namespace cn ON cn.oid = c.pronamespace
              WHERE cn.nspname = 'pg_catalog' AND c.proname = p.proname
          )
    ), public_funcs AS (
        SELECT p.proname,
               pg_get_function_arguments(p.oid) AS args,
               COALESCE(array_to_string(p.proconfig, ';'), '') AS cfg,
               pg_get_functiondef(p.oid) AS def
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        WHERE n.nspname = 'public' AND p.prokind = 'f'
    )
    SELECT string_agg(DISTINCT pf.proname || '(' || pf.args || ') -> ' || ef.proname, ', ') INTO v_latent
    FROM public_funcs pf
    CROSS JOIN ext_funcs ef
    WHERE pf.cfg LIKE '%search_path=%'
      AND pf.cfg NOT LIKE '%extensions%'
      AND pf.def ~ ('(^|[^.[:alnum:]_])' || ef.proname || '[[:space:]]*\(');
    IF v_latent IS NOT NULL THEN
        RAISE EXCEPTION 'unresolved extension call remains: %', v_latent;
    END IF;

    -- 5e. the randomness source must actually be random, not a predictable fallback
    SELECT count(DISTINCT value) INTO v_distinct
    FROM (SELECT ENCODE(extensions.gen_random_bytes(4), 'hex') AS value FROM generate_series(1, 200)) AS samples;
    IF v_distinct < 200 THEN
        RAISE EXCEPTION 'randomness source returned only % distinct values out of 200', v_distinct;
    END IF;
END
$$;
