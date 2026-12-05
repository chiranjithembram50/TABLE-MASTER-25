-- TABLE MASTER 25: Migration 005 - Admin Backend Monitoring, Telemetry & Security Hardening
-- Non-breaking additive migration. Never drops tables or deletes user data.

-- 1. Role-based access control on public.users (defaults to 'player'; promote admins via SQL Editor / service_role only)
ALTER TABLE public.users
    ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'player'
    CHECK (role IN ('player', 'admin'));

-- Ensure users CANNOT escalate their own role via REST UPDATE
REVOKE UPDATE (role) ON public.users FROM authenticated, anon;

-- 2. Telemetry & Peak Simultaneous Connection Tracking
CREATE TABLE IF NOT EXISTS public.backend_telemetry_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id UUID REFERENCES public.users(id) ON DELETE SET NULL,
    event_type TEXT NOT NULL CHECK (event_type IN ('MATCHMAKING_FAIL', 'AUTH_FAIL', 'DB_ERROR', 'RATE_LIMIT', 'REALTIME_FAIL')),
    detail TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_telemetry_type_time
    ON public.backend_telemetry_events (event_type, created_at DESC);

ALTER TABLE public.backend_telemetry_events ENABLE ROW LEVEL SECURITY;

-- Only admins can read telemetry rows directly; inserts happen via rate-limited RPC
CREATE POLICY "Admins read telemetry events" ON public.backend_telemetry_events
    FOR SELECT TO authenticated
    USING (EXISTS (SELECT 1 FROM public.users u WHERE u.id = auth.uid() AND u.role = 'admin'));

CREATE TABLE IF NOT EXISTS public.backend_connection_peaks (
    metric_date DATE PRIMARY KEY DEFAULT CURRENT_DATE,
    peak_active_players INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.backend_connection_peaks ENABLE ROW LEVEL SECURITY;
CREATE POLICY "Admins read connection peaks" ON public.backend_connection_peaks
    FOR SELECT TO authenticated
    USING (EXISTS (SELECT 1 FROM public.users u WHERE u.id = auth.uid() AND u.role = 'admin'));

-- Track daily peak connected players whenever multiplayer_players changes
CREATE OR REPLACE FUNCTION public.update_connection_peak()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_active INT;
BEGIN
    SELECT COUNT(*) INTO v_active
    FROM public.multiplayer_players
    WHERE is_connected = TRUE AND last_heartbeat >= NOW() - INTERVAL '2 minutes';

    INSERT INTO public.backend_connection_peaks (metric_date, peak_active_players, updated_at)
    VALUES (CURRENT_DATE, v_active, NOW())
    ON CONFLICT (metric_date)
    DO UPDATE SET
        peak_active_players = GREATEST(public.backend_connection_peaks.peak_active_players, EXCLUDED.peak_active_players),
        updated_at = NOW();
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_update_connection_peak ON public.multiplayer_players;
CREATE TRIGGER trg_update_connection_peak
AFTER INSERT OR UPDATE OR DELETE ON public.multiplayer_players
FOR EACH STATEMENT EXECUTE FUNCTION public.update_connection_peak();

-- Rate-limited client/server telemetry logger (never exposes other users' data)
CREATE OR REPLACE FUNCTION public.log_telemetry_event(p_event_type TEXT, p_detail TEXT DEFAULT '')
RETURNS VOID
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_user UUID := auth.uid();
BEGIN
    IF v_user IS NOT NULL THEN
        PERFORM public.enforce_rate_limit(v_user, 'telemetry', 30);
    END IF;
    IF p_event_type NOT IN ('MATCHMAKING_FAIL', 'AUTH_FAIL', 'DB_ERROR', 'RATE_LIMIT', 'REALTIME_FAIL') THEN
        RAISE EXCEPTION 'Invalid telemetry event type';
    END IF;
    INSERT INTO public.backend_telemetry_events (user_id, event_type, detail)
    VALUES (v_user, p_event_type, LEFT(COALESCE(p_detail, ''), 240));
END;
$$;

-- Helper: check if caller is an admin
CREATE OR REPLACE FUNCTION public.is_current_user_admin()
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT EXISTS (
        SELECT 1 FROM public.users
        WHERE id = auth.uid() AND role = 'admin'
    );
$$;

-- Admin-only Dashboard Metrics RPC (strictly enforces admin role)
CREATE OR REPLACE FUNCTION public.get_admin_dashboard_metrics(p_days INT DEFAULT 30)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_days INT := GREATEST(1, LEAST(p_days, 90));
    v_total_users BIGINT;
    v_dau BIGINT;
    v_mau BIGINT;
    v_online BIGINT;
    v_active_matches BIGINT;
    v_peak_connections INT;
    v_db_bytes BIGINT;
    v_mm_fails BIGINT;
    v_auth_fails BIGINT;
    v_db_errors BIGINT;
    v_daily_series JSONB;
BEGIN
    IF NOT public.is_current_user_admin() THEN
        RAISE EXCEPTION 'Forbidden: Admin role required to access backend monitoring metrics';
    END IF;

    SELECT COUNT(*) INTO v_total_users FROM public.users;

    SELECT COUNT(DISTINCT q.user_id) INTO v_dau
    FROM public.question_history q
    WHERE q.answered_at >= NOW() - INTERVAL '1 day';

    SELECT COUNT(DISTINCT q.user_id) INTO v_mau
    FROM public.question_history q
    WHERE q.answered_at >= NOW() - INTERVAL '30 days';

    SELECT COUNT(DISTINCT mp.user_id) INTO v_online
    FROM public.multiplayer_players mp
    WHERE mp.is_connected = TRUE AND mp.last_heartbeat >= NOW() - INTERVAL '2 minutes';

    SELECT COUNT(*) INTO v_active_matches
    FROM public.multiplayer_matches
    WHERE status = 'ACTIVE';

    SELECT COALESCE(MAX(peak_active_players), 0) INTO v_peak_connections
    FROM public.backend_connection_peaks
    WHERE metric_date >= CURRENT_DATE - v_days;

    SELECT pg_database_size(current_database()) INTO v_db_bytes;

    SELECT COUNT(*) INTO v_mm_fails
    FROM public.backend_telemetry_events
    WHERE event_type = 'MATCHMAKING_FAIL' AND created_at >= NOW() - make_interval(days => v_days);

    SELECT COUNT(*) INTO v_auth_fails
    FROM public.backend_telemetry_events
    WHERE event_type = 'AUTH_FAIL' AND created_at >= NOW() - make_interval(days => v_days);

    SELECT COUNT(*) INTO v_db_errors
    FROM public.backend_telemetry_events
    WHERE event_type IN ('DB_ERROR', 'RATE_LIMIT') AND created_at >= NOW() - make_interval(days => v_days);

    SELECT COALESCE(jsonb_agg(day_row ORDER BY day_row->>'date'), '[]'::jsonb)
    INTO v_daily_series
    FROM (
        SELECT jsonb_build_object(
            'date', TO_CHAR(d::DATE, 'MM-DD'),
            'dau', (SELECT COUNT(DISTINCT q.user_id) FROM public.question_history q WHERE q.answered_at::DATE = d::DATE),
            'matches', (SELECT COUNT(*) FROM public.multiplayer_matches m WHERE m.started_at::DATE = d::DATE),
            'failures', (SELECT COUNT(*) FROM public.backend_telemetry_events t WHERE t.created_at::DATE = d::DATE)
        ) AS day_row
        FROM generate_series(CURRENT_DATE - LEAST(v_days - 1, 13), CURRENT_DATE, INTERVAL '1 day') AS d
    ) sub;

    RETURN jsonb_build_object(
        'total_registered_users', v_total_users,
        'daily_active_users', v_dau,
        'monthly_active_users', v_mau,
        'currently_online_users', v_online,
        'active_multiplayer_matches', v_active_matches,
        'peak_simultaneous_connections', v_peak_connections,
        'database_storage_bytes', v_db_bytes,
        'failed_matchmaking_requests', v_mm_fails,
        'authentication_failures', v_auth_fails,
        'database_errors', v_db_errors,
        'daily_series', v_daily_series,
        'synced_at', NOW()
    );
END;
$$;

-- Extend cleanup function to also prune old telemetry rows (>30 days)
CREATE OR REPLACE FUNCTION public.cleanup_abandoned_and_old_records()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_rooms_deleted INT;
    v_limits_deleted INT;
    v_telemetry_deleted INT;
BEGIN
    DELETE FROM public.multiplayer_rooms
    WHERE status IN ('FINISHED', 'CANCELLED') AND updated_at < NOW() - INTERVAL '24 hours';
    GET DIAGNOSTICS v_rooms_deleted = ROW_COUNT;

    DELETE FROM public.api_rate_limits
    WHERE window_start < NOW() - INTERVAL '1 hour';
    GET DIAGNOSTICS v_limits_deleted = ROW_COUNT;

    DELETE FROM public.backend_telemetry_events
    WHERE created_at < NOW() - INTERVAL '30 days';
    GET DIAGNOSTICS v_telemetry_deleted = ROW_COUNT;

    RETURN jsonb_build_object(
        'rooms_pruned', v_rooms_deleted,
        'rate_limits_pruned', v_limits_deleted,
        'telemetry_pruned', v_telemetry_deleted
    );
END;
$$;
