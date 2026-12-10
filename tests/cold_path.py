#!/usr/bin/env python3
"""Cold path: time from SESSION_START (brand-new, never-cached rule texts) to the first money-event answer.

Usage: python3 tests/cold_path.py [--url http://localhost:8080] [--runs 3]
The rule texts carry a random threshold, so the compile cache cannot have them. Stdlib only.
"""
import argparse
import json
import random
import time
import urllib.error
import urllib.request
import uuid

CUSTOMER = {"id": "C-1", "segment": "SALARIED", "age_band": "26-35", "account_age_days": 900,
            "last_active_days": 2, "avg_monthly_out": 40000, "home_geo": "Rajshahi"}


def post(url, event):
    req = urllib.request.Request(url + "/decide", data=json.dumps(event).encode(),
                                 headers={"Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            status, body = r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        status, body = e.code, json.loads(e.read())
    return status, body, time.time() - t0


def run(url):
    sid = "COLD-" + uuid.uuid4().hex[:8]
    a, b = random.randint(10001, 99999), random.randint(2, 999)
    rules = {"version": "C-1", "default": {"decision": "APPROVE", "reason": "NONE"}, "rules": [
        {"id": "C1", "priority": 1, "enabled": True,
         "text": f"If the amount is {a} Taka or more, hold it for the analysts as mule activity, and keep checking the rest."},
        {"id": "C2", "priority": 2, "enabled": True,
         "text": f"If the customer has failed to log in {b} or more times in the 30 minutes before this event, "
                 f"decline it as an account takeover, freeze the account, and don't check any further rules."}]}
    start = {"session_id": sid, "seq": 1, "type": "SESSION_START", "ts": "2026-12-10T22:30:00+06:00",
             "received_at": "2026-12-10T22:30:00+06:00",
             "config": {"night_start": "2026-12-10T22:30:00+06:00", "night_end": "2026-12-11T04:00:00+06:00",
                        "hold_capacity_per_hour": 5, "gap_timeout_ms": 1500,
                        "accounts": [{"account_id": "A-1", "customer_id": "C-1", "balance": 200000}], "rules": rules}}
    money = {"session_id": sid, "seq": 2, "type": "TRANSFER", "ts": "2026-12-10T22:31:00+06:00",
             "received_at": "2026-12-10T22:31:00+06:00", "customer": CUSTOMER, "account_id": "A-1", "amount": a,
             "rail": "NPSB", "device_id": "D-1", "geo": "Dhaka",
             "counterparty": {"account_id": "X-1", "bank": "B", "name": "N", "first_seen": None}}
    t0 = time.time()
    s1, b1, l1 = post(url, start)
    s2, b2, l2 = post(url, money)
    total = time.time() - t0
    ok = (s1 == 200 and b1.get("decision") == "ACK" and s2 == 200 and b2.get("decision") == "HOLD"
          and b2.get("matched_rules") == ["C1"] and b2.get("facts") == {"f.failed_logins_30m": 0})
    print(f"{sid}: SESSION_START {l1 * 1000:.0f} ms, first money answer {l2 * 1000:.0f} ms, total {total * 1000:.0f} ms "
          f"-> {'OK' if ok else 'WRONG ' + json.dumps(b2)}")
    return total, ok


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--runs", type=int, default=3)
    args = ap.parse_args()
    res = [run(args.url) for _ in range(args.runs)]
    worst = max(t for t, _ in res)
    print(f"cold path max {worst * 1000:.0f} ms; {'PASS' if all(ok for _, ok in res) and worst < 6 else 'FAIL'}")
    raise SystemExit(0 if all(ok for _, ok in res) and worst < 6 else 1)


if __name__ == "__main__":
    main()
