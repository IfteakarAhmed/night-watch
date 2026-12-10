# Independent verification: findings (10 Dec 2026, about 20:40 BST)

The reference was built from `docs/` only, without reading `src/` or `tests/compiler`. Files:

- `ref_engine.py`: the reference semantics. Its self-check reproduces `Night_Watch_Night_0.json` exactly.
- `rule_bank.py`: 48 desk-style English texts, each with the compiled JSON it should become.
- `gen_nights.py`: the seeded night generator.
- `run_compare.py`: replays the nights against the service and diffs every graded field.
- `analyze.py`: groups the disagreements.

## Runs (Java jar built at f161ba4, all against localhost:8080)

| run | nights | checks | disagree | agree |
|---|---|---|---|---|
| seed 7, **cold process** (first compile of all 48 texts, 10 nights at a time) | 40 | 7419 | 163 | 97.80% |
| seed 7, compile cache warm | 40 | 7419 | 0 | 100.00% |
| seed 8, new events, same texts | 40 | 7733 | 0 | 100.00% |
| seed 9 "hot" (freeze, verdict and capacity-heavy rules; `nights_hot/`) | 40 | 7445 | 0 | 100.00% |
| seed 10 confirmed-fraud payees (`nights_fraud/`) | 20 | 3908 | 0 | 100.00% |

A check is one of: the status, decision, reason_codes, matched_rules, actions, balance_after (money events only), or one facts value. Facts names outside the keyword table are not graded (Problem Statement §8.2).

Coverage across all nights:
- All 49 feature keywords and all 8 built-in facts.
- Window edges: exactly W minutes apart, and W minutes + 1 s.
- INTERNAL transfers, holds followed by FRAUD and LEGIT verdicts, verdicts on non-holds, on future seqs and on non-money events.
- Freezes followed by ACCOUNT_FROZEN, HOLD_CAPACITY_EXCEEDED, and INSUFFICIENT_FUNDS.
- Bangla and Banglish memos; an absent, null or `""` memo.
- A RULES_UPDATE in every night, sometimes with a HOLD default; disabled rules.
- Empty `all` and empty `in`; `not` over `any`; `neq` and `not_in`.
- Typed values ("the number 1", "the string \"7000\"") and plain-word enums ("elderly", "aged 60 or more", "sent by RTGS").
- Two undefined facts: 15-minute failed logins and a risk score.

The cost was about $0.22 of Claude spend for the 48 distinct texts. Later runs reused the cache.

---

## F1. FIXED in 93c023a / 83d80a6. Java bug: the first compile after a cold start took 7–8 s, past the ~6 s wait, so the first events ran with no rules

**Re-verified 10 Dec, 20:55 BST.** Fresh process built from main at 83d80a6, `CLAUDE_EFFORT` unset, seed 7, all 48 texts uncompiled:

| | Before the fix (f161ba4) | After (main at 83d80a6) |
|---|---|---|
| Compiles over 5 s | 3 (7.1–7.8 s) | **0** |
| Slowest compile | 7.8 s | 4.1 s (V02-1, 4 texts) |
| Agreement | 97.80% (163 failed checks) | **100.00%** (7,419 checks) |
| Claude spend | $0.22 | **$0.09** |
| Claude calls OK / failed / HTTP 400 | 19 / 7 / 7+ | 24 / 0 / 0 |
| Gemini or NVIDIA fallbacks | 14 | 0 |
| Slowest single request | 6.00 s | 4.13 s |

The original report follows.

**Marks at stake: high.** Every hidden night brings texts the service has never seen. A missing ruleset hits decisions, matched_rules, reason_codes and every facts value. It then cascades into balance_after and INSUFFICIENT_FUNDS for the rest of that account's night. In the cold run it cost 163 of 7419 checks (2.2%), all in 3 of the first 10 nights (VER-02, VER-05, VER-06).

**Spec.** Rule Language §1.8 says "Compiling counts towards the 8-second limit of that request." It also says "every later answer is graded against the correct rules. A wrong or missing translation therefore costs marks through wrong decisions and wrong facts, on every event it touches."

**Evidence** (from my instance's log, `app2.log`):
1. The first ~10 Claude calls after boot were all rejected with:
   `HTTP 400 … "output_config.effort 'xhigh' is not supported when thinking is disabled on this model. Use effort 'high' or below, or enable thinking."`
2. Three of those calls were retried by `ClaudeClient` ("Claude rejected the full request"). The retries succeeded in 2.2–3.3 s.
3. Seven failed over to Gemini, which returned 503 (high demand), 429 or a timeout. They then went to NVIDIA `nemotron-3.5-bolt-e4b` (3.3–6.6 s).
4. Rulesets V02-1, V05-1 and V06-1 finished compiling in 7.1–7.8 s. The money events waiting on them were answered first with the default: `"explanation": "APPROVE: no rule matched, ruleset default (NONE)."` and `"facts": {}`.

After those first calls, Claude calls go straight through in 1.1–2.3 s. So the penalty is per process start. It is amplified when several nights start at once. A Render free-plan restart, or a redeploy, re-arms it.

**Minimal reproduction:**
1. Start a fresh process.
2. Start about 10 sessions at once, each with a SESSION_START that carries 2–4 never-seen texts.
3. Send each session's first money event right away.

Concrete case, `nights/night_06.json` (VER-06), seq 1–3:
- seq 1, SESSION_START. Rules: R-trmax60, R-emptyall, R-dormant ("Decline it as a dormant reactivation … last active 180 days or more … at least 200 percent of their average monthly outgoing amount"), R-reset. A-062 opens at 60000.
- seq 2, LOGIN by C-062 (`last_active_days` 200, `avg_monthly_out` 5000).
- seq 3, TRANSFER A-062 → X-901, 60000 BEFTN.
  - Expected: `DECLINE ["DORMANT_REACTIVATION"]`, matched `["R-emptyall","R-dormant"]`, `balance_after` 60000, facts `{f.last_reset_method:null, f.mins_since_reset:null, f.tr_max_60m:null, txn.amount_pct_of_monthly_avg:1200}`.
  - Java: `APPROVE ["NONE"]`, matched `[]`, `balance_after` 0, `facts {}`.
  - The rest of VER-06 then disagrees (96 checks), because A-062 is empty.

The same night with a warm cache agrees 100%.

**Suggested direction** (src/ not touched):
- Send a valid `effort` from the first call, or none.
- Let the first rule-engine wait use more of the 8 s budget (the 8 s includes compiling).
- A ruleset compiled by a fallback model stays in the global text cache for the rest of the process. That disagreed nowhere here, but consider re-compiling it with Claude in the background.

## F2. No semantic disagreement found: no Java bug and no LLM mistranslation in the 48 texts

With a warm compile cache, every graded field agreed on 26,505 checks over 140 nights. That covers decisions, reason order, matched order, freezes, balances, and every facts value, including null for missing features.

Facts agreement is a direct check on keyword linking. Every text compiled to exactly the set of defined keywords the reference expects. This includes the look-alike pairs:
- `out_sum_30m` vs `out_sum_30m_inc`
- `payers_60m` vs `senders_to_cp_60m` vs `cp_senders_30m` vs `senders_15m`
- `cash_count_60m` (per customer) vs `cashouts_10m` (per account)
- `card_max_30m` vs `card_max_120m`

Undefined facts behaved as the spec says: 15-minute failed logins and the risk score never matched, and no table value was snapped in.

Operator and value checks are limited: they are only exercised as far as the generated events come near each threshold.

## F3. Reference and generator bugs (fixed)

- **Duplicate rule ids.** `gen_nights.py --keys` with a repeated key built a ruleset with two rules under the same id (R-fraudpayee, one disabled and one enabled). That caused 34 `facts.counterparty.confirmed_fraud` disagreements. The spec rules this input out: Rule Language §1.2 says "id … Unique within the ruleset", and §1.1 says "Rulesets from the grader are always well-formed". Fixed by de-duplicating keys per ruleset. After the fix, the run agrees 100%.
- **Stale jar under a running JVM.** My first app instance was started from `target/app.jar`, which another session rebuilt at 20:28 (commit f161ba4). That JVM then threw `NoClassDefFoundError: ch/qos/logback/classic/spi/ThrowableProxy` and hung requests. This is not a product bug, but anyone running a long-lived local server should run it from a copy of the jar.

## F4. Spec ambiguities: the reference and Java agree, but the spec does not decide them

None of these was ever contradicted. The grader may still see them differently.

1. **Several matched rules.** The reference uses the most severe decision (DECLINE > HOLD > APPROVE). Its reasons are those of the matched rules with that decision, in evaluation order, de-duplicated.
   - Seen, for example, as `HOLD ["SOCIAL_ENGINEERING_SCAM","CARD_TESTING"]`, and as R-emptyall (APPROVE) plus R-dormant (DECLINE) giving `DECLINE`.
   - Problem Statement §8.2 only says reason_codes come "From the matched rules… Order matters."
   - Night 0 never has two matches.
2. **A default decision of HOLD** passes through step 5, so it uses hold capacity. When capacity is used up it becomes `APPROVE ["HOLD_CAPACITY_EXCEEDED"]`. §10.2 step 5 says "The decision is HOLD", without limiting that to a rule's HOLD.
3. **`txn.geo_is_home` on CARD_TXN and BILL_PAY** is missing (null in facts), since those events carry no geo (Rule Language §1.5: "Money-out events that carry a geo; missing on the others").
4. **`counterparty.confirmed_fraud`** is `false`, not missing, on a transfer to a payee that was never confirmed. It is null on non-transfers.

## F5. Messy-delivery round (10 Dec, 21:01 BST): 100% agreement, plus one timing risk

**Setup.** `messy.py` builds one delivery plan per seed-7 base night (plan seed 11, `messy/`). Expected answers come from the reference re-run over each night without its dropped seqs.

**Run.** Fresh instance built from main (code identical to 83d80a6), `CLAUDE_EFFORT` unset, all 48 texts uncompiled. Claude spend $0.093, no compile over 5 s.

**Result.** 40 nights, 1,295 deliveries, every one compared on status and body: **0 disagreements, 100.00%**.

| delivery kind | count | what it checks | spec |
|---|---|---|---|
| dropped seq, successor (`after_drop`) | 47 | the successor waits about gap_timeout_ms, then the night moves on without the dropped seq (it is not in history or the ledger) | PS §6.2 "Gap timeout … 1500 ms in every night" |
| late copy of a dropped seq | 47 | sent ≥ 6.5 s after the gap began (≥ 4 s after give-up) → 409 STALE_SEQ | PS §8.4 "An event arrives after the night has already moved past its seq without it"; §6.2 |
| wave | 609 | up to 30 consecutive seqs at once, shuffled, total spread < 1 s, many money events on one account, some with the RULES_UPDATE inside the wave | PS §6 "The events of a night may not reach you in the order they happened" |
| duplicate of a pending seq, during a gap | 47 | same answer as the original | PS §6 "Answer a duplicate with exactly the response you gave that seq the first time" |
| duplicate of a done seq, during a gap | 47 | stored answer, sent while the night is blocked | same |
| duplicate of a done seq | 30 | stored answer | same |
| duplicate of a pre-update seq, sent after a RULES_UPDATE | 48 | the old answer, not a re-evaluation | same, "even if the rules have changed since" |
| changed payload of a pending seq | 19 | 409 PAYLOAD_MISMATCH | PS §8.4 "A seq you already have arrives with a different payload" |
| changed payload of a done seq | 4 | 409 PAYLOAD_MISMATCH | same |
| invalid, then the valid event with the same seq | 43 | 400 with the right code (MALFORMED_JSON 12, INVALID_FIELD 8, MISSING_FIELD 7, UNKNOWN_ACCOUNT 8, UNKNOWN_SESSION 8). The valid event still gets its normal answer. | PS §8.4 "An invalid event (400) changes no state, is not stored, and does not take its seq's turn" |
| SESSION_START | 40 | ACK | PS §6 |

**Risk (not a disagreement): the 8 s limit is shared by the gap wait and a rules compile.**
- Slowest delivery: 5.19 s, in VER-01 (`messy/night_01.json`, steps 3–4).
  - The RULES_UPDATE (2 new texts, 3.1 s cold compile) was sent inside a wave covering seqs 3–13.
  - Seq 14 was dropped.
  - Seq 15, a TRANSFER, waited the 1.5 s gap timeout and then the rest of that compile.
- Margin left: 2.8 s.
  - Before the F1 fix, a 7–8 s compile in the same spot would have passed 8 s and failed every check of that event.
  - A slow provider at grading time could still do it.
- Minimal reproduction:
  1. RULES_UPDATE at seq u with 4 never-seen texts.
  2. Drop seq u+1.
  3. Send a money event at u+2 right after u.
  4. Its latency is about 1.5 s + the compile time.
- PS §5.1: "No response within 8 seconds: Timeout. Every check on that event fails". RL §1.8: "Compiling counts towards the 8-second limit of that request."

**Checker sanity.** The same `compare()` caught the 163 real disagreements of the F1 cold run. The error checks compare status and `error` code exactly.

## Not covered by this reference

- Non-NFC memo text, amounts above 32 bits, and keys whose JSON types differ between events.
- Several nights sharing one session id, and a dropped RULES_UPDATE or a dropped seq inside a wave. Drops in this round are always followed by a sequential successor.
- Payload mismatch on a seq that was given up (STALE_SEQ vs PAYLOAD_MISMATCH is not settled by the spec), so it is not generated.

## How to re-run

```
python3 tests/reference/ref_engine.py                       # Night 0 self-check
python3 tests/reference/gen_nights.py --seed 7              # writes tests/reference/nights/
python3 tests/reference/run_compare.py --jobs 10            # needs the service on :8080
python3 tests/reference/analyze.py                          # groups diffs from last_run.json
python3 tests/reference/messy.py gen && python3 tests/reference/messy.py run   # messy-delivery round
```
