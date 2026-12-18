#!/usr/bin/env python3
"""Bounded HTTP smoke/load test for a running Xiangli instance.

The script records latency/status only and intentionally omits response bodies,
which may contain user data. AI request counts are bounded by --ai-requests.
"""

import argparse
import concurrent.futures
import datetime as dt
import json
import pathlib
import statistics
import time
import urllib.error
import urllib.request


def percentile(values, fraction):
    if not values:
        return None
    ordered = sorted(values)
    return round(ordered[min(len(ordered) - 1, int((len(ordered) - 1) * fraction))], 2)


def request(url, payload, timeout):
    started = time.perf_counter()
    try:
        body = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {} if body is None else {"Content-Type": "application/json"}
        req = urllib.request.Request(url, data=body, headers=headers, method="GET" if body is None else "POST")
        with urllib.request.urlopen(req, timeout=timeout) as response:
            response.read()
            status = response.status
    except urllib.error.HTTPError as exc:
        status = exc.code
        exc.read()
    except Exception as exc:  # Keep only error class, never URLs or body text.
        status = "error:" + type(exc).__name__
    return status, (time.perf_counter() - started) * 1000


def run_stage(name, url, payload, count, concurrency, timeout):
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        outcomes = list(pool.map(lambda _: request(url, payload, timeout), range(count)))
    elapsed = time.perf_counter() - started
    latencies = [latency for _, latency in outcomes]
    counts = {}
    for status, _ in outcomes:
        key = str(status)
        counts[key] = counts.get(key, 0) + 1
    return {
        "stage": name, "requests": count, "concurrency": concurrency,
        "durationSeconds": round(elapsed, 3),
        "requestsPerSecond": round(count / elapsed, 2) if elapsed else None,
        "statusCounts": counts,
        "latencyMs": {"min": round(min(latencies), 2), "mean": round(statistics.mean(latencies), 2),
                      "p50": percentile(latencies, .50), "p95": percentile(latencies, .95),
                      "p99": percentile(latencies, .99), "max": round(max(latencies), 2)},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8082")
    parser.add_argument("--output", type=pathlib.Path,
                        default=pathlib.Path("docs/reports/http-load-test-report.json"))
    parser.add_argument("--timeout", type=float, default=45)
    parser.add_argument("--ai-requests", type=int, default=9,
                        help="maximum real AI calls, divided over concurrency 1/3/5")
    args = parser.parse_args()
    if args.ai_requests < 0 or args.ai_requests > 30:
        parser.error("--ai-requests must be between 0 and 30")

    root = args.base_url.rstrip("/")
    results = []
    for concurrency, count in ((1, 20), (5, 50), (10, 50)):
        results.append(run_stage("health-c%d" % concurrency, root + "/actuator/health",
                                 None, count, concurrency, args.timeout))

    ai_payload = {"messages": [{"role": "user", "content":
                                "压力测试请求，请简短回复：桂林适合周末散步吗？"}]}
    remaining = args.ai_requests
    for concurrency in (1, 3, 5):
        count = min(concurrency, remaining)
        if count <= 0:
            continue
        results.append(run_stage("ai-chat-c%d" % concurrency, root + "/ai/chat",
                                 ai_payload, count, concurrency, args.timeout))
        remaining -= count

    report = {
        "timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
        "baseUrl": root, "method": "bounded sequential stages with concurrent workers",
        "aiRequestLimit": args.ai_requests, "results": results,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    failed = any(any(not key.isdigit() or not 200 <= int(key) < 300 for key in row["statusCounts"])
                   for row in results)
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
