-- TABLE MASTER 25: Migration 009 - let Supabase Realtime filter DELETEs by room_id
-- ---------------------------------------------------------------------------------
-- WHY THIS MIGRATION EXISTS
--   The Android app subscribes one Realtime channel to multiplayer_rooms, multiplayer_players and
--   multiplayer_matches, each filtered by `room_id=eq.<this room>`.
--
--   PostgreSQL's logical decoding only includes the columns named by a table's REPLICA IDENTITY in
--   the "old" record of an UPDATE or DELETE. The default identity is the PRIMARY KEY, so a DELETE
--   of a multiplayer_players row carries only `id` - NOT `room_id`. A filter on `room_id` therefore
--   cannot match it, and the event is dropped before it ever reaches a phone.
--
--   That matters for exactly the case this feature has to get right: a player leaving a lobby
--   deletes their row (migration 008 keeps the row only once a match exists), and the player still
--   in the room must be told. Without this migration that departure is invisible over Realtime.
--
-- WHAT THIS MIGRATION DOES
--   Sets REPLICA IDENTITY FULL on the three multiplayer tables, so an UPDATE or DELETE old-record
--   carries every column and the room_id filter matches reliably.
--
-- WHAT IT DELIBERATELY DOES NOT DO
--   * No column, index, policy, grant or function is changed.
--   * No other table is touched - only the three that a room channel subscribes to.
--   * Nothing sensitive is added to the write-ahead log. These three tables hold room codes,
--     display names, scores, ids, statuses and timestamps. No email address, no password and no
--     answer key lives in them: correct_answer stays in match_questions, which is NOT in this list
--     and is never subscribed to, because answers must not be readable before they are used.
--   * The cost is a slightly larger WAL record for updates and deletes on three small, short-lived
--     tables. Reads, inserts and every query plan are unaffected.

ALTER TABLE public.multiplayer_rooms   REPLICA IDENTITY FULL;
ALTER TABLE public.multiplayer_players REPLICA IDENTITY FULL;
ALTER TABLE public.multiplayer_matches REPLICA IDENTITY FULL;

-- Prove it landed, and prove the answer table was left alone.
DO $$
DECLARE
    v_bad TEXT;
BEGIN
    SELECT string_agg(c.relname, ', ') INTO v_bad
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
      AND c.relname IN ('multiplayer_rooms', 'multiplayer_players', 'multiplayer_matches')
      AND c.relreplident <> 'f';

    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Migration 009 incomplete. Not REPLICA IDENTITY FULL: %', v_bad;
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = 'match_questions' AND c.relreplident = 'f'
    ) THEN
        RAISE EXCEPTION 'Migration 009 over-reached: match_questions must not be REPLICA IDENTITY FULL';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_publication_tables
        WHERE pubname = 'supabase_realtime' AND tablename = 'multiplayer_rooms'
    ) THEN
        RAISE EXCEPTION 'multiplayer_rooms is missing from the supabase_realtime publication';
    END IF;
END;
$$;
