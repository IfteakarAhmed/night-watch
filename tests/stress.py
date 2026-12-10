#!/usr/bin/env python3
"""Stress / e2e check against a running service (stdlib only).

Runs N sessions in parallel. Each night: SESSION_START (rule R1 in English), a login, a rush of 30
concurrent shuffled TRANSFERs from one account, a RULES_UPDATE adding R2 that reads a feature no earlier
rule read (f.out_count_30m), a salary credit, a transfer that R2 must decline, a dropped seq whose late copy
arrives after 5 s (409 STALE_SEQ), duplicates (identical body), SESSION_END.
Usage: python3 tests/stress.py [--url http://localhost:8080] [--sessions 3]
"""
import argparse
import datetime as dt
import json
import random
import threading
import time
import urllib.error
import urllib.request
import uuid

R1 = ("If the amount is 70000 Taka or more, hold it for the analysts as mule activity, "
      "and keep checking the rest.")
R2 = ("If the account has already sent 3 or more outgoing payments (transfers, MFS cash-outs, card payments "
      "or bill payments) in the 30 minutes before this one, decline it as mule activity, "
      "and don't check any further rules.")
CUSTOMER = {"id": "C-1", "segment": "SALARIED", "age_band": "26-35", "account_age_days": 900,
            "last_active_days": 2, "avg_monthly_out": 40000, "home_geo": "Rajshahi"}
T0 = dt.datetime(2026, 12, 10, 23, 0, 0)

lock = threading.Lock()
latencies = []
failures = []


def ts(minutes):
    return (T0 + dt.timedelta(minutes=minutes)).strftime("%Y-%m-%dT%H:%M:%S") + "+06:00"


def post(url, event):
    data = json.dumps(event).encode()
    req = urllib.request.Request(url + "/decide", data=data, headers={"Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            status, body = r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        status, body = e.code, e.read().decode()
    secs = time.time() - t0
    with lock:
        latencies.append((secs, event["session_id"], event["seq"], event["type"]))
    return status, json.loads(body)


def check(sid, what, cond, detail=""):
    if not cond:
        with lock:
            failures.append(f"{sid}: {what} {detail}")


def ev(sid, seq, typ, minute, **fields):
    e = {"session_id": sid, "seq": seq, "type": typ, "ts": ts(minute), "received_at": ts(minute)}
    e.update(fields)
    return e


def transfer(sid, seq, minute, amount):
    return ev(sid, seq, "TRANSFER", minute, customer=CUSTOMER, account_id="A-1", amount=amount, rail="NPSB",
              device_id="D-1", geo="Dhaka",
              counterparty={"account_id": "X-7", "bank": "B", "name": "N", "first_seen": None}, memo="rent")


def ruleset(version, *rules):
    return {"version": version, "default": {"decision": "APPROVE", "reason": "NONE"},
            "rules": [{"id": rid, "priority": p, "enabled": True, "text": t} for rid, p, t in rules]}


def night(url, sid):
    ack = {"decision": "ACK", "reason_codes": ["NONE"], "matched_rules": [], "actions": []}
    start = ev(sid, 1, "SESSION_START", -30, config={
        "night_start": ts(-30), "night_end": ts(300), "hold_capacity_per_hour": 5, "gap_timeout_ms": 1500,
        "accounts": [{"account_id": "A-1", "customer_id": "C-1", "balance": 100000}],
        "rules": ruleset("R-1", ("R1", 10, R1))})
    s, b = post(url, start)
    check(sid, "SESSION_START", (s, b) == (200, ack), f"{s} {b}")
    s, b = post(url, ev(sid, 2, "LOGIN", -10, customer=CUSTOMER, device_id="D-1", geo="Dhaka", success=True))
    check(sid, "LOGIN", (s, b) == (200, ack), f"{s} {b}")

    # rush: seq 3..32, one minute apart, all at once in shuffled order
    rush = [transfer(sid, 3 + i, i, 4000) for i in range(30)]
    order = list(range(30))
    random.shuffle(order)
    out = {}
    threads = [threading.Thread(target=lambda i=i: out.__setitem__(i, post(url, rush[i]))) for i in order]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    for i in range(30):
        s, b = out[i]
        if i < 25:
            want = ("APPROVE", ["NONE"], 100000 - 4000 * (i + 1))
        else:
            want = ("DECLINE", ["INSUFFICIENT_FUNDS"], 0)
        got = (b.get("decision"), b.get("reason_codes"), b.get("balance_after"))
        check(sid, f"rush seq {3 + i}", s == 200 and got == want and b.get("facts") == {}, f"{s} {got} want {want} facts={b.get('facts')}")

    upd = ev(sid, 33, "RULES_UPDATE", 29, rules=ruleset("R-2", ("R1", 10, R1), ("R2", 20, R2)))
    s, b = post(url, upd)
    check(sid, "RULES_UPDATE", (s, b) == (200, ack), f"{s} {b}")
    s, b = post(url, ev(sid, 34, "SALARY_CREDIT", 30, customer=CUSTOMER, account_id="A-1", amount=20000, source="ACME"))
    check(sid, "SALARY_CREDIT", s == 200 and b.get("decision") == "APPROVE" and b.get("balance_after") == 20000, f"{s} {b}")
    t35 = transfer(sid, 35, 31, 1000)
    s, b35 = post(url, t35)
    # window [23:01, 23:31]: rush minutes 1..29 count (declined ones too) -> 29
    want = {"decision": "DECLINE", "reason_codes": ["MULE_ACTIVITY"], "matched_rules": ["R2"], "actions": [],
            "balance_after": 20000, "facts": {"f.out_count_30m": 29}}
    got = {k: b35.get(k) for k in want}
    check(sid, "R2 transfer", s == 200 and got == want, f"{s} {got}")

    # duplicates: different received_at, same answer
    dup = dict(t35, received_at=ts(40))
    check(sid, "duplicate seq 35", post(url, dup) == (200, b35))
    check(sid, "duplicate seq 10", post(url, rush[7]) == (200, out[7][1]))
    changed = dict(t35, amount=999)
    s, b = post(url, changed)
    check(sid, "payload mismatch", (s, b) == (409, {"error": "PAYLOAD_MISMATCH"}), f"{s} {b}")

    # seq 36 dropped: 37 waits for the gap timeout, then 36's late copy arrives after 5 s
    t37 = time.time()
    s, b = post(url, ev(sid, 37, "LOGIN", 33, customer=CUSTOMER, device_id="D-1", geo="Dhaka", success=False))
    waited = time.time() - t37
    check(sid, "seq 37 after gap", (s, b) == (200, ack) and 1.4 <= waited <= 2.5, f"{s} {b} waited {waited:.2f}s")
    time.sleep(5)
    s, b = post(url, transfer(sid, 36, 32, 10))
    check(sid, "late copy of 36", (s, b) == (409, {"error": "STALE_SEQ"}), f"{s} {b}")
    s, b = post(url, ev(sid, 38, "SESSION_END", 40))
    check(sid, "SESSION_END", (s, b) == (200, ack), f"{s} {b}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--sessions", type=int, default=3)
    args = ap.parse_args()
    sids = [f"STRESS-{uuid.uuid4().hex[:6]}-{n}" for n in range(args.sessions)]
    t0 = time.time()
    threads = [threading.Thread(target=night, args=(args.url, sid)) for sid in sids]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    worst = sorted(latencies, reverse=True)[:5]
    lat = sorted(x[0] for x in latencies)
    pct = lambda q: lat[min(len(lat) - 1, int(q * len(lat)))] * 1000
    print(f"{len(latencies)} requests in {time.time() - t0:.1f}s; p50 {pct(0.5):.0f} ms, p95 {pct(0.95):.0f} ms, "
          f"max {lat[-1] * 1000:.0f} ms; over 3 s: {sum(1 for x in lat if x >= 3)} "
          f"(seq 37 waits ~1.5 s by design: gap timeout); slowest:")
    for secs, sid, seq, typ in worst:
        print(f"  {secs * 1000:6.0f} ms  {sid} seq {seq} {typ}")
    if worst and worst[0][0] >= 3:
        failures.append(f"max latency {worst[0][0]:.2f}s >= 3s")
    for f in failures:
        print("FAIL " + f)
    print("PASS" if not failures else f"{len(failures)} failures")
    raise SystemExit(1 if failures else 0)


if __name__ == "__main__":
    main()
