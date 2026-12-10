#!/usr/bin/env python3
"""Replay a Night Watch night file against a running service and diff every answer.

Usage: python3 tests/replay_night0.py [--url http://localhost:8080] [--file docs/Night_Watch_Night_0.json]
                                      [--keep-session]
Deliveries are sent in file order; a run of "ooo" deliveries is sent concurrently in the order of the
next wave (waves[].order) with a ~50 ms stagger. Status and body are compared field by field;
"explanation" is ignored. By default session_id gets a random suffix so every run is a fresh night.
Stdlib only. Exit code 0 = all PASS.
"""
import argparse
import json
import threading
import time
import urllib.error
import urllib.request
import uuid


def post(url, event):
    data = json.dumps(event, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url + "/decide", data=data, headers={"Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            status, body = r.status, r.read().decode("utf-8")
    except urllib.error.HTTPError as e:
        status, body = e.code, e.read().decode("utf-8")
    return status, body, time.time() - t0


def compare(delivery, status, body):
    """Returns a list of differences (empty = PASS)."""
    diffs = []
    if status != delivery["status"]:
        diffs.append(f"status {status} != expected {delivery['status']}")
    try:
        got = json.loads(body)
    except ValueError:
        return diffs + [f"body is not JSON: {body!r}"]
    want = dict(delivery["body"])
    got.pop("explanation", None)
    want.pop("explanation", None)
    for k in sorted(set(want) | set(got)):
        if k == "facts" and isinstance(want.get(k), dict) and isinstance(got.get(k), dict):
            for f in sorted(set(want[k]) | set(got[k])):
                if want[k].get(f, "<absent>") != got[k].get(f, "<absent>") or type(want[k].get(f)) != type(got[k].get(f)):
                    diffs.append(f"facts.{f}: got {got[k].get(f, '<absent>')!r} expected {want[k].get(f, '<absent>')!r}")
        elif want.get(k, "<absent>") != got.get(k, "<absent>"):
            diffs.append(f"{k}: got {got.get(k, '<absent>')!r} expected {want.get(k, '<absent>')!r}")
    return diffs


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--file", default="docs/Night_Watch_Night_0.json")
    ap.add_argument("--keep-session", action="store_true", help="do not rename session_id")
    args = ap.parse_args()

    night = json.load(open(args.file, encoding="utf-8"))
    deliveries = night["deliveries"]
    suffix = "" if args.keep_session else "-" + uuid.uuid4().hex[:8]
    for d in deliveries:
        d["event"]["session_id"] = d["event"]["session_id"] + suffix

    results = []  # (delivery, status, body, seconds)
    waves = iter(night.get("waves", []))
    i = 0
    while i < len(deliveries):
        d = deliveries[i]
        if d.get("wave") != "ooo":
            results.append((d, *post(args.url, d["event"])))
            i += 1
            continue
        block = []
        while i < len(deliveries) and deliveries[i].get("wave") == "ooo":
            block.append(deliveries[i])
            i += 1
        order = next(waves)["order"]
        by_seq = {}
        for b in block:
            by_seq.setdefault(b["event"]["seq"], []).append(b)
        sent, out, threads = [], {}, []
        for n, s in enumerate(order):
            b = by_seq[s].pop(0)
            sent.append(b)
            t = threading.Thread(target=lambda b=b, n=n: out.__setitem__(n, post(args.url, b["event"])))
            t.start()
            threads.append(t)
            time.sleep(0.05)
        for t in threads:
            t.join()
        results.extend((b, *out[n]) for n, b in enumerate(sent))

    failed = 0
    for d, status, body, secs in sorted(results, key=lambda r: r[0]["event"]["seq"]):
        e = d["event"]
        diffs = compare(d, status, body)
        tag = "PASS" if not diffs else "FAIL"
        failed += bool(diffs)
        print(f"{tag} seq {e['seq']:>3} {e['type']:<16} {status} {secs*1000:6.0f} ms")
        for x in diffs:
            print("      " + x)
    lat = sorted(r[3] for r in results)
    pct = lambda q: lat[min(len(lat) - 1, int(q * len(lat)))] * 1000
    print(f"latency p50 {pct(0.5):.0f} ms, p95 {pct(0.95):.0f} ms, max {lat[-1] * 1000:.0f} ms; "
          f"over 3 s: {sum(1 for x in lat if x >= 3)}")
    print(f"{len(results) - failed}/{len(results)} passed")
    raise SystemExit(1 if failed else 0)


if __name__ == "__main__":
    main()
