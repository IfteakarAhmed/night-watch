#!/usr/bin/env python3
"""Seeded generator of verification nights. Expected answers come from ref_engine.RefNight.

Usage: python3 tests/reference/gen_nights.py [--seed 7] [--nights 40] [--out tests/reference/nights]
Each night file: {"night", "rule_keys": {rule_id: bank_key}, "compiled": {rule_id: compiled},
                  "deliveries": [{"event", "status", "body"}]}
"""
import argparse
import datetime as dt
import json
import os
import random
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ref_engine import RefNight, ACK, FEATURES  # noqa: E402
from rule_bank import BANK, BY_KEY, facts_of  # noqa: E402

SEGMENTS = ["STUDENT", "SALARIED", "BUSINESS", "ELDERLY", "EXPAT_FAMILY", "GENERAL"]
AGES = ["18-25", "26-35", "36-45", "46-59", "60+"]
GEOS = ["Dhaka", "Rajshahi", "Khulna", "Sylhet"]
ABSENT = object()
MEMOS = [ABSENT, None, "", "invest bonus", "Taka pathao URGENT", "টাকা পাঠাও", "লটারি জিতেছেন", "rent", "INVEST now",
         "bazar", "Bonus টাকা"]
GAPS = [1, 30, 59, 60, 61, 60, 120, 120, 180, 300, 300, 300, 301, 600, 600, 601, 900, 1200, 1500, 1800, 1801, 2700,
        3600]
PAYEES = ["X-901", "X-902", "X-903", "X-904"]


def iso(t):
    return t.strftime("%Y-%m-%dT%H:%M:%S+06:00")


def pick_rules(rng, keys_pool, n):
    keys = rng.sample(keys_pool, n)
    rules = []
    for k in keys:
        rules.append({"id": "R-" + k, "priority": rng.choice([10, 20, 20, 30, 40]),
                      "enabled": rng.random() > 0.1, "text": BY_KEY[k][1]})
    return keys, rules


def gen_night(seed, idx, order_keys):
    rng = random.Random(seed * 1000 + idx)
    tag = f"{idx:02d}"
    n_cust = rng.randint(2, 4)
    custs = []
    for i in range(n_cust):
        custs.append({
            "c": {"id": f"C-{tag}{i}", "segment": rng.choice(SEGMENTS), "age_band": rng.choice(AGES),
                  "account_age_days": rng.randint(30, 4000), "last_active_days": rng.choice([0, 1, 3, 200, 365]),
                  "avg_monthly_out": rng.choice([0, 5000, 10000, 30000, 60000]), "home_geo": rng.choice(GEOS)},
            "acct": f"A-{tag}{i}", "devs": [f"D-{tag}{i}a", f"D-{tag}{i}b", "D-shared"], "card": f"K-{tag}{i}"})
    start = dt.datetime(2026, 12, 10, rng.choice([22, 23]), rng.choice([0, 30, 45]), 0)
    t = start
    # rule keys: each night takes keys from a rotating order so that all bank entries are covered
    k1 = [order_keys[(idx * 6 + j) % len(order_keys)] for j in range(rng.randint(2, 4))]
    k2 = [order_keys[(idx * 6 + 3 + j) % len(order_keys)] for j in range(rng.randint(2, 4))]
    k1, k2 = list(dict.fromkeys(k1)), list(dict.fromkeys(k2))  # rule ids are unique within a ruleset (RL §1.2)
    rs1 = {"version": f"V{tag}-1", "default": {"decision": "APPROVE", "reason": "NONE"},
           "rules": [{"id": "R-" + k, "priority": rng.choice([10, 20, 20, 30]), "enabled": rng.random() > 0.1,
                      "text": BY_KEY[k][1]} for k in k1]}
    rs2 = {"version": f"V{tag}-2", "default": {"decision": rng.choice(["APPROVE", "APPROVE", "HOLD"]),
                                               "reason": "NONE"},
           "rules": [{"id": "R-" + k, "priority": rng.choice([10, 20, 20, 30]), "enabled": rng.random() > 0.1,
                      "text": BY_KEY[k][1]} for k in k2]}
    compiled = {"R-" + k: {"when": BY_KEY[k][2], "then": BY_KEY[k][3], "stop": BY_KEY[k][4]} for k in k1 + k2}
    sid = f"VER-{tag}"
    config = {"night_start": iso(start), "night_end": iso(start + dt.timedelta(hours=6)),
              "hold_capacity_per_hour": rng.choice([1, 2, 3, 5]), "gap_timeout_ms": 1500,
              "accounts": [{"account_id": c["acct"], "customer_id": c["c"]["id"],
                            "balance": rng.choice([20000, 60000, 120000, 200000])} for c in custs],
              "rules": rs1}
    seq = 1
    start_ev = {"session_id": sid, "seq": 1, "type": "SESSION_START", "ts": iso(t), "received_at": iso(t),
                "config": config}
    ref = RefNight(start_ev, compiled)
    dels = [{"event": start_ev, "status": 200, "body": dict(ACK)}]
    n_events = rng.randint(15, 40)
    update_at = rng.randint(5, n_events - 3)
    focus = rng.choice(custs)
    while seq < n_events:
        seq += 1
        t = t + dt.timedelta(seconds=rng.choice(GAPS))
        if rng.random() < 0.4:
            focus = rng.choice(custs)
        c = focus
        ev = {"session_id": sid, "seq": seq, "ts": iso(t),
              "received_at": iso(t + dt.timedelta(seconds=rng.randint(0, 3)))}
        if seq == update_at:
            ev.update(type="RULES_UPDATE", rules=rs2)
        elif seq == n_events:
            ev.update(type="SESSION_END")
        else:
            typ = rng.choices(["TRANSFER", "CARD_TXN", "MFS_CASHOUT", "LOGIN", "BILL_PAY", "SIM_SWAP",
                               "DEVICE_CHANGE", "PASSWORD_RESET", "BENEFICIARY_ADD", "SALARY_CREDIT",
                               "REMITTANCE_IN", "ANALYST_VERDICT"],
                              [25, 14, 12, 15, 6, 3, 3, 3, 4, 2, 2, 6])[0]
            fill(rng, ev, typ, c, custs, ref, seq)
        body = ref.process(ev)
        dels.append({"event": ev, "status": 200, "body": body})
    return {"night": sid, "rule_keys": {"R-" + k: k for k in k1 + k2}, "compiled": compiled, "deliveries": dels}


def fill(rng, ev, typ, c, custs, ref, seq):
    ev["type"] = typ
    if typ == "ANALYST_VERDICT":
        holds = [s for s, b in ref.stored.items() if b.get("decision") == "HOLD"]
        money = [s for s, e in ref.events.items() if e["type"] == "TRANSFER"]
        r = rng.random()
        if holds and r < 0.6:
            ref_seq = rng.choice(holds)
        elif money and r < 0.85:
            ref_seq = rng.choice(money)
        else:
            ref_seq = rng.choice([1, seq + 3, max(1, seq - 1)])
        ev.update(ref_seq=ref_seq, verdict=rng.choice(["FRAUD", "LEGIT"]))
        return
    ev["customer"] = c["c"]
    if typ == "TRANSFER":
        others = [o["acct"] for o in custs if o is not c]
        rail = rng.choice(["NPSB", "NPSB", "BEFTN", "RTGS", "INTERNAL"])
        cp_acct = rng.choice(others) if rail == "INTERNAL" else rng.choice(PAYEES)
        ev.update(account_id=c["acct"], amount=rng.choice([500, 5000, 10000, 15000, 20000, 30000, 50000, 60000,
                                                            90000]),
                  rail=rail, device_id=rng.choice(c["devs"]), geo=rng.choice(GEOS + [c["c"]["home_geo"]] * 2),
                  counterparty={"account_id": cp_acct, "bank": "Byte City Bank" if rail == "INTERNAL" else "Eastern Bank",
                                "name": "Payee " + cp_acct,
                                "first_seen": rng.choice([None, None, "2026-12-08", "2026-12-10", "2026-11-01"])})
        m = rng.choice(MEMOS)
        if m is not ABSENT:
            ev["memo"] = m
    elif typ == "CARD_TXN":
        ev.update(account_id=c["acct"], amount=rng.choice([10, 50, 99, 100, 101, 500, 6000, 25000]),
                  card_id=c["card"], merchant={"id": rng.choice(["M-1", "M-2"]), "category": "GROCERY",
                                               "country": rng.choice(["BD", "BD", "SG", "US"])},
                  entry_mode=rng.choice(["ONLINE", "POS"]))
    elif typ == "MFS_CASHOUT":
        ev.update(account_id=c["acct"], amount=rng.choice([2000, 9999, 10000, 15000]),
                  agent_id=rng.choice(["AG-1", "AG-2", "AG-3"]), geo=rng.choice(GEOS + [c["c"]["home_geo"]]))
        m = rng.choice(MEMOS)
        if m is not ABSENT:
            ev["memo"] = m
    elif typ == "LOGIN":
        ev.update(device_id=rng.choice(c["devs"]), geo=rng.choice(GEOS), success=rng.random() < 0.4)
    elif typ == "BILL_PAY":
        ev.update(account_id=c["acct"], amount=rng.choice([800, 1500, 3000]),
                  biller_category=rng.choice(["ELECTRICITY", "GAS"]))
    elif typ == "SIM_SWAP":
        pass
    elif typ == "DEVICE_CHANGE":
        ev.update(old_device_id=c["devs"][0], new_device_id=rng.choice(["D-n1", "D-n2", "D-n3"]))
    elif typ == "PASSWORD_RESET":
        ev.update(device_id=rng.choice(c["devs"]), method=rng.choice(["SMS_OTP", "CALL_CENTER"]))
    elif typ == "BENEFICIARY_ADD":
        ev.update(beneficiary={"account_id": rng.choice(PAYEES), "bank": "Eastern Bank", "name": "Ben"})
    elif typ == "SALARY_CREDIT":
        ev.update(account_id=c["acct"], amount=rng.choice([30000, 50000]), source="ACME Ltd")
    elif typ == "REMITTANCE_IN":
        ev.update(account_id=c["acct"], amount=rng.choice([10000, 40000]), source_country="AE")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--nights", type=int, default=40)
    ap.add_argument("--out", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "nights"))
    ap.add_argument("--keys", default="", help="comma list of rule_bank keys to restrict the rule pool (hot nights)")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    order = a.keys.split(",") if a.keys else [b[0] for b in BANK]
    random.Random(a.seed).shuffle(order)
    seen_feats, seen_keys = set(), set()
    for i in range(a.nights):
        n = gen_night(a.seed, i, order)
        seen_keys |= set(n["rule_keys"].values())
        for k in n["rule_keys"].values():
            seen_feats |= {f for f in facts_of(BY_KEY[k][2]) if f in FEATURES}
        json.dump(n, open(os.path.join(a.out, f"night_{i:02d}.json"), "w", encoding="utf-8"), ensure_ascii=False,
                  indent=1)
    print(f"{a.nights} nights; rule texts used {len(seen_keys)}/{len(BANK)}; "
          f"features covered {len(seen_feats)}/{len(FEATURES)}; missing {sorted(set(FEATURES) - seen_feats)}")


if __name__ == "__main__":
    main()
