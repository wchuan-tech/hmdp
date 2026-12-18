#!/usr/bin/env python3
"""Replay a JSONL AI evaluation set against a running Xiangli API and write a scored report."""

import argparse
import datetime as dt
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request


def load_cases(path):
    cases = []
    for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        try:
            case = json.loads(line)
            if not case.get("id") or not isinstance(case.get("messages"), list):
                raise ValueError("requires id and messages")
            cases.append(case)
        except (json.JSONDecodeError, ValueError) as exc:
            raise ValueError(f"{path}:{line_no}: {exc}") from exc
    return cases


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8081")
    parser.add_argument("--cases", type=pathlib.Path,
                        default=pathlib.Path(__file__).resolve().parents[1] / "docs" / "ai-evaluation-cases.jsonl")
    parser.add_argument("--output", type=pathlib.Path, default=None)
    parser.add_argument("--timeout", type=float, default=45)
    parser.add_argument("--pause", type=float, default=0.2, help="seconds between model calls")
    args = parser.parse_args()
    cases = load_cases(args.cases)
    results = []
    for case in cases:
        payload = {key: case[key] for key in ("messages", "shopId") if key in case}
        request = urllib.request.Request(
            args.base_url.rstrip("/") + "/ai/chat",
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json"}, method="POST")
        started = time.monotonic()
        try:
            with urllib.request.urlopen(request, timeout=args.timeout) as response:
                body = json.loads(response.read().decode("utf-8"))
            data = body.get("data", body)
            answer = str(data.get("reply", ""))
            expected = case.get("expect", {})
            contains = expected.get("contains", [])
            contains_any = expected.get("containsAny", [])
            passed = data.get("fallback") is not True and all(token in answer for token in contains) and (
                not contains_any or any(token in answer for token in contains_any))
            results.append({"id": case["id"], "passed": passed, "fallback": data.get("fallback"),
                            "latencyMs": round((time.monotonic() - started) * 1000), "reply": answer})
        except (urllib.error.URLError, TimeoutError, ValueError, KeyError) as exc:
            results.append({"id": case["id"], "passed": False,
                            "latencyMs": round((time.monotonic() - started) * 1000), "error": str(exc)})
        time.sleep(max(0, args.pause))

    passed = sum(result["passed"] for result in results)
    report = {"timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
              "baseUrl": args.base_url, "caseFile": str(args.cases),
              "total": len(results), "passed": passed,
              "passRate": passed / len(results) if results else 0, "results": results}
    output = args.output or pathlib.Path("ai-eval-report-" + dt.datetime.now().strftime("%Y%m%d-%H%M%S") + ".json")
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"AI evaluation: {passed}/{len(results)} passed ({report['passRate']:.0%})")
    print(f"Report: {output.resolve()}")
    return 0 if passed == len(results) and results else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError) as error:
        print(f"Evaluation failed: {error}", file=sys.stderr)
        sys.exit(2)
