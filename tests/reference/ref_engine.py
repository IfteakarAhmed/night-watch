#!/usr/bin/env python3
"""Independent reference of Night Watch semantics for IN-ORDER valid events.

Written only from docs/ (Problem Statement §7-§10, Rule Language §1-§2). Rules are given as compiled JSON
(Rule Language §1.1 form), not English. Stdlib only.

Usage as a library:  n = RefNight(session_start_event, compiled_rules_by_id); n.process(event) -> body
Self-check:          python3 tests/reference/ref_engine.py   (reproduces docs/Night_Watch_Night_0.json)

ASSUMPTION (spec silent): several matched rules -> most severe decision wins (DECLINE > HOLD > APPROVE);
reason_codes = reasons of matched rules whose decision equals the final one, evaluation order, de-duplicated.
"""
import datetime as dt
import json
import os
import sys
import unicodedata

MONEY_IN = {"SALARY_CREDIT", "REMITTANCE_IN"}
MONEY_OUT = {"TRANSFER", "MFS_CASHOUT", "CARD_TXN", "BILL_PAY"}
OUT4 = ["TRANSFER", "MFS_CASHOUT", "CARD_TXN", "BILL_PAY"]
SEVERITY = {"APPROVE": 0, "HOLD": 1, "DECLINE": 2}
ACK = {"decision": "ACK", "reason_codes": ["NONE"], "matched_rules": [], "actions": []}

KEYS = {"acct": "account_id", "cust": "customer.id", "card": "card_id", "dev": "device_id",
        "cp": "counterparty.account_id"}


# ---------- JSON helpers (strict types: bool is not a number) ----------
def kind(v):
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "bool"
    if isinstance(v, (int, float)):
        return "num"
    if isinstance(v, str):
        return "str"
    if isinstance(v, list):
        return "list"
    return "obj"


def jeq(a, b):
    return kind(a) == kind(b) and a == b


def jkey(v):
    return (kind(v), json.dumps(v, sort_keys=True, ensure_ascii=False))


MISSING = object()


def get_path(ev, path):
    cur = ev
    for p in path.split("."):
        if not isinstance(cur, dict) or p not in cur:
            return MISSING
        cur = cur[p]
    if cur is None or isinstance(cur, (list, dict)) and path != "":
        # null is missing; arrays not addressable; objects are not comparable facts either (treat as present obj)
        if cur is None or isinstance(cur, list):
            return MISSING
    return cur


def ts_sec(ts):
    return int(dt.datetime.fromisoformat(ts).timestamp())


# ---------- Feature table (Rule Language §2), as data ----------
def F(types, key, window, agg, field=None, flt=None, cur=False, empty_zero=True):
    return dict(types=types, key=key, window=window, agg=agg, field=field, flt=flt, cur=cur, empty_zero=empty_zero)


def fail(e):
    return jeq(get_path(e, "success"), False)


def succ(e):
    return jeq(get_path(e, "success"), True)


def amt_ge_10000(e):
    a = get_path(e, "amount")
    return kind(a) == "num" and a >= 10000


def amt_le_100(e):
    a = get_path(e, "amount")
    return kind(a) == "num" and a <= 100


def fs_missing(e):
    return get_path(e, "counterparty.first_seen") is MISSING


FEATURES = {
    "f.agents_90m": F(["MFS_CASHOUT"], "acct", 90, "DISTINCT", "agent_id", cur=True),
    "f.bills_20m": F(["BILL_PAY"], "acct", 20, "COUNT"),
    "f.card_30m": F(["CARD_TXN"], "card", 30, "COUNT"),
    "f.card_cnt_5m": F(["CARD_TXN"], "card", 5, "COUNT"),
    "f.card_count_10m": F(["CARD_TXN"], "card", 10, "COUNT"),
    "f.card_max_120m": F(["CARD_TXN"], "card", 120, "MAX", "amount", cur=True, empty_zero=False),
    "f.card_max_30m": F(["CARD_TXN"], "card", 30, "MAX", "amount", empty_zero=False),
    "f.card_txn_15m": F(["CARD_TXN"], "card", 15, "COUNT"),
    "f.cash_count_60m": F(["MFS_CASHOUT"], "cust", 60, "COUNT"),
    "f.cash_max_45m": F(["MFS_CASHOUT"], "acct", 45, "MAX", "amount", empty_zero=False),
    "f.cashouts_10m": F(["MFS_CASHOUT"], "acct", 10, "COUNT"),
    "f.cp_senders_30m": F(["TRANSFER"], "cp", 30, "DISTINCT", "account_id", cur=True),
    "f.cust_amt_60m": F(["TRANSFER", "LOGIN"], "cust", 60, "SUM", "amount"),
    "f.dev_big_60m": F(["TRANSFER", "MFS_CASHOUT"], "dev", 60, "COUNT", flt=amt_ge_10000),
    "f.dev_fail_30m": F(["LOGIN"], "dev", 30, "COUNT", flt=fail),
    "f.dev_people_60m": F(["LOGIN", "TRANSFER"], "dev", 60, "DISTINCT", "customer.id"),
    "f.devices_60m": F(["LOGIN"], "cust", 60, "DISTINCT", "device_id"),
    "f.failed_25m": F(["LOGIN"], "cust", 25, "COUNT", flt=fail),
    "f.last_memo": F(["TRANSFER"], "acct", None, "LAST", "memo", empty_zero=False),
    "f.last_out_memo": F(["TRANSFER", "MFS_CASHOUT"], "acct", None, "LAST", "memo", empty_zero=False),
    "f.last_reset_method": F(["PASSWORD_RESET"], "cust", None, "LAST", "method", empty_zero=False),
    "f.mins_since_device_change": F(["DEVICE_CHANGE"], "cust", None, "SINCE", empty_zero=False),
    "f.mins_since_fail": F(["LOGIN"], "cust", None, "SINCE", flt=fail, empty_zero=False),
    "f.mins_since_login": F(["LOGIN"], "cust", None, "SINCE", flt=succ, empty_zero=False),
    "f.mins_since_out": F(OUT4, "acct", None, "SINCE", empty_zero=False),
    "f.mins_since_reset": F(["PASSWORD_RESET"], "cust", None, "SINCE", empty_zero=False),
    "f.mins_since_sim_swap": F(["SIM_SWAP"], "cust", None, "SINCE", empty_zero=False),
    "f.new_device": F(["DEVICE_CHANGE"], "cust", None, "LAST", "new_device_id", empty_zero=False),
    "f.out_cnt_60m": F(OUT4, "acct", 60, "COUNT"),
    "f.out_new_sum_90m": F(["TRANSFER"], "acct", 90, "SUM", "amount", flt=fs_missing),
    "f.out_sum_30m_inc": F(OUT4, "acct", 30, "SUM", "amount", cur=True),
    "f.payers_60m": F(["TRANSFER"], "cp", 60, "DISTINCT", "account_id"),
    "f.senders_15m": F(["TRANSFER"], "cp", 15, "DISTINCT", "account_id", cur=True),
    "f.senders_to_cp_60m": F(["TRANSFER"], "cp", 60, "DISTINCT", "account_id", cur=True),
    "f.small_card_10m": F(["CARD_TXN"], "card", 10, "COUNT", flt=amt_le_100),
    "f.tr_max_60m": F(["TRANSFER"], "acct", 60, "MAX", "amount", empty_zero=False),
}
for n in (20, 30, 45, 60):
    FEATURES[f"f.failed_logins_{n}m"] = F(["LOGIN"], "cust", n, "COUNT", flt=fail)
for n in (10, 15, 20, 25, 30):
    FEATURES[f"f.out_count_{n}m"] = F(OUT4, "acct", n, "COUNT")
for n in (15, 30, 60, 90):
    FEATURES[f"f.out_sum_{n}m"] = F(OUT4, "acct", n, "SUM", "amount")
assert len(FEATURES) == 49, len(FEATURES)

BUILTINS = {"account.balance", "txn.hour", "txn.geo_is_home", "txn.amount_pct_of_monthly_avg",
            "counterparty.is_new", "counterparty.first_seen_days", "counterparty.confirmed_fraud",
            "counterparty.mins_since_beneficiary_add"}


def compute_feature(spec, cur, history):
    kv = get_path(cur, KEYS[spec["key"]])
    if kv is MISSING:
        return MISSING
    t = ts_sec(cur["ts"])

    def qualifies(e):
        if e["type"] not in spec["types"]:
            return False
        return spec["flt"] is None or spec["flt"](e)

    rows = []
    for e in history:
        if not qualifies(e):
            continue
        ek = get_path(e, KEYS[spec["key"]])
        if ek is MISSING or not jeq(ek, kv):
            continue
        if spec["window"] is not None:
            te = ts_sec(e["ts"])
            if not (t - spec["window"] * 60 <= te <= t):
                continue
        rows.append(e)
    if spec["cur"] and qualifies(cur):
        rows.append(cur)
    agg = spec["agg"]
    if agg == "COUNT":
        return len(rows)
    if agg == "SUM":
        return sum(v for v in (get_path(e, "amount") for e in rows) if kind(v) == "num")
    if agg == "DISTINCT":
        return len({jkey(v) for v in (get_path(e, spec["field"]) for e in rows) if v is not MISSING})
    if agg == "MAX":
        vals = [v for v in (get_path(e, "amount") for e in rows) if kind(v) == "num"]
        return max(vals) if vals else MISSING
    if not rows:
        return MISSING
    last = rows[-1]
    if agg == "LAST":
        return get_path(last, spec["field"])
    if agg == "SINCE":
        return (t - ts_sec(last["ts"])) // 60
    raise ValueError(agg)


# ---------- Evaluator (Rule Language §1.3-§1.4) ----------
def nfc_lower(s):
    return unicodedata.normalize("NFC", s).lower()


def eval_leaf(op, v, value):
    if op == "is_missing":
        return v is MISSING or v is None
    if v is MISSING or v is None:
        return False
    if op in ("eq", "neq"):
        if kind(v) != kind(value):
            return False
        return (v == value) if op == "eq" else (v != value)
    if op in ("gt", "gte", "lt", "lte"):
        if kind(v) != "num" or kind(value) != "num":
            return False
        return {"gt": v > value, "gte": v >= value, "lt": v < value, "lte": v <= value}[op]
    if op in ("in", "not_in"):
        if not isinstance(value, list):
            return False
        hit = any(jeq(v, el) for el in value)
        return hit if op == "in" else not hit
    if op == "contains_any":
        if kind(v) != "str" or not isinstance(value, list):
            return False
        s = nfc_lower(v)
        return any(kind(el) == "str" and nfc_lower(el) in s for el in value)
    return False


def eval_cond(c, resolve):
    if "all" in c:
        return all([eval_cond(x, resolve) for x in c["all"]])
    if "any" in c:
        return any([eval_cond(x, resolve) for x in c["any"]])
    if "not" in c:
        return not eval_cond(c["not"], resolve)
    return eval_leaf(c["op"], resolve(c["fact"]), c.get("value"))


def facts_read(c, out):
    if "all" in c or "any" in c:
        for x in c.get("all", c.get("any")):
            facts_read(x, out)
    elif "not" in c:
        facts_read(c["not"], out)
    else:
        if c["fact"] not in out:
            out.append(c["fact"])
    return out


def is_defined(name):
    return name in FEATURES or name in BUILTINS


# ---------- The night ----------
class RefNight:
    def __init__(self, start_event, compiled):
        """compiled: {rule_id: {"when":..., "then":..., "stop":...}} for every text of the night."""
        cfg = start_event["config"]
        self.compiled = compiled
        self.cap = cfg["hold_capacity_per_hour"]
        self.avail = {a["account_id"]: a["balance"] for a in cfg["accounts"]}
        self.frozen = set()
        self.holds = {}          # seq -> {account, amount, internal_to}
        self.holds_used = {}     # "YYYY-MM-DDTHH" -> n
        self.fraud_payees = set()
        self.stored = {}         # seq -> body
        self.events = {}         # seq -> event
        self.history = []
        self.ruleset = cfg["rules"]
        self.history.append(start_event)
        self.stored[start_event["seq"]] = dict(ACK)
        self.events[start_event["seq"]] = start_event

    # -- built-in facts --
    def builtin(self, name, ev):
        if ev["type"] not in MONEY_OUT:
            return MISSING
        cust = ev.get("customer", {})
        if name == "account.balance":
            return self.avail[ev["account_id"]]
        if name == "txn.hour":
            return int(ev["ts"][11:13])
        if name == "txn.geo_is_home":
            g = get_path(ev, "geo")
            if g is MISSING:
                return MISSING
            return jeq(g, cust.get("home_geo"))
        if name == "txn.amount_pct_of_monthly_avg":
            return ev["amount"] * 100 // max(1, cust.get("avg_monthly_out", 0))
        if ev["type"] != "TRANSFER":
            return MISSING
        cp = ev["counterparty"]
        if name == "counterparty.is_new":
            return cp.get("first_seen") is None
        if name == "counterparty.first_seen_days":
            if cp.get("first_seen") is None:
                return MISSING
            return (dt.date.fromisoformat(ev["ts"][:10]) - dt.date.fromisoformat(cp["first_seen"])).days
        if name == "counterparty.confirmed_fraud":
            return cp["account_id"] in self.fraud_payees
        if name == "counterparty.mins_since_beneficiary_add":
            last = None
            for e in self.history:
                if e["type"] == "BENEFICIARY_ADD" and jeq(get_path(e, "customer.id"), get_path(ev, "customer.id")) \
                        and jeq(get_path(e, "beneficiary.account_id"), cp["account_id"]):
                    last = e
            if last is None:
                return MISSING
            return (ts_sec(ev["ts"]) - ts_sec(last["ts"])) // 60
        return MISSING

    def resolve(self, name, ev, cache):
        if name in cache:
            return cache[name]
        if name.startswith("event."):
            v = get_path(ev, name[6:])
            if isinstance(v, dict):
                v = MISSING
        elif name in BUILTINS:
            v = self.builtin(name, ev)
        elif name in FEATURES:
            v = compute_feature(FEATURES[name], ev, self.history)
        else:
            v = MISSING
        cache[name] = v
        return v

    def live_rules(self):
        rules = [r for r in self.ruleset["rules"] if r["enabled"]]
        rules.sort(key=lambda r: (r["priority"], r["id"]))
        return rules

    def run_rules(self, ev):
        cache = {}
        res = lambda n: self.resolve(n, ev, cache)
        rules = self.live_rules()
        facts = {}
        for r in rules:
            for n in facts_read(self.compiled[r["id"]]["when"], []):
                if n.startswith("event.") or not is_defined(n):
                    continue
                v = res(n)
                facts[n] = None if v is MISSING else v
        matched = []
        for r in rules:
            c = self.compiled[r["id"]]
            if eval_cond(c["when"], res):
                matched.append((r["id"], c))
                if c["stop"]:
                    break
        if not matched:
            d = self.ruleset["default"]
            return d["decision"], [d["reason"]], [], False, facts
        final = max((c["then"]["decision"] for _, c in matched), key=lambda d: SEVERITY[d])
        reasons = []
        for _, c in matched:
            if c["then"]["decision"] == final and c["then"]["reason"] not in reasons:
                reasons.append(c["then"]["reason"])
        freeze = final == "DECLINE" and any(c["then"]["decision"] == "DECLINE" and c["then"].get("freeze")
                                            for _, c in matched)
        return final, reasons, [rid for rid, _ in matched], freeze, facts

    def process(self, ev):
        body = self._process(ev)
        self.history.append(ev)
        self.events[ev["seq"]] = ev
        self.stored[ev["seq"]] = body
        return body

    def _process(self, ev):
        t = ev["type"]
        if t == "RULES_UPDATE":
            self.ruleset = ev["rules"]
            return dict(ACK)
        if t == "ANALYST_VERDICT":
            self.verdict(ev)
            return dict(ACK)
        if t in MONEY_IN:
            self.avail[ev["account_id"]] += ev["amount"]
            return {"decision": "APPROVE", "reason_codes": ["NONE"], "matched_rules": [], "actions": [],
                    "balance_after": self.avail[ev["account_id"]], "facts": {}}
        if t not in MONEY_OUT:
            return dict(ACK)
        acct, amount = ev["account_id"], ev["amount"]
        if acct in self.frozen:
            return {"decision": "DECLINE", "reason_codes": ["ACCOUNT_FROZEN"], "matched_rules": [], "actions": [],
                    "balance_after": self.avail[acct], "facts": {}}
        if self.avail[acct] < amount:
            return {"decision": "DECLINE", "reason_codes": ["INSUFFICIENT_FUNDS"], "matched_rules": [],
                    "actions": [], "balance_after": self.avail[acct], "facts": {}}
        decision, reasons, matched, freeze, facts = self.run_rules(ev)
        bucket = ev["ts"][:13]
        if decision == "HOLD":
            if self.holds_used.get(bucket, 0) >= self.cap:
                decision, reasons = "APPROVE", ["HOLD_CAPACITY_EXCEEDED"]
            else:
                self.holds_used[bucket] = self.holds_used.get(bucket, 0) + 1
        actions = []
        if decision == "DECLINE" and freeze:
            actions = [{"type": "FREEZE", "account_id": acct}]
            self.frozen.add(acct)
        internal_to = ev["counterparty"]["account_id"] if t == "TRANSFER" and ev.get("rail") == "INTERNAL" else None
        if decision == "APPROVE":
            self.avail[acct] -= amount
            if internal_to in self.avail:
                self.avail[internal_to] += amount
        elif decision == "HOLD":
            self.avail[acct] -= amount
            self.holds[ev["seq"]] = {"account": acct, "amount": amount, "internal_to": internal_to, "open": True}
        return {"decision": decision, "reason_codes": reasons, "matched_rules": matched, "actions": actions,
                "balance_after": self.avail[acct], "facts": facts}

    def verdict(self, ev):
        ref, v = ev["ref_seq"], ev["verdict"]
        h = self.holds.get(ref)
        if h and h["open"] and self.stored.get(ref, {}).get("decision") == "HOLD":
            h["open"] = False
            if v == "FRAUD":
                self.avail[h["account"]] += h["amount"]
            elif h["internal_to"] in self.avail:
                self.avail[h["internal_to"]] += h["amount"]
        target = self.events.get(ref)
        if v == "FRAUD" and target is not None and target["type"] == "TRANSFER":
            self.fraud_payees.add(target["counterparty"]["account_id"])


# ---------- comparison used by the self-check and by run_compare.py ----------
GRADED = ["decision", "reason_codes", "matched_rules", "actions", "balance_after"]


def compare(ev, want_status, want, got_status, got):
    """Returns list of (field, got, want) diffs. Facts compared per defined name only."""
    diffs = []
    if got_status != want_status:
        diffs.append(("status", got_status, want_status))
    if not isinstance(got, dict):
        return diffs + [("body", got, want)]
    for k in GRADED:
        if k == "balance_after" and ev["type"] not in MONEY_IN | MONEY_OUT:
            continue
        if k not in want:
            continue
        if not jeq_deep(got.get(k, "<absent>"), want[k]):
            diffs.append((k, got.get(k, "<absent>"), want[k]))
    wf = want.get("facts") or {}
    gf = got.get("facts") or {}
    for n in wf:
        if not is_defined(n):
            continue
        if n not in gf or not jeq_deep(gf[n], wf[n]):
            diffs.append(("facts." + n, gf.get(n, "<absent>"), wf[n]))
    for n in gf:
        if n not in wf and is_defined(n):
            diffs.append(("facts." + n, gf[n], "<absent>"))
    return diffs


def jeq_deep(a, b):
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(jeq_deep(x, y) for x, y in zip(a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return a.keys() == b.keys() and all(jeq_deep(a[k], b[k]) for k in a)
    return jeq(a, b)


NIGHT0_COMPILED = {
    # R-1 and R-2 ids share the same meaning (Rule Language §1.7 example), so one entry per id suffices.
    "R-ATO-02": {"when": {"all": [
        {"fact": "f.mins_since_sim_swap", "op": "lte", "value": 60},
        {"fact": "counterparty.is_new", "op": "eq", "value": True},
        {"any": [{"fact": "event.amount", "op": "gte", "value": 50000},
                 {"fact": "f.out_count_10m", "op": "gte", "value": 1}]}]},
        "then": {"decision": "DECLINE", "reason": "ACCOUNT_TAKEOVER", "freeze": True}, "stop": True},
    "R-ATO-03": {"when": {"all": [
        {"fact": "f.failed_logins_45m", "op": "gte", "value": 2},
        {"fact": "f.mins_since_sim_swap", "op": "lte", "value": 60}]},
        "then": {"decision": "HOLD", "reason": "ACCOUNT_TAKEOVER", "freeze": False}, "stop": False},
}


def self_check():
    root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    night = json.load(open(os.path.join(root, "docs", "Night_Watch_Night_0.json"), encoding="utf-8"))
    dels = sorted(night["deliveries"], key=lambda d: d["event"]["seq"])
    ref = None
    bad = 0
    for d in dels:
        ev = d["event"]
        if ev["type"] == "SESSION_START":
            ref = RefNight(ev, NIGHT0_COMPILED)
            body = dict(ACK)
        else:
            body = ref.process(ev)
        diffs = compare(ev, d["status"], d["body"], 200, body)
        print(("PASS" if not diffs else "FAIL"), ev["seq"], ev["type"], diffs or "")
        bad += bool(diffs)
    print("Night 0:", "ALL PASS" if not bad else f"{bad} FAIL")
    return bad == 0


if __name__ == "__main__":
    sys.exit(0 if self_check() else 1)
