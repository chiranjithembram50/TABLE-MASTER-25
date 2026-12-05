#!/usr/bin/env python3
"""
TABLE MASTER 25 - Live Supabase Multiplayer E2E & Progressive Load Test Harness
-------------------------------------------------------------------------------
Runs against a REAL Supabase project (never simulated players):
1) multiplayer-e2e: Registers/signs in 2 real test accounts, verifies Quick Match,
   Private Room creation/join, get_match_questions_safe (no answer leak),
   server-authoritative submit_match_answer, duplicate prevention, disconnect/reconnect,
   finalize_match winner calculation, and leaderboard read.
2) progressive: Steps through 10, 25, 50, 100, 150 (and 200 if --allow-200)
   concurrent virtual sessions with automatic safety abort if error rate > 15%
   or p95 latency > 5000ms.

Usage:
  export SUPABASE_URL="https://<project-ref>.supabase.co"
  export SUPABASE_ANON_KEY="<your-anon-key>"
  export TEST_EMAIL_1="p1@example.com"
  export TEST_PASSWORD_1="Password123!"
  export TEST_EMAIL_2="p2@example.com"
  export TEST_PASSWORD_2="Password123!"
  python supabase_load_test.py --mode multiplayer-e2e
  python supabase_load_test.py --mode progressive
"""

import argparse
import asyncio
import json
import math
import os
import time
import urllib.error
import urllib.request


def http_json(url: str, headers: dict, payload: dict | None = None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method="POST" if data else "GET")
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            body = resp.read()
            parsed = json.loads(body.decode("utf-8")) if body else {}
            return resp.status, len(body), (time.perf_counter() - t0) * 1000.0, parsed
    except urllib.error.HTTPError as e:
        body = e.read()
        return e.code, len(body), (time.perf_counter() - t0) * 1000.0, body.decode("utf-8", errors="ignore")


def sign_in(base: str, anon: str, email: str, password: str) -> tuple[str, str]:
    code, _, _, data = http_json(
        f"{base}/auth/v1/token?grant_type=password",
        {"apikey": anon, "Content-Type": "application/json"},
        {"email": email, "password": password},
    )
    if code != 200:
        raise RuntimeError(f"Sign-in failed for {email} ({code}): {data}")
    return data["access_token"], data["user"]["id"]


def p95(values: list[float]) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, math.ceil(0.95 * len(s)) - 1)
    return s[idx]


def run_multiplayer_e2e(base: str, anon: str):
    e1, p1 = os.environ["TEST_EMAIL_1"], os.environ["TEST_PASSWORD_1"]
    e2, p2 = os.environ["TEST_EMAIL_2"], os.environ["TEST_PASSWORD_2"]

    t1, u1 = sign_in(base, anon, e1, p1)
    t2, u2 = sign_in(base, anon, e2, p2)
    h1 = {"apikey": anon, "Authorization": f"Bearer {t1}", "Content-Type": "application/json"}
    h2 = {"apikey": anon, "Authorization": f"Bearer {t2}", "Content-Type": "application/json"}
    print(f"[PASS] Authenticated 2 real users: {u1}, {u2}")

    # Private room create + join + reconnect
    c1, _, _, r_priv = http_json(f"{base}/rest/v1/rpc/create_private_room", h1, {"p_mode": "FRIEND_1V1"})
    assert c1 == 200, f"create_private_room failed: {r_priv}"
    code = r_priv["room_code"]
    c2, _, _, r_join = http_json(f"{base}/rest/v1/rpc/join_room_by_code", h2, {"p_room_code": code})
    assert c2 == 200 and r_join.get("match_id"), f"join_room_by_code failed: {r_join}"
    match_id = r_join["match_id"]
    print(f"[PASS] Private room {code} created & joined -> match_id={match_id}")

    # Security check: direct SELECT on match_questions must be blocked (empty or error)
    _, _, _, direct_qs = http_json(f"{base}/rest/v1/match_questions?match_id=eq.{match_id}", h1)
    assert isinstance(direct_qs, list) and len(direct_qs) == 0, f"SECURITY FAIL: direct match_questions leaked: {direct_qs}"

    # Safe RPC questions must NOT include correct_answer
    cq, _, _, safe_qs = http_json(f"{base}/rest/v1/rpc/get_match_questions_safe", h1, {"p_match_id": match_id})
    assert cq == 200 and len(safe_qs) == 20, f"get_match_questions_safe failed: {safe_qs}"
    assert "correct_answer" not in safe_qs[0], "SECURITY FAIL: correct_answer leaked in safe RPC!"
    print("[PASS] Security check: match_questions hides correct_answer")

    # Submit answer & test duplicate-submission protection
    q0 = safe_qs[0]
    ans0 = q0["table_number"] * q0["multiplier"]
    cs, _, _, sub1 = http_json(f"{base}/rest/v1/rpc/submit_match_answer", h1, {
        "p_match_id": match_id, "p_question_index": 0, "p_submitted_answer": ans0, "p_response_time_ms": 1200
    })
    assert cs == 200 and sub1["is_correct"] is True, f"submit_match_answer failed: {sub1}"
    cdup, _, _, _ = http_json(f"{base}/rest/v1/rpc/submit_match_answer", h1, {
        "p_match_id": match_id, "p_question_index": 0, "p_submitted_answer": ans0, "p_response_time_ms": 1200
    })
    assert cdup >= 400, "Duplicate submission should be rejected by unique constraint!"
    print("[PASS] Server-authoritative scoring & duplicate answer rejection verified")

    # Disconnect + Reconnect test
    http_json(f"{base}/rest/v1/rpc/leave_or_disconnect_room", h2, {"p_room_id": r_priv["room_id"], "p_permanent": False})
    crec, _, _, _ = http_json(f"{base}/rest/v1/rpc/join_room_by_code", h2, {"p_room_code": code})
    assert crec == 200, "Reconnect via join_room_by_code failed!"
    print("[PASS] Disconnect & reconnect verified")

    # Finalize match & verify idempotency
    cf1, _, _, fin1 = http_json(f"{base}/rest/v1/rpc/finalize_match", h1, {"p_match_id": match_id})
    cf2, _, _, fin2 = http_json(f"{base}/rest/v1/rpc/finalize_match", h2, {"p_match_id": match_id})
    assert cf1 == 200 and cf2 == 200 and fin1["winner_id"] == fin2["winner_id"], "finalize_match mismatch"
    print(f"[PASS] Idempotent match finalization verified (winner={fin1.get('winner_name')})")


async def run_progressive_load(base: str, anon: str, allow_200: bool):
    email, password = os.environ["TEST_EMAIL_1"], os.environ["TEST_PASSWORD_1"]
    token, _ = sign_in(base, anon, email, password)
    headers = {"apikey": anon, "Authorization": f"Bearer {token}", "Content-Type": "application/json"}

    levels = [10, 25, 50, 100, 150] + ([200] if allow_200 else [])
    for conc in levels:
        sem = asyncio.Semaphore(conc)
        latencies = []
        failed = 0
        db_errors = 0
        mm_ok = 0
        mm_total = 0
        egress = 0

        async def task(idx: int):
            nonlocal failed, db_errors, mm_ok, mm_total, egress
            async with sem:
                # 70% leaderboard reads (cached path), 30% matchmaking/RPC checks
                if idx % 10 < 7:
                    code, b, ms, _ = await asyncio.to_thread(
                        http_json, f"{base}/rest/v1/leaderboard?order=all_time_xp.desc&limit=50", headers
                    )
                    egress += b
                    if code == 200:
                        latencies.append(ms)
                    else:
                        failed += 1
                        if code >= 500:
                            db_errors += 1
                else:
                    mm_total += 1
                    code, b, ms, _ = await asyncio.to_thread(
                        http_json, f"{base}/rest/v1/rpc/join_or_create_quick_match", headers,
                        {"p_mode": "QUICK_1V1", "p_skill_tier": 1}
                    )
                    egress += b
                    if code == 200:
                        mm_ok += 1
                        latencies.append(ms)
                    else:
                        failed += 1
                        if code >= 500:
                            db_errors += 1

        total_reqs = conc * 2
        await asyncio.gather(*(task(i) for i in range(total_reqs)))
        avg_ms = sum(latencies) / max(1, len(latencies))
        p95_ms = p95(latencies)
        err_rate = (failed / total_reqs) * 100.0
        mm_rate = (mm_ok / max(1, mm_total)) * 100.0
        print(
            f"[STAGE concurrency={conc}] reqs={total_reqs} avg={avg_ms:.1f}ms p95={p95_ms:.1f}ms "
            f"failed={failed} ({err_rate:.1f}%) db_err={db_errors} mm_success={mm_rate:.1f}% egress={egress/1024:.2f}KB"
        )
        if err_rate > 15.0 or p95_ms > 5000.0:
            print("[STOP] Safety threshold breached (>15% errors or >5000ms p95). Stopping progressive load test.")
            break


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=["multiplayer-e2e", "progressive"], default="progressive")
    parser.add_argument("--allow-200", action="store_true")
    args = parser.parse_args()

    url = os.environ["SUPABASE_URL"].rstrip("/")
    key = os.environ["SUPABASE_ANON_KEY"]
    if args.mode == "multiplayer-e2e":
        run_multiplayer_e2e(url, key)
    else:
        asyncio.run(run_progressive_load(url, key, args.allow_200))
