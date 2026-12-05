#!/usr/bin/env python3
"""
TABLE MASTER 25 - Live Supabase Free-Plan Load Test Harness
----------------------------------------------------------
Measures actual end-to-end latency, RPC throughput, rate-limit behavior,
and Free-Plan egress against a real Supabase project.

Usage:
  export SUPABASE_URL="https://<project-ref>.supabase.co"
  export SUPABASE_ANON_KEY="<your-anon-key>"
  export TEST_EMAIL="<test-user-email>"
  export TEST_PASSWORD="<test-user-password>"
  python supabase_load_test.py --concurrency 25 --requests 100
"""

import argparse
import asyncio
import json
import os
import statistics
import time
import urllib.request
import urllib.error


def http_json(url: str, headers: dict, payload: dict | None = None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method="POST" if data else "GET")
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            body = resp.read()
            return resp.status, len(body), (time.perf_counter() - t0) * 1000.0, json.loads(body or b"{}")
    except urllib.error.HTTPError as e:
        body = e.read()
        return e.code, len(body), (time.perf_counter() - t0) * 1000.0, body.decode("utf-8", errors="ignore")


async def run_load(args):
    base = os.environ["SUPABASE_URL"].rstrip("/")
    anon = os.environ["SUPABASE_ANON_KEY"]
    email = os.environ["TEST_EMAIL"]
    password = os.environ["TEST_PASSWORD"]

    status, _, _, auth_data = http_json(
        f"{base}/auth/v1/token?grant_type=password",
        {"apikey": anon, "Content-Type": "application/json"},
        {"email": email, "password": password},
    )
    if status != 200:
        raise RuntimeError(f"Auth failed ({status}): {auth_data}")
    token = auth_data["access_token"]
    headers = {
        "apikey": anon,
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json",
    }

    sem = asyncio.Semaphore(args.concurrency)
    latencies = []
    total_bytes = 0
    errors = 0

    async def worker():
        nonlocal total_bytes, errors
        async with sem:
            code, b, ms, _ = await asyncio.to_thread(
                http_json, f"{base}/rest/v1/leaderboard?order=all_time_xp.desc&limit=50", headers
            )
            total_bytes += b
            if code == 200:
                latencies.append(ms)
            else:
                errors += 1

    t_start = time.perf_counter()
    await asyncio.gather(*(worker() for _ in range(args.requests)))
    elapsed = time.perf_counter() - t_start

    print(f"Completed {args.requests} requests (concurrency={args.concurrency}) in {elapsed:.2f}s")
    print(f"Success: {len(latencies)}, Errors: {errors}, Throughput: {args.requests / elapsed:.1f} req/s")
    if latencies:
        print(f"Latency p50={statistics.median(latencies):.1f}ms, max={max(latencies):.1f}ms")
    print(f"Total egress measured: {total_bytes / 1024:.2f} KB ({total_bytes / max(1, args.requests):.1f} B/req)")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--concurrency", type=int, default=20)
    p.add_argument("--requests", type=int, default=100)
    asyncio.run(run_load(p.parse_args()))
