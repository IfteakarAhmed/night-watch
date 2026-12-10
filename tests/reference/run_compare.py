#!/usr/bin/env python3
"""Replay generated nights (English rule texts) against the running service and diff with the reference.

Usage: python3 tests/reference/run_compare.py [--url http://localhost:8080] [--dir tests/reference/nights]
                                              [--jobs 8] [--out tests/reference/last_run.json]
Nights run concurrently (each is its own session); events inside a night are sent strictly in seq order.
Checks counted: status, decision, reason_codes, matched_rules, actions, balance_after (money events), and every
defined facts value the reference expects (names outside the keyword table are not graded).
"""
import argparse
import glob
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ref_engine import compare, MONEY_IN, MONEY_OUT, is_defined  # noqa: E402


def post(url, ev):
    data = json.dumps(ev, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url + "/decide", data=data, headers={"Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            st, body = r.status, r.read().decode("utf-8")
    except urllib.error.HTTPError as e:
        st, body = e.code, e.read().decode("utf-8")
    except Exception as e:  # timeout etc.
        return -1, {"error": repr(e)}, time.time() - t0
    try:
        return st, json.loads(body), time.time() - t0
    except ValueError:
        return st, body, time.time() - t0


def n_checks(ev, want):
    n = 1  # status
    n += sum(1 for k in ("decision", "reason_codes", "matched_rules", "actions") if k in want)
    if ev["type"] in MONEY_IN | MONEY_OUT:
        n += 1
    n += sum(1 for f in (want.get("facts") or {}) if is_defined(f))
    return n


def run_night(url, path, suffix):
    night = json.load(open(path, encoding="utf-8"))
    out = {"night": night["night"], "rule_keys": night["rule_keys"], "checks": 0, "bad": 0, "diffs": [],
           "max_latency": 0.0}
    for d in night["deliveries"]:
        ev = dict(d["event"])
        ev["session_id"] = ev["session_id"] + suffix
        st, got, lat = post(url, ev)
        out["max_latency"] = max(out["max_latency"], lat)
        diffs = compare(ev, d["status"], d["body"], st, got)
        out["checks"] += n_checks(ev, d["body"])
        out["bad"] += len(diffs)
        if diffs:
            out["diffs"].append({"seq": ev["seq"], "type": ev["type"], "diffs": diffs, "want": d["body"], "got": got})
    return out


def main():
    ap = argparse.ArgumentParser()
    here = os.path.dirname(os.path.abspath(__file__))
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--dir", default=os.path.join(here, "nights"))
    ap.add_argument("--jobs", type=int, default=8)
    ap.add_argument("--out", default=os.path.join(here, "last_run.json"))
    a = ap.parse_args()
    suffix = "-" + uuid.uuid4().hex[:6]
    paths = sorted(glob.glob(os.path.join(a.dir, "night_*.json")))
    with ThreadPoolExecutor(a.jobs) as ex:
        results = list(ex.map(lambda p: run_night(a.url, p, suffix), paths))
    checks = sum(r["checks"] for r in results)
    bad = sum(r["bad"] for r in results)
    by_field = {}
    for r in results:
        for d in r["diffs"]:
            for f, _, _ in d["diffs"]:
                key = f if not f.startswith("facts.") else f
                by_field[key] = by_field.get(key, 0) + 1
    print(f"nights {len(results)}  checks {checks}  disagreeing {bad}  agree {100.0 * (checks - bad) / max(1, checks):.2f}%")
    print("max latency %.2fs" % max(r["max_latency"] for r in results))
    for k, v in sorted(by_field.items(), key=lambda kv: -kv[1]):
        print(f"  {v:4d}  {k}")
    json.dump(results, open(a.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
