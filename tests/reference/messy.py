#!/usr/bin/env python3
"""Messy-delivery differential round: drops + late copies, concurrent waves, duplicates, invalid events.

  python3 tests/reference/messy.py gen [--seed 11] [--base tests/reference/nights] [--out tests/reference/messy]
  python3 tests/reference/messy.py run [--url http://localhost:8080] [--dir tests/reference/messy] [--jobs 10]

Plans are built on the seed-7 base nights (only already-known rule texts). Expected answers come from
ref_engine.RefNight re-run over the night WITHOUT the dropped seqs (a dropped seq is given up: never in
history, never in the ledger). Step kinds:
  send  - one request, sequential.             wave - concurrent, shuffled, total spread < 1 s (<=100 ms stagger)
  gap   - the successor of a dropped seq (blocks ~gap_timeout) plus concurrent duplicates sent while it waits
  late  - late copy of a dropped seq, sent >= 6.5 s after its gap step started (give-up + >= 4 s) -> 409 STALE_SEQ
Invalid events carry raw text or a broken copy; expected 400 + code, and the valid event follows.
"""
import argparse
import copy
import datetime as dt
import glob
import json
import os
import random
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from ref_engine import RefNight, ACK, compare, MONEY_IN, MONEY_OUT  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
STRUCTURAL = {"SESSION_START", "RULES_UPDATE", "SESSION_END"}


def later(ts, secs):
    return (dt.datetime.fromisoformat(ts) + dt.timedelta(seconds=secs)).strftime("%Y-%m-%dT%H:%M:%S+06:00")


def dup_of(ev, rng):
    d = copy.deepcopy(ev)
    d["received_at"] = later(ev["ts"], rng.randint(5, 50))
    return d


def mismatch_of(ev):
    d = copy.deepcopy(ev)
    if "amount" in d:
        d["amount"] += 1
    elif "success" in d:
        d["success"] = not d["success"]
    else:
        d["ts"] = later(d["ts"], 1) if False else d["ts"]
        d["extra_marker"] = 1  # unknown fields are ignored -> not a real change; avoid this path
        return None
    return d


def invalid_of(ev, rng):
    """One invalid variant of ev -> (payload_or_raw, code)."""
    kinds = ["malformed", "missing", "wrongtype", "session"]
    if ev["type"] in MONEY_IN | MONEY_OUT:
        kinds.append("account")
    k = rng.choice(kinds)
    if k == "malformed":
        return {"raw": '{"session_id": "x", "seq": %d, "type": ' % ev["seq"]}, "MALFORMED_JSON"
    d = copy.deepcopy(ev)
    if k == "missing":
        if "customer" in d:
            del d["customer"]
        elif ev["type"] == "ANALYST_VERDICT":
            d["verdict"] = None
        else:
            del d["ts"]
        return {"event": d}, "MISSING_FIELD"
    if k == "wrongtype":
        if "amount" in d:
            d["amount"] = str(d["amount"])
        elif "success" in d:
            d["success"] = "false"
        else:
            d["ts"] = d["ts"].replace("+06:00", "Z")
        return {"event": d}, "INVALID_FIELD"
    if k == "session":
        d["session_id"] = "NOSUCH-" + d["session_id"]
        return {"event": d}, "UNKNOWN_SESSION"
    d["account_id"] = "A-999"
    return {"event": d}, "UNKNOWN_ACCOUNT"


def gen_plan(night, rng):
    dels = night["deliveries"]
    events = [d["event"] for d in dels]
    n = len(events)
    cand = [e["seq"] for e in events if e["type"] not in STRUCTURAL and 3 <= e["seq"] <= n - 2]
    drops = set()
    for s in rng.sample(cand, min(len(cand), rng.choice([1, 1, 2]))):
        if s - 1 not in drops and s + 1 not in drops:
            drops.add(s)
    ref = RefNight(events[0], night["compiled"])
    expect = {1: dict(ACK)}
    for e in events[1:]:
        if e["seq"] not in drops:
            expect[e["seq"]] = ref.process(e)
    by_seq = {e["seq"]: e for e in events}
    update_seq = next((e["seq"] for e in events if e["type"] == "RULES_UPDATE"), None)
    steps = [{"op": "send", "tag": "start", "event": events[0], "status": 200, "body": dict(ACK)}]
    done = []
    gap_ids = {}
    s = 2
    while s <= n:
        if s in drops:
            s += 1
            continue
        ev = by_seq[s]
        if s == n:  # late copies right before SESSION_END
            for d in sorted(drops):
                steps.append({"op": "late", "tag": "late_copy", "after_gap": gap_ids[d], "event": by_seq[d],
                              "status": 409, "body": {"error": "STALE_SEQ"}})
        if s - 1 in drops:
            dups = [{"tag": "dup_pending", "event": dup_of(ev, rng), "status": 200, "body": expect[s]}]
            if done:
                o = rng.choice(done)
                dups.append({"tag": "dup_done_during_gap", "event": dup_of(by_seq[o], rng), "status": 200,
                             "body": expect[o]})
            m = mismatch_of(ev)
            if m is not None and rng.random() < 0.5:
                dups.append({"tag": "mismatch_pending", "event": m, "status": 409, "body": {"error": "PAYLOAD_MISMATCH"}})
            gap_ids[s - 1] = len(steps)
            steps.append({"op": "gap", "tag": "after_drop", "event": ev, "status": 200, "body": expect[s], "dups": dups})
            done.append(s)
            s += 1
            continue
        if rng.random() < 0.15:
            payload, code = invalid_of(ev, rng)
            steps.append(dict(op="send", tag="invalid_" + code, status=400, body={"error": code}, **payload))
        if s < n and rng.random() < 0.3:
            size = rng.randint(3, 30)
            group = []
            while s <= n - 1 and len(group) < size and s not in drops and (s - 1) not in drops:
                group.append(s)
                s += 1
            if len(group) >= 2:
                items = [{"tag": "wave", "event": by_seq[q], "status": 200, "body": expect[q]} for q in group]
                rng.shuffle(items)
                steps.append({"op": "wave", "tag": "wave", "items": items})
                done.extend(group)
                continue
            s = group[0]
        steps.append({"op": "send", "tag": "inorder", "event": ev, "status": 200, "body": expect[s]})
        done.append(s)
        s += 1
        if done and rng.random() < 0.12:
            o = rng.choice(done)
            tag = "dup_done_after_update" if update_seq and o < update_seq < s else "dup_done"
            steps.append({"op": "send", "tag": tag, "event": dup_of(by_seq[o], rng), "status": 200, "body": expect[o]})
        if done and rng.random() < 0.06:
            o = rng.choice(done)
            m = mismatch_of(by_seq[o])
            if m is not None:
                steps.append({"op": "send", "tag": "mismatch_done", "event": m, "status": 409,
                              "body": {"error": "PAYLOAD_MISMATCH"}})
    # guarantee one duplicate of a pre-update event sent after the update
    if update_seq:
        pre = [q for q in done if q < update_seq and by_seq[q]["type"] in MONEY_OUT]
        if pre:
            o = pre[-1]
            steps.insert(len(steps) - 1, {"op": "send", "tag": "dup_done_after_update",
                                          "event": dup_of(by_seq[o], rng), "status": 200, "body": expect[o]})
    return {"night": night["night"], "drops": sorted(drops), "rule_keys": night["rule_keys"], "steps": steps}


# ---------------- runner ----------------
def post(url, payload_text):
    req = urllib_request(url, payload_text)
    t0 = time.time()
    try:
        with __import__("urllib.request").request.urlopen(req, timeout=12) as r:
            st, body = r.status, r.read().decode("utf-8")
    except __import__("urllib.error").error.HTTPError as e:
        st, body = e.code, e.read().decode("utf-8")
    except Exception as e:
        return -1, {"error": repr(e)}, time.time() - t0
    try:
        return st, json.loads(body), time.time() - t0
    except ValueError:
        return st, body, time.time() - t0


def urllib_request(url, text):
    import urllib.request
    return urllib.request.Request(url + "/decide", data=text.encode("utf-8"), headers={"Content-Type": "application/json"})


def check(item, st, got):
    want = item["body"]
    if "error" in want:
        diffs = [] if st == item["status"] and isinstance(got, dict) and got.get("error") == want["error"] and len(got) >= 1 \
            else [("status/error", (st, got if not isinstance(got, dict) else got.get("error", got)), (item["status"], want["error"]))]
        return diffs
    return compare(item["event"], item["status"], want, st, got)


def run_plan(url, path, suffix):
    plan = json.load(open(path, encoding="utf-8"))
    res = {"night": plan["night"], "drops": plan["drops"], "deliveries": 0, "bad_deliveries": 0, "diffs": [],
           "by_tag": {}, "max_latency": 0.0}
    gap_start = {}
    lock = threading.Lock()

    def one(item, step_idx):
        if "raw" in item:
            text = item["raw"]
        else:
            ev = dict(item["event"])
            ev["session_id"] = ev["session_id"] + suffix
            text = json.dumps(ev, ensure_ascii=False)
        st, got, lat = post(url, text)
        diffs = check(item, st, got)
        with lock:
            res["deliveries"] += 1
            res["max_latency"] = max(res["max_latency"], lat)
            t = res["by_tag"].setdefault(item["tag"], [0, 0])
            t[0] += 1
            if diffs:
                t[1] += 1
                res["bad_deliveries"] += 1
                res["diffs"].append({"step": step_idx, "tag": item["tag"],
                                     "seq": (item.get("event") or {}).get("seq"), "diffs": diffs,
                                     "want": item["body"], "got": got, "latency": round(lat, 2)})

    for i, step in enumerate(plan["steps"]):
        op = step["op"]
        if op == "send":
            one(step, i)
        elif op == "wave":
            items = step["items"]
            stagger = min(0.1, 0.9 / max(1, len(items)))
            ths = []
            for it in items:
                th = threading.Thread(target=one, args=(it, i))
                th.start()
                ths.append(th)
                time.sleep(stagger)
            for th in ths:
                th.join()
        elif op == "gap":
            gap_start[i] = time.time()
            main = threading.Thread(target=one, args=(step, i))
            main.start()
            time.sleep(0.3)
            ths = [threading.Thread(target=one, args=(d, i)) for d in step["dups"]]
            for th in ths:
                th.start()
                time.sleep(0.05)
            for th in ths + [main]:
                th.join()
        elif op == "late":
            wait = gap_start[step["after_gap"]] + 6.5 - time.time()
            if wait > 0:
                time.sleep(wait)
            one(step, i)
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["gen", "run"])
    ap.add_argument("--seed", type=int, default=11)
    ap.add_argument("--base", default=os.path.join(HERE, "nights"))
    ap.add_argument("--dir", default=os.path.join(HERE, "messy"))
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--jobs", type=int, default=10)
    ap.add_argument("--out", default=os.path.join(HERE, "last_messy_run.json"))
    a = ap.parse_args()
    if a.cmd == "gen":
        os.makedirs(a.dir, exist_ok=True)
        tags = {}
        for p in sorted(glob.glob(os.path.join(a.base, "night_*.json"))):
            night = json.load(open(p, encoding="utf-8"))
            plan = gen_plan(night, random.Random(a.seed * 1000 + int(night["night"][-2:])))
            for st in plan["steps"]:
                for it in st.get("items", []) + st.get("dups", []) + [st]:
                    if "status" in it:
                        tags[it["tag"]] = tags.get(it["tag"], 0) + 1
            json.dump(plan, open(os.path.join(a.dir, os.path.basename(p)), "w", encoding="utf-8"),
                      ensure_ascii=False, indent=1)
        print("deliveries planned by tag:", dict(sorted(tags.items())), "total", sum(tags.values()))
        return
    suffix = "-" + uuid.uuid4().hex[:6]
    paths = sorted(glob.glob(os.path.join(a.dir, "night_*.json")))
    with ThreadPoolExecutor(a.jobs) as ex:
        results = list(ex.map(lambda p: run_plan(a.url, p, suffix), paths))
    total = sum(r["deliveries"] for r in results)
    bad = sum(r["bad_deliveries"] for r in results)
    print(f"nights {len(results)}  deliveries {total}  disagreeing {bad}  agree {100.0 * (total - bad) / max(1, total):.2f}%")
    print("max latency %.2fs" % max(r["max_latency"] for r in results))
    agg = {}
    for r in results:
        for t, (c, b) in r["by_tag"].items():
            agg.setdefault(t, [0, 0])
            agg[t][0] += c
            agg[t][1] += b
    for t, (c, b) in sorted(agg.items()):
        print(f"  {t:24s} {c:5d} deliveries  {b:4d} disagree")
    json.dump(results, open(a.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
