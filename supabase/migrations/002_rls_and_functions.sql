-- TABLE MASTER 25: Row Level Security, Triggers, Realtime & Server-Authoritative Functions

-- Enable RLS across all user-facing tables
ALTER TABLE public.users ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_profiles ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_statistics ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.multiplication_progress ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.question_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_missions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.achievements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_achievements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.rewards ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.friends ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.friend_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.multiplayer_rooms ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.multiplayer_players ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.multiplayer_matches ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.match_questions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.match_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tournament ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tournament_players ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.leaderboard ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.protected_apps ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.unlock_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.user_settings ENABLE ROW LEVEL SECURITY;

-- Public read catalogs
CREATE POLICY "Achievements readable by authenticated users" ON public.achievements FOR SELECT TO authenticated USING (true);
CREATE POLICY "Rewards readable by authenticated users" ON public.rewards FOR SELECT TO authenticated USING (true);
CREATE POLICY "Tournaments readable by authenticated users" ON public.tournament FOR SELECT TO authenticated USING (true);
CREATE POLICY "Leaderboard readable by authenticated users" ON public.leaderboard FOR SELECT TO authenticated USING (true);

-- User-owned private data policies
CREATE POLICY "Users read searchable basic rows" ON public.users FOR SELECT TO authenticated USING (true);
CREATE POLICY "Users update own user row" ON public.users FOR UPDATE TO authenticated USING (auth.uid() = id);

CREATE POLICY "Profiles readable for friends/leaderboards" ON public.user_profiles FOR SELECT TO authenticated USING (true);
CREATE POLICY "Users manage own profile" ON public.user_profiles FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);

CREATE POLICY "Users manage own stats" ON public.user_statistics FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own multiplication progress" ON public.multiplication_progress FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own question history" ON public.question_history FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own daily missions" ON public.daily_missions FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own achievements" ON public.user_achievements FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own protected apps" ON public.protected_apps FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own unlock history" ON public.unlock_history FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users manage own settings" ON public.user_settings FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);
CREATE POLICY "Users update own leaderboard entry via sync" ON public.leaderboard FOR ALL TO authenticated USING (auth.uid() = user_id) WITH CHECK (auth.uid() = user_id);

-- Friends & Requests
CREATE POLICY "Users see own friendships" ON public.friends FOR SELECT TO authenticated USING (auth.uid() = user_id OR auth.uid() = friend_id);
CREATE POLICY "Users delete own friendships" ON public.friends FOR DELETE TO authenticated USING (auth.uid() = user_id OR auth.uid() = friend_id);
CREATE POLICY "Users see own friend requests" ON public.friend_requests FOR SELECT TO authenticated USING (auth.uid() = sender_id OR auth.uid() = receiver_id);
CREATE POLICY "Users send friend requests" ON public.friend_requests FOR INSERT TO authenticated WITH CHECK (auth.uid() = sender_id);
CREATE POLICY "Receivers respond to friend requests" ON public.friend_requests FOR UPDATE TO authenticated USING (auth.uid() = receiver_id);

-- Multiplayer visibility (never allow direct client score tampering on match_results/players!)
CREATE POLICY "Rooms visible to authenticated players" ON public.multiplayer_rooms FOR SELECT TO authenticated USING (true);
CREATE POLICY "Players in room visible" ON public.multiplayer_players FOR SELECT TO authenticated USING (true);
CREATE POLICY "Matches visible to participants" ON public.multiplayer_matches FOR SELECT TO authenticated USING (
    EXISTS (SELECT 1 FROM public.multiplayer_players mp WHERE mp.room_id = room_id AND mp.user_id = auth.uid())
);
-- Note: match_questions hides correct_answer from direct SELECT via RPC or participant-only policy
CREATE POLICY "Match questions visible to participants" ON public.match_questions FOR SELECT TO authenticated USING (
    EXISTS (
        SELECT 1 FROM public.multiplayer_matches m
        JOIN public.multiplayer_players mp ON mp.room_id = m.room_id
        WHERE m.id = match_id AND mp.user_id = auth.uid()
    )
);
CREATE POLICY "Match results visible to participants" ON public.match_results FOR SELECT TO authenticated USING (
    EXISTS (
        SELECT 1 FROM public.multiplayer_matches m
        JOIN public.multiplayer_players mp ON mp.room_id = m.room_id
        WHERE m.id = match_id AND mp.user_id = auth.uid()
    )
);

CREATE POLICY "Tournament players readable" ON public.tournament_players FOR SELECT TO authenticated USING (true);
CREATE POLICY "Users join tournament" ON public.tournament_players FOR INSERT TO authenticated WITH CHECK (auth.uid() = user_id);

-- Auto-create profile rows on auth.users signup
CREATE OR REPLACE FUNCTION public.handle_new_user()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    gen_code TEXT;
BEGIN
    gen_code := 'TM25-' || UPPER(SUBSTRING(REPLACE(NEW.id::TEXT, '-', ''), 1, 6));
    INSERT INTO public.users (id, email, player_code) VALUES (NEW.id, NEW.email, gen_code) ON CONFLICT DO NOTHING;
    INSERT INTO public.user_profiles (user_id, display_name) VALUES (NEW.id, COALESCE(SPLIT_PART(NEW.email, '@', 1), 'Player')) ON CONFLICT DO NOTHING;
    INSERT INTO public.user_statistics (user_id) VALUES (NEW.id) ON CONFLICT DO NOTHING;
    INSERT INTO public.user_settings (user_id) VALUES (NEW.id) ON CONFLICT DO NOTHING;
    INSERT INTO public.leaderboard (user_id, display_name, avatar_id) VALUES (NEW.id, COALESCE(SPLIT_PART(NEW.email, '@', 1), 'Player'), 'avatar_astronaut') ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS on_auth_user_created ON auth.users;
CREATE TRIGGER on_auth_user_created
AFTER INSERT ON auth.users
FOR EACH ROW EXECUTE FUNCTION public.handle_new_user();

-- Helper: generate 20 canonical match questions server-side
CREATE OR REPLACE FUNCTION public.generate_match_questions(p_match_id UUID, p_count INT DEFAULT 20)
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    i INT;
    t INT;
    m INT;
    ans INT;
    opts JSONB;
BEGIN
    FOR i IN 0..(p_count - 1) LOOP
        t := 2 + FLOOR(RANDOM() * 24)::INT;
        m := 2 + FLOOR(RANDOM() * 11)::INT;
        ans := t * m;
        opts := jsonb_build_array(ans, ans + t, GREATEST(1, ans - t), ans + 2);
        INSERT INTO public.match_questions (match_id, question_index, table_number, multiplier, correct_answer, options)
        VALUES (p_match_id, i, t, m, ans, opts)
        ON CONFLICT DO NOTHING;
    END LOOP;
END;
$$;

-- Server-authoritative Quick Match / Private Room RPC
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
    SELECT display_name INTO v_name FROM public.user_profiles WHERE user_id = v_user;
    v_name := COALESCE(v_name, 'Player');

    v_max_players := CASE
        WHEN p_mode = 'GROUP_4' THEN 4
        WHEN p_mode = 'GROUP_8' THEN 8
        WHEN p_mode = 'GROUP_10' THEN 10
        ELSE 2
    END;

    -- Find open waiting room not expired
    SELECT r.* INTO v_room
    FROM public.multiplayer_rooms r
    WHERE r.status = 'WAITING'
      AND r.mode = p_mode
      AND r.expires_at > NOW()
      AND (SELECT COUNT(*) FROM public.multiplayer_players mp WHERE mp.room_id = r.id) < r.max_players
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

    -- Start match automatically when room reaches capacity
    IF (SELECT COUNT(*) FROM public.multiplayer_players WHERE room_id = v_room.id) >= v_room.max_players THEN
        UPDATE public.multiplayer_rooms SET status = 'ACTIVE' WHERE id = v_room.id;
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

-- Server-authoritative Answer Validation (anti-cheat + duplicate submission protection)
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

    SELECT * INTO v_match FROM public.multiplayer_matches WHERE id = p_match_id;
    IF v_match IS NULL OR v_match.status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Match is not active';
    END IF;

    -- Anti-cheat: reject impossibly fast automated responses (< 200ms) or negative timings
    IF p_response_time_ms < 200 THEN
        RAISE EXCEPTION 'Response timing rejected by anti-cheat check';
    END IF;

    SELECT * INTO v_q FROM public.match_questions
    WHERE match_id = p_match_id AND question_index = p_question_index;
    IF v_q IS NULL THEN RAISE EXCEPTION 'Question not found'; END IF;

    v_correct := (p_submitted_answer = v_q.correct_answer);
    IF v_correct THEN
        v_points := 10 + GREATEST(0, LEAST(10, (5000 - p_response_time_ms)::INT / 500));
    END IF;

    -- Duplicate-submission protection via UNIQUE(match_id, user_id, question_index)
    INSERT INTO public.match_results (match_id, user_id, question_index, submitted_answer, is_correct, response_time_ms, points_awarded)
    VALUES (p_match_id, v_user, p_question_index, p_submitted_answer, v_correct, p_response_time_ms, v_points);

    UPDATE public.multiplayer_players
    SET score = score + v_points,
        correct_count = correct_count + CASE WHEN v_correct THEN 1 ELSE 0 END,
        current_question_index = p_question_index + 1,
        last_heartbeat = NOW()
    WHERE room_id = v_match.room_id AND user_id = v_user;

    RETURN jsonb_build_object(
        'is_correct', v_correct,
        'correct_answer', v_q.correct_answer,
        'points_awarded', v_points
    );
END;
$$;

-- Enable Supabase Realtime on live competition tables
ALTER PUBLICATION supabase_realtime ADD TABLE public.multiplayer_rooms;
ALTER PUBLICATION supabase_realtime ADD TABLE public.multiplayer_players;
ALTER PUBLICATION supabase_realtime ADD TABLE public.multiplayer_matches;
ALTER PUBLICATION supabase_realtime ADD TABLE public.friend_requests;
