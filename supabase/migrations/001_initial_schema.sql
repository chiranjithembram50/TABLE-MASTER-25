-- TABLE MASTER 25: Initial PostgreSQL Schema for Supabase
-- Includes all 22 core tables, foreign keys, indexes, and constraints.

CREATE EXTENSION IF NOT EXISTS "pgcrypto";

-- 1. Public users table linked to Supabase auth.users
CREATE TABLE IF NOT EXISTS public.users (
    id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    email TEXT UNIQUE,
    player_code TEXT UNIQUE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 2. User profiles
CREATE TABLE IF NOT EXISTS public.user_profiles (
    user_id UUID PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    display_name TEXT NOT NULL DEFAULT 'Math Explorer',
    avatar_id TEXT NOT NULL DEFAULT 'avatar_astronaut',
    robot_skin_id TEXT NOT NULL DEFAULT 'robot_classic',
    car_skin_id TEXT NOT NULL DEFAULT 'car_bolt',
    theme_id TEXT NOT NULL DEFAULT 'theme_arcade',
    level INT NOT NULL DEFAULT 1 CHECK (level >= 1),
    total_xp INT NOT NULL DEFAULT 0 CHECK (total_xp >= 0),
    coins INT NOT NULL DEFAULT 100 CHECK (coins >= 0),
    diamonds INT NOT NULL DEFAULT 2 CHECK (diamonds >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 3. User statistics
CREATE TABLE IF NOT EXISTS public.user_statistics (
    user_id UUID PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    total_questions INT NOT NULL DEFAULT 0,
    total_correct INT NOT NULL DEFAULT 0,
    current_streak INT NOT NULL DEFAULT 0,
    longest_streak INT NOT NULL DEFAULT 0,
    tables_mastered INT NOT NULL DEFAULT 0 CHECK (tables_mastered BETWEEN 0 AND 25),
    multiplayer_wins INT NOT NULL DEFAULT 0,
    multiplayer_matches_played INT NOT NULL DEFAULT 0,
    average_response_ms BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 4. Multiplication progress (Tables 1..25)
CREATE TABLE IF NOT EXISTS public.multiplication_progress (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    table_number INT NOT NULL CHECK (table_number BETWEEN 1 AND 25),
    basic_passed BOOLEAN NOT NULL DEFAULT FALSE,
    random_passed BOOLEAN NOT NULL DEFAULT FALSE,
    reverse_passed BOOLEAN NOT NULL DEFAULT FALSE,
    timed_passed BOOLEAN NOT NULL DEFAULT FALSE,
    final_exam_accuracy INT NOT NULL DEFAULT 0 CHECK (final_exam_accuracy BETWEEN 0 AND 100),
    mastered BOOLEAN NOT NULL DEFAULT FALSE,
    attempts_count INT NOT NULL DEFAULT 0,
    correct_count INT NOT NULL DEFAULT 0,
    accuracy_percent INT NOT NULL DEFAULT 0 CHECK (accuracy_percent BETWEEN 0 AND 100),
    revision_count INT NOT NULL DEFAULT 0,
    next_review_due TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, table_number)
);

-- 5. Question history
CREATE TABLE IF NOT EXISTS public.question_history (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    table_number INT NOT NULL CHECK (table_number BETWEEN 1 AND 25),
    multiplier INT NOT NULL CHECK (multiplier BETWEEN 1 AND 20),
    user_answer INT,
    correct_answer INT NOT NULL,
    is_correct BOOLEAN NOT NULL,
    response_time_ms BIGINT NOT NULL CHECK (response_time_ms >= 0),
    mode_name TEXT NOT NULL,
    answered_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 6. Daily missions
CREATE TABLE IF NOT EXISTS public.daily_missions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    mission_date DATE NOT NULL,
    target_count INT NOT NULL DEFAULT 20,
    completed_count INT NOT NULL DEFAULT 0,
    is_completed BOOLEAN NOT NULL DEFAULT FALSE,
    is_rest_day BOOLEAN NOT NULL DEFAULT FALSE,
    reward_claimed BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (user_id, mission_date)
);

-- 7. Achievements catalog
CREATE TABLE IF NOT EXISTS public.achievements (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    description TEXT NOT NULL,
    icon_name TEXT NOT NULL,
    reward_xp INT NOT NULL DEFAULT 50,
    reward_coins INT NOT NULL DEFAULT 50,
    reward_diamonds INT NOT NULL DEFAULT 1
);

-- 8. User achievements
CREATE TABLE IF NOT EXISTS public.user_achievements (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    achievement_id TEXT NOT NULL REFERENCES public.achievements(id) ON DELETE CASCADE,
    unlocked_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, achievement_id)
);

-- 9. Rewards & unlockable skins
CREATE TABLE IF NOT EXISTS public.rewards (
    id TEXT PRIMARY KEY,
    category TEXT NOT NULL CHECK (category IN ('AVATAR', 'ROBOT', 'CAR', 'THEME', 'TROPHY')),
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    price_coins INT NOT NULL DEFAULT 0,
    price_diamonds INT NOT NULL DEFAULT 0
);

-- 10. Friends (bidirectional accepted friendships)
CREATE TABLE IF NOT EXISTS public.friends (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    friend_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CHECK (user_id <> friend_id),
    UNIQUE (user_id, friend_id)
);

-- 11. Friend requests
CREATE TABLE IF NOT EXISTS public.friend_requests (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    sender_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    receiver_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CHECK (sender_id <> receiver_id),
    UNIQUE (sender_id, receiver_id)
);

-- 12. Multiplayer rooms
CREATE TABLE IF NOT EXISTS public.multiplayer_rooms (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    room_code TEXT UNIQUE NOT NULL,
    host_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    mode TEXT NOT NULL CHECK (mode IN ('QUICK_1V1', 'FRIEND_1V1', 'GROUP_4', 'GROUP_8', 'GROUP_10', 'RACING', 'TOURNAMENT')),
    max_players INT NOT NULL DEFAULT 2 CHECK (max_players BETWEEN 2 AND 10),
    skill_tier INT NOT NULL DEFAULT 1,
    status TEXT NOT NULL DEFAULT 'WAITING' CHECK (status IN ('WAITING', 'COUNTDOWN', 'ACTIVE', 'FINISHED', 'CANCELLED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL DEFAULT (NOW() + INTERVAL '30 minutes')
);

-- 13. Multiplayer players inside a room
CREATE TABLE IF NOT EXISTS public.multiplayer_players (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    room_id UUID NOT NULL REFERENCES public.multiplayer_rooms(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    display_name TEXT NOT NULL,
    score INT NOT NULL DEFAULT 0,
    correct_count INT NOT NULL DEFAULT 0,
    current_question_index INT NOT NULL DEFAULT 0,
    is_ready BOOLEAN NOT NULL DEFAULT TRUE,
    is_connected BOOLEAN NOT NULL DEFAULT TRUE,
    last_heartbeat TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (room_id, user_id)
);

-- 14. Multiplayer matches
CREATE TABLE IF NOT EXISTS public.multiplayer_matches (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    room_id UUID NOT NULL REFERENCES public.multiplayer_rooms(id) ON DELETE CASCADE,
    total_questions INT NOT NULL DEFAULT 20,
    time_limit_seconds INT NOT NULL DEFAULT 180,
    status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'COMPLETED', 'ABANDONED')),
    started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    ended_at TIMESTAMPTZ
);

-- 15. Match questions (server-generated canonical questions for anti-cheat)
CREATE TABLE IF NOT EXISTS public.match_questions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    match_id UUID NOT NULL REFERENCES public.multiplayer_matches(id) ON DELETE CASCADE,
    question_index INT NOT NULL CHECK (question_index >= 0),
    table_number INT NOT NULL CHECK (table_number BETWEEN 1 AND 25),
    multiplier INT NOT NULL CHECK (multiplier BETWEEN 1 AND 20),
    correct_answer INT NOT NULL,
    options JSONB NOT NULL,
    UNIQUE (match_id, question_index)
);

-- 16. Match answer submissions & final results
CREATE TABLE IF NOT EXISTS public.match_results (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    match_id UUID NOT NULL REFERENCES public.multiplayer_matches(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    question_index INT NOT NULL,
    submitted_answer INT NOT NULL,
    is_correct BOOLEAN NOT NULL,
    response_time_ms BIGINT NOT NULL CHECK (response_time_ms >= 0),
    points_awarded INT NOT NULL DEFAULT 0,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (match_id, user_id, question_index)
);

-- 17. Tournaments
CREATE TABLE IF NOT EXISTS public.tournament (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    title TEXT NOT NULL,
    cadence TEXT NOT NULL CHECK (cadence IN ('DAILY', 'WEEKLY', 'MONTHLY')),
    status TEXT NOT NULL DEFAULT 'UPCOMING' CHECK (status IN ('UPCOMING', 'ACTIVE', 'KNOCKOUT', 'FINALS', 'COMPLETED')),
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL,
    reward_coins INT NOT NULL DEFAULT 500,
    reward_diamonds INT NOT NULL DEFAULT 10
);

-- 18. Tournament players
CREATE TABLE IF NOT EXISTS public.tournament_players (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tournament_id UUID NOT NULL REFERENCES public.tournament(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    score INT NOT NULL DEFAULT 0,
    round_number INT NOT NULL DEFAULT 1,
    eliminated BOOLEAN NOT NULL DEFAULT FALSE,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tournament_id, user_id)
);

-- 19. Leaderboard snapshots / aggregate view table
CREATE TABLE IF NOT EXISTS public.leaderboard (
    user_id UUID PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    display_name TEXT NOT NULL,
    avatar_id TEXT NOT NULL,
    daily_xp INT NOT NULL DEFAULT 0,
    weekly_xp INT NOT NULL DEFAULT 0,
    monthly_xp INT NOT NULL DEFAULT 0,
    all_time_xp INT NOT NULL DEFAULT 0,
    accuracy_percent INT NOT NULL DEFAULT 0,
    highest_streak INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 20. Protected apps (synced preference list)
CREATE TABLE IF NOT EXISTS public.protected_apps (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    package_name TEXT NOT NULL,
    app_name TEXT NOT NULL,
    is_protected BOOLEAN NOT NULL DEFAULT TRUE,
    UNIQUE (user_id, package_name)
);

-- 21. App unlock challenge history
CREATE TABLE IF NOT EXISTS public.unlock_history (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    package_name TEXT NOT NULL,
    app_name TEXT NOT NULL,
    questions_solved INT NOT NULL,
    was_emergency_override BOOLEAN NOT NULL DEFAULT FALSE,
    granted_minutes INT NOT NULL,
    unlocked_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 22. User settings
CREATE TABLE IF NOT EXISTS public.user_settings (
    user_id UUID PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    theme_mode TEXT NOT NULL DEFAULT 'DARK',
    language_code TEXT NOT NULL DEFAULT 'en',
    sound_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    music_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    haptics_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    reminder_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    reminder_hour INT NOT NULL DEFAULT 19,
    reminder_minute INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Performance indexes
CREATE INDEX IF NOT EXISTS idx_q_history_user_time ON public.question_history (user_id, answered_at DESC);
CREATE INDEX IF NOT EXISTS idx_mult_progress_user ON public.multiplication_progress (user_id, table_number);
CREATE INDEX IF NOT EXISTS idx_rooms_waiting ON public.multiplayer_rooms (status, mode, skill_tier);
CREATE INDEX IF NOT EXISTS idx_match_results_match ON public.match_results (match_id, user_id);
CREATE INDEX IF NOT EXISTS idx_leaderboard_all_time ON public.leaderboard (all_time_xp DESC);
CREATE INDEX IF NOT EXISTS idx_leaderboard_weekly ON public.leaderboard (weekly_xp DESC);
