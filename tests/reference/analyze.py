#!/usr/bin/env python3
"""Group the disagreements of last_run.json by cause, for writing FINDINGS.md.

Usage: python3 tests/reference/analyze.py [tests/reference/last_run.json]
"""
import json
import os
import sys
from collections import defaultdict

here = os.path.dirname(os.path.abspath(__file__))
res = json.load(open(sys.argv[1] if len(sys.argv) > 1 else os.path.join(here, "last_run.json"), encoding="utf-8"))
facts = defaultdict(list)
rules = defaultdict(list)
other = defaultdict(list)
for r in res:
    for d in r["diffs"]:
        for f, got, want in d["diffs"]:
            where = f"{r['night']}#{d['seq']} {d['type']}"
            if f.startswith("facts."):
                facts[f].append((where, got, want))
            elif f == "matched_rules":
                for rid in set(got or []) ^ set(want or []) if isinstance(got, list) else []:
                    rules[r["rule_keys"].get(rid, rid)].append((where, got, want))
            else:
                other[f].append((where, got, want, d["want"].get("matched_rules"), (d["got"] or {}).get("matched_rules")
                                 if isinstance(d["got"], dict) else None))
print("== facts ==")
for k, v in sorted(facts.items(), key=lambda kv: -len(kv[1])):
    print(f"{len(v):4d} {k}  e.g. {v[:3]}")
print("== matched_rules symmetric diff, by bank key ==")
for k, v in sorted(rules.items(), key=lambda kv: -len(kv[1])):
    print(f"{len(v):4d} {k}  e.g. {v[:2]}")
print("== other fields ==")
for k, v in sorted(other.items(), key=lambda kv: -len(kv[1])):
    print(f"{len(v):4d} {k}  e.g. {v[:3]}")
