#!/usr/bin/env python3
"""Validation fuzz (Problem Statement §7, §8.4) against a running service. Stdlib only.

For every event type: the valid event is accepted, and one single-problem mutation per invalid class
gets the expected 400 code. Invalid events must not take their seq's turn, so after the mutations the
valid event with the same seq is still accepted (200).
Usage: python3 tests/validation_fuzz.py [--url http://localhost:8080]
"""
import argparse
import copy
import json
import urllib.error
import urllib.request
import uuid

URL = "http://localhost:8080"
TS = "2026-12-10T22:40:00+06:00"
CUSTOMER = {"id": "C-1", "segment": "SALARIED", "age_band": "26-35", "account_age_days": 900,
            "last_active_days": 2, "avg_monthly_out": 40000, "home_geo": "Rajshahi"}
RULES = {"version": "V", "default": {"decision": "APPROVE", "reason": "NONE"}, "rules": []}
CONFIG = {"night_start": "2026-12-10T22:30:00+06:00", "night_end": "2026-12-11T04:00:00+06:00",
          "hold_capacity_per_hour": 5, "gap_timeout_ms": 1500,
          "accounts": [{"account_id": "A-1", "customer_id": "C-1", "balance": 1000000},
                       {"account_id": "A-2", "customer_id": "C-2", "balance": 1000}], "rules": RULES}
CP = {"account_id": "X-1", "bank": "Eastern Bank", "name": "Rakib", "first_seen": None}

# type -> fields besides the envelope (valid values)
TYPES = {
    "ANALYST_VERDICT": {"ref_seq": 1, "verdict": "FRAUD"},
    "BENEFICIARY_ADD": {"customer": CUSTOMER, "beneficiary": {"account_id": "X-9", "bank": "B", "name": "N"}},
    "BILL_PAY": {"customer": CUSTOMER, "account_id": "A-1", "amount": 10, "biller_category": "ELECTRICITY"},
    "CARD_TXN": {"customer": CUSTOMER, "account_id": "A-1", "amount": 10, "card_id": "K-1",
                 "merchant": {"id": "M-1", "category": "GROCERY", "country": "BD"}, "entry_mode": "POS"},
    "DEVICE_CHANGE": {"customer": CUSTOMER, "old_device_id": "D-1", "new_device_id": "D-2"},
    "LOGIN": {"customer": CUSTOMER, "device_id": "D-1", "geo": "Dhaka", "success": True},
    "MFS_CASHOUT": {"customer": CUSTOMER, "account_id": "A-1", "amount": 10, "agent_id": "G-1", "geo": "Dhaka",
                    "memo": "cash"},
    "PASSWORD_RESET": {"customer": CUSTOMER, "device_id": "D-1", "method": "SMS_OTP"},
    "REMITTANCE_IN": {"customer": CUSTOMER, "account_id": "A-1", "amount": 10, "source_country": "AE"},
    "RULES_UPDATE": {"rules": RULES},
    "SALARY_CREDIT": {"customer": CUSTOMER, "account_id": "A-1", "amount": 10, "source": "ACME"},
    "SESSION_END": {},
    "SIM_SWAP": {"customer": CUSTOMER},
    "TRANSFER": {"customer": CUSTOMER, "account_id": "A-1", "amount": 10, "rail": "NPSB", "device_id": "D-1",
                 "geo": "Dhaka", "counterparty": CP, "memo": "rent"},
}
MONEY = {"BILL_PAY", "CARD_TXN", "MFS_CASHOUT", "REMITTANCE_IN", "SALARY_CREDIT", "TRANSFER"}
ENUMS = {"rail": "SWIFT", "entry_mode": "ATM", "verdict": "MAYBE", "segment": "salaried", "age_band": "60"}
BAD_TS = ["2026-12-10 22:30:00", "2026-12-10T22:30:00Z", "2026-12-10T22:30:00.000+06:00",
          "2026-02-30T10:00:00+06:00", "2026-12-10T22:30:00+05:00", "2026-12-10T24:00:00+06:00", 20261210]

results = {"pass": 0, "fail": []}


def send_raw(body):
    req = urllib.request.Request(URL + "/decide", data=body.encode("utf-8"), headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


def expect(name, body, status, code=None):
    if not isinstance(body, str):
        body = json.dumps(body, ensure_ascii=False)
    s, b = send_raw(body)
    ok = s == status and (code is None or b == {"error": code})
    if ok:
        results["pass"] += 1
    else:
        results["fail"].append(f"{name}: got {s} {b}, expected {status} {code or ''}")


def event(sid, seq, typ, fields=None):
    e = {"session_id": sid, "seq": seq, "type": typ, "ts": TS, "received_at": TS}
    e.update(copy.deepcopy(TYPES[typ] if fields is None else fields))
    return e


def mutations(base):
    """(label, mutated event, expected code) — each with exactly one problem."""
    out = []
    for k in ["session_id", "seq", "type", "ts", "received_at"]:
        for how in ("missing", "null"):
            e = copy.deepcopy(base)
            e.pop(k) if how == "missing" else e.__setitem__(k, None)
            out.append((f"{k} {how}", e, "MISSING_FIELD"))
    for k, v in [("session_id", 5), ("seq", 0), ("seq", -1), ("seq", "7"), ("seq", 7.0), ("seq", True), ("type", 5)]:
        out.append((f"{k}={v!r}", dict(base, **{k: v}), "INVALID_FIELD"))
    for t in BAD_TS:
        out.append((f"ts={t!r}", dict(base, ts=t), "INVALID_FIELD"))
        out.append((f"received_at={t!r}", dict(base, received_at=t), "INVALID_FIELD"))
    out.append(("type=WIRE", dict(base, type="WIRE"), "UNKNOWN_TYPE"))
    out.append(("type=login", dict(base, type="login"), "UNKNOWN_TYPE"))

    def walk(obj, path):
        for k, v in list(obj.items()):
            p = path + [k]
            yield p, v
            if isinstance(v, dict) and k not in ("rules", "config"):
                yield from walk(v, p)

    def mutate(p, value=None, remove=False):
        e = copy.deepcopy(base)
        o = e
        for k in p[:-1]:
            o = o[k]
        if remove:
            del o[p[-1]]
        else:
            o[p[-1]] = value
        return e

    envelope = {"session_id", "seq", "type", "ts", "received_at"}
    for p, v in walk(base, []):
        if p[0] in envelope:
            continue
        label = ".".join(p)
        optional = p == ["memo"]
        if p[-1] == "first_seen":
            out.append((label + " key missing", mutate(p, remove=True), "MISSING_FIELD"))
            out.append((label + "=2026-02-30", mutate(p, "2026-02-30"), "INVALID_FIELD"))
            out.append((label + "=2026/01/01", mutate(p, "2026/01/01"), "INVALID_FIELD"))
            continue
        if not optional:
            out.append((label + " missing", mutate(p, remove=True), "MISSING_FIELD"))
            out.append((label + " null", mutate(p, None), "MISSING_FIELD"))
        if isinstance(v, str):
            out.append((label + "=5", mutate(p, 5), "INVALID_FIELD"))
            if p[-1] in ENUMS:
                out.append((f"{label}={ENUMS[p[-1]]}", mutate(p, ENUMS[p[-1]]), "INVALID_FIELD"))
        elif isinstance(v, bool):
            out.append((label + '="true"', mutate(p, "true"), "INVALID_FIELD"))
            out.append((label + "=1", mutate(p, 1), "INVALID_FIELD"))
        elif isinstance(v, int):
            for bad in ("15000", 15000.0, True):
                out.append((f"{label}={bad!r}", mutate(p, bad), "INVALID_FIELD"))
            if p[-1] == "amount":
                out.append((label + "=0", mutate(p, 0), "INVALID_FIELD"))
                out.append((label + "=-1", mutate(p, -1), "INVALID_FIELD"))
        elif isinstance(v, dict):
            out.append((label + '="x"', mutate(p, "x"), "INVALID_FIELD"))
    return out


def main():
    global URL
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default=URL)
    URL = ap.parse_args().url

    for body in ["[]", "null", "{", '{"a":1} x', "", "42", '"s"', "{}x", "not json"]:
        expect(f"body {body!r}", body, 400, "MALFORMED_JSON")

    sid = "FUZZ-" + uuid.uuid4().hex[:8]
    # SESSION_START: invalid ones create no session
    start = {"session_id": sid, "seq": 1, "type": "SESSION_START", "ts": TS, "received_at": TS, "config": CONFIG}
    for k in ["config"]:
        expect("SESSION_START config missing", {x: y for x, y in start.items() if x != k}, 400, "MISSING_FIELD")
    for k in ["hold_capacity_per_hour", "gap_timeout_ms", "accounts", "rules"]:
        bad = copy.deepcopy(start)
        del bad["config"][k]
        expect(f"SESSION_START config.{k} missing", bad, 400, "MISSING_FIELD")
    expect("SESSION_START hold_capacity 5.0", dict(start, config=dict(CONFIG, hold_capacity_per_hour=5.0)), 400, "INVALID_FIELD")
    expect("event before any SESSION_START", event(sid, 2, "LOGIN"), 400, "UNKNOWN_SESSION")
    expect("SESSION_START valid", start, 200)

    seq = 2
    for typ in TYPES:
        base = event(sid, seq, typ)
        for label, e, code in mutations(base):
            expect(f"{typ} {label}", e, 400, code)
        expect(f"{typ} unknown session", dict(base, session_id="NOPE-" + sid), 400, "UNKNOWN_SESSION")
        if typ in MONEY:
            expect(f"{typ} unknown account", dict(base, account_id="A-999"), 400, "UNKNOWN_ACCOUNT")
        if typ == "TRANSFER":
            bad = copy.deepcopy(base)
            bad["rail"] = "INTERNAL"
            bad["counterparty"]["account_id"] = "A-404"
            expect("TRANSFER INTERNAL to unknown A- account", bad, 400, "UNKNOWN_ACCOUNT")
            bad["rail"] = "NPSB"  # X-/unknown payee on a non-INTERNAL rail is fine
        expect(f"{typ} valid (same seq, after the invalid ones)", base, 200)
        seq += 1

    # valid variants that must be accepted
    def ok(label, typ, **changes):
        nonlocal seq
        e = event(sid, seq, typ)
        for k, v in changes.items():
            if v is ...:
                e.pop(k, None)
            else:
                e[k] = v
        expect(label, e, 200)
        seq += 1

    for typ in ("TRANSFER", "MFS_CASHOUT"):
        ok(f"{typ} memo absent", typ, memo=...)
        ok(f"{typ} memo null", typ, memo=None)
        ok(f"{typ} memo empty", typ, memo="")
        ok(f"{typ} memo Bangla", typ, memo="টাকা পাঠাও")
    ok("TRANSFER first_seen date", "TRANSFER", counterparty=dict(CP, first_seen="2024-02-29"))
    ok("TRANSFER INTERNAL to known A-2", "TRANSFER", rail="INTERNAL", counterparty=dict(CP, account_id="A-2"))
    ok("LOGIN extra unknown fields", "LOGIN", foo=1, bar={"x": [1, 2]}, customer=dict(CUSTOMER, extra="y"))
    ok("CARD_TXN extra field in merchant", "CARD_TXN", merchant={"id": "M", "category": "C", "country": "BD", "mcc": 5411})
    ok("ANALYST_VERDICT ref to future seq", "ANALYST_VERDICT", ref_seq=9999)
    ok("customer avg_monthly_out 0", "SIM_SWAP", customer=dict(CUSTOMER, avg_monthly_out=0))
    ok("big integer amount", "SALARY_CREDIT", amount=12345678901234)

    total = results["pass"] + len(results["fail"])
    for f in results["fail"]:
        print("FAIL " + f)
    print(f"{results['pass']}/{total} expectations hold")
    raise SystemExit(1 if results["fail"] else 0)


if __name__ == "__main__":
    main()
