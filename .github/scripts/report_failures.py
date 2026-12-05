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

MAX_ITEMS = 40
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
        if suite and (suite.group(4) != "0" or suite.group(5) != "0"):
            found.append(
                f"{suite.group(1)}: tests={suite.group(2)} failures={suite.group(4)} errors={suite.group(5)}"
            )
        # Raw <failure>/<error> elements (opening tag + first part of the stack) for exact diagnosis.
        for m in re.finditer(r'<(failure|error)\b[^>]*?(?:/>|>.*?</\1>)', content, re.S):
            names = re.findall(r'<testcase name="([^"]+)"', content[: m.start()])
            case = names[-1] if names else "?"
            raw = re.sub(r"\s+", " ", m.group(0))[:900]
            found.append(f"{case}: {raw}")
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
