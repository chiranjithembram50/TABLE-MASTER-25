#!/usr/bin/env python3
"""Surface Kotlin compile errors and JUnit failures from saved Gradle logs as GitHub
annotations (::error::), so failures are visible through the Checks API without
downloading the raw job logs.

Usage: report_failures.py <gradle-log> [<gradle-log> ...]
"""
import glob
import html
import os
import re
import sys

MAX_ITEMS = 12
MAX_LINE = 500
TEST_RESULTS_GLOB = "app/build/test-results/testDebugUnitTest/*.xml"


def clean(text: str) -> str:
    text = re.sub(r"\x1b\[[0-9;]*m", "", text)  # strip ANSI colours
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def emit(title: str, lines):
    if not lines:
        return
    body = "\n".join(lines)
    # GitHub caps annotation messages; keep the first ~6000 chars.
    body = body[:6000]
    print(f"::error title={title}::{clean(body)}")


def compile_errors(log_files):
    found = []
    for path in log_files:
        if not os.path.exists(path):
            continue
        with open(path, encoding="utf-8", errors="replace") as fh:
            for line in fh:
                if line.startswith("e: ") or " error: " in line[:60] or line.startswith("FAILURE: Build"):
                    found.append(line.rstrip()[:MAX_LINE])
                if len(found) >= MAX_ITEMS:
                    break
    return found


def test_failures():
    found = []
    for path in sorted(glob.glob(TEST_RESULTS_GLOB)):
        try:
            content = open(path, encoding="utf-8", errors="replace").read()
        except OSError:
            continue
        suite = re.search(r'<testsuite name="([^"]+)" tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', content)
        if suite:
            found.append(
                f"{suite.group(1)}: tests={suite.group(2)} failures={suite.group(4)} errors={suite.group(5)}"
            )
        for case in re.finditer(r'<testcase name="([^"]+)" classname="([^"]+)"[^>]*>(.*?)</testcase>', content, re.S):
            body = case.group(3)
            failure = re.search(r'<(failure|error) message="([^"]*)"', body)
            if failure:
                msg = html.unescape(failure.group(2))
                first_trace = ""
                trace = re.search(r"(?:at|Caused by)[^\n]*", html.unescape(body))
                if trace:
                    first_trace = trace.group(0)[:MAX_LINE]
                found.append(f"FAILED {case.group(2)}.{case.group(1)}: {msg[:MAX_LINE]} {first_trace}".strip())
                if len(found) >= MAX_ITEMS:
                    return found
    return found


def main(argv):
    logs = [a for a in argv[1:] if a.endswith(".log")]
    errors = compile_errors(logs)
    if errors:
        emit("Kotlin / Gradle compile errors", errors)
    failures = test_failures()
    if failures:
        emit("Unit test results", failures)
    if not errors and not failures:
        print("No compile errors or test failures found in logs.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
