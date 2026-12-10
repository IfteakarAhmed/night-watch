# CLAUDE.md — Night Watch (RUET Byte City AI Hackathon, Mission 01)

HARD DEADLINE: submissions lock 10 Dec 2026, 22:00 BST. Ship working code early, improve after.
Goal: maximum automated-grader score. Every field of every response is a graded check.

Source of truth (read the relevant section before coding each part; if this file conflicts with them, THE SPEC WINS):
- docs/Night_Watch_Problem_Statement.pdf  (API, schemas, pipeline §10, scoring)
- docs/Night_Watch_Rule_Language.pdf      (rule language §1, desk conventions §1.7, keyword table §2)
- docs/Night_Watch_Night_0.json           (one practice night with exact expected responses)
- docs/Byte-City-Rulebook.pdf             (competition rules)

## Working style (time is the scarcest resource)
- Do not ask me questions mid-task. When something is unclear, follow this file, then the spec, then pick the most literal reading and note it in README "Assumptions". Keep going.
- Work in small verified steps: write code -> `mvn -q -DskipTests package` -> run focused tests -> fix -> commit. Never leave the build broken.
- Use parallel subagents for independent pieces (e.g. validator tables, feature catalog, test files) when it saves time.
- End each task with a 5-line report: done / tests passing / known gaps / commit hash. No long summaries.
- Time checkpoints (BST): if it is past 21:20, stop adding features — only fix, verify, deploy, document.

## Shared contracts (created in Prompt 0, used by every later prompt — do not change signatures casually)
- `rule.model`: `Condition` (sealed: Leaf{fact, op, value(JsonNode)}, All{list}, Any{list}, Not{child}), `Outcome{decision, reason, freeze}`, `CompiledRule{id, priority, enabled, when, then, stop}`, `CompiledRuleset{version, defaultDecision, defaultReason, rules}`; plus `CompiledRuleJson` to parse/print the Rule Language §1.1 JSON form.
- `rule.RuleCompiler`: `CompletableFuture<CompiledRuleset> compile(JsonNode rulesetJson)`. A `StubRuleCompiler` (default-only ruleset) exists until the LLM compiler is ready; switch via Spring profile/bean.
- `rule.RuleEngine`: `RuleResult evaluate(CompiledRuleset rs, FactResolver facts)` -> {decision, reasonCodes, matchedRules, freeze, factsMap}.
- `feature.FactResolver`: `Optional<JsonNode> get(String factName)` for event.*, built-ins and f.* (empty = missing).

## Non-negotiables
- Java 21, Spring Boot 3.x, Maven, one module. `spring.threads.virtual.enabled=true`. `server.port=${PORT:8080}`.
- ONE process, in-memory state, no DB. Never run multiple workers/instances.
- GET /health -> 200 {"status":"ok"}. POST /decide -> one JSON response. Never return 5xx: catch everything.
- Every /decide answered in < 8 s (aim < 3 s).
- Secrets only from env: ANTHROPIC_API_KEY, GEMINI_API_KEY, NVIDIA_API_KEY (+ optional GEMINI_MODEL, NVIDIA_MODEL, CLAUDE_MODEL). Never commit keys. `.env` in .gitignore.
- NO hardcoded Night 0 answers, rule texts or rule ids in production code. Generic logic only (rulebook: faked outputs = disqualification).
- Do NOT add fraud logic of your own. Enforce the rule text exactly, even if it looks wrong.
- Commit after every working phase with a clear message.

## Package layout (com.nightwatch)
controller/ (DecideController reads body as String; HealthController)
validate/   EventValidator
session/    SessionRegistry, Session
order/      Sequencer (pending futures, gap timer)
ledger/     Ledger (balances, holds, frozen, hold capacity per hour, confirmed-fraud payees)
feature/    FeatureSpec, FeatureCatalog, FeatureEngine, BuiltinFacts
rule/       CompiledRule/Condition model, Evaluator, RuleEngine, RuleCompiler (+ LlmClient impls), CompileCache
pipeline/   DecisionPipeline
Keep classes small and readable — every team member must be able to explain the code.

## 1. Parsing & validation (spec §7, §8.4)
- Body as String -> Jackson `readTree` with USE_BIG_INTEGER_FOR_INTS and FAIL_ON_TRAILING_TOKENS. Parse error or not an object -> 400 MALFORMED_JSON.
- Use JsonNode type checks, never auto-binding: integer = `isIntegralNumber()` (15000.0 is INVALID, true is INVALID), boolean = `isBoolean()`, string = `isTextual()`.
- Check order: MALFORMED_JSON -> envelope (session_id string, seq integer >= 1, type string, ts, received_at) MISSING_FIELD/INVALID_FIELD -> UNKNOWN_TYPE -> UNKNOWN_SESSION (non-SESSION_START with no session) -> type fields MISSING_FIELD/INVALID_FIELD -> UNKNOWN_ACCOUNT -> seq checks.
- MISSING_FIELD = absent OR null. Exceptions: `memo` may be absent/null (if present non-null it must be a string); `counterparty.first_seen` KEY must exist, value null or "YYYY-MM-DD" valid date.
- Timestamps: regex `^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\+06:00$` AND a real date-time, else INVALID_FIELD.
- Required fields per type: copy table §7.3 exactly. Validate customer block (§7.5: id, segment enum, age_band enum, account_age_days int, last_active_days int, avg_monthly_out int >= 0, home_geo string), counterparty/beneficiary/merchant blocks (§7.6), enums: rail {NPSB,BEFTN,RTGS,INTERNAL}, entry_mode {ONLINE,POS}, verdict {FRAUD,LEGIT}, segment, age_band. amount: integer > 0. ref_seq: integer.
- UNKNOWN_ACCOUNT: money event account_id not in config.accounts, or INTERNAL transfer whose counterparty.account_id is not in config.accounts.
- Unknown extra fields: ignore. A 400 event changes NO state, is not stored, does NOT take its seq's turn.
- Error body: {"error":"<CODE>"} with status 400 or 409.

## 2. Sequencing, duplicates, idempotency (spec §6, §8.4)
- SESSION_START (seq 1) is sent alone; creates the session (accounts, opening balances, hold capacity, gap timeout, ruleset), answers ACK, nextSeq = 2.
- Session state: lock, nextSeq, pending: Map<seq, Pending{payload, CompletableFuture<Resp>}>, done: Map<seq, Stored{payload, status, body}>, givenUp: Set<seq>.
- Payload equality = JsonNode.equals after REMOVING `received_at` (re-deliveries may carry a different receive time).
- Valid event with seq s:
  - s in done -> same payload: return stored status+body (even if rules changed). Different -> 409 PAYLOAD_MISMATCH.
  - s in pending -> same payload: wait on the same future. Different -> 409 PAYLOAD_MISMATCH.
  - s in givenUp, or s < nextSeq and not done -> 409 STALE_SEQ.
  - else put in pending, drain().
- drain(): while pending contains nextSeq -> process it through the pipeline, store in done, complete its future, nextSeq++.
- Gap timer: when pending is non-empty but nextSeq is missing, start a timer for gap_timeout_ms (1500) from the moment the gap is first observed. When it fires and nextSeq is still missing: givenUp.add(nextSeq), nextSeq++, drain(), restart the timer if still blocked. (A late copy arrives >= 4 s after give-up -> STALE_SEQ.)
- Request thread waits on its future with a timeout of ~7.5 s.
- Sessions are fully isolated; different sessions run concurrently.

## 3. Pipeline & ledger (spec §10) — exact order
Money-in: SALARY_CREDIT, REMITTANCE_IN. Money-out: TRANSFER, MFS_CASHOUT, CARD_TXN, BILL_PAY. Everything else is non-money -> exactly {"decision":"ACK","reason_codes":["NONE"],"matched_rules":[],"actions":[]}.
1. Money-in: credit (even into a frozen account), APPROVE ["NONE"], matched [], actions [], balance_after, no rules.
2. account frozen -> DECLINE ["ACCOUNT_FROZEN"], matched [], actions [].
3. available < amount -> DECLINE ["INSUFFICIENT_FUNDS"], matched [], actions [].
4. Rule engine (section 5).
5. decision HOLD and holdsUsed[hourBucket] >= hold_capacity_per_hour -> APPROVE, reason_codes ["HOLD_CAPACITY_EXCEEDED"], matched_rules unchanged, facts kept. hourBucket = date+hour of the EVENT's ts (Dhaka). Only final HOLDs consume capacity; capacity never returns within the hour.
6. Final DECLINE and any matched DECLINE rule has freeze=true -> actions [{"type":"FREEZE","account_id":acct}], account frozen for the rest of the night. Else [].
7. Apply: APPROVE debits (INTERNAL: credit receiving A- account immediately). HOLD reserves (available -= amount; remember hold{seq, account, amount, rail, receiver}). DECLINE changes nothing. Set balance_after = available balance of account_id after this event. Store under seq.
- Money responses always include balance_after and a non-empty "explanation" string (not graded). Responses that reached the rule engine include "facts"; others "facts": {}.
- ANALYST_VERDICT (ACK always): if ref_seq's stored decision is HOLD and the hold is open: FRAUD -> release (available += amount); LEGIT -> capture (stays debited; INTERNAL credits receiver). Otherwise no money effect (not a hold, already resolved, never processed, given up, future, non-money). FRAUD on a processed TRANSFER (whatever its decision) -> add its counterparty.account_id to confirmedFraudPayees. Repeats change nothing.

## 4. Facts & features (Rule Language §1.5, §1.6, §2) — 18 marks, be exact
History = every valid, non-duplicate event already processed in this night, in seq order, WHATEVER decision it got (declined/frozen/insufficient still count; non-money events count). Never includes the current event except where the row says "current counts".
- Window "W minutes before": past ts in [t-W*60s, t] inclusive. "Minutes since" = floor((t - ts_last)/60s).
- Key match: past event counts only if its value at the key equals the current event's (JSON equality, types must match). Current event has no value at the key -> feature is MISSING (null), even for counts. Past event with no value at key never counts.
- Current event "counts if it qualifies" = its type is listed and it passes the filter.
- LAST_FIELD: take the latest qualifying earlier event; if it lacks the field -> missing (do NOT fall back to older ones).
- SUM skips events without amount. DISTINCT counts distinct present values (values of different JSON types differ).
- Features are computed only for events that reach the rule engine.
OUT4 = TRANSFER, MFS_CASHOUT, CARD_TXN, BILL_PAY. Keys: acct=account_id, cust=customer.id, card=card_id, dev=device_id, cp=counterparty.account_id.

| keyword | types | key | window | filter | agg | current counts | empty |
|---|---|---|---|---|---|---|---|
| f.agents_90m | MFS_CASHOUT | acct | 90 | - | DISTINCT agent_id | yes | 0 |
| f.bills_20m | BILL_PAY | acct | 20 | - | COUNT | no | 0 |
| f.card_30m | CARD_TXN | card | 30 | - | COUNT | no | 0 |
| f.card_cnt_5m | CARD_TXN | card | 5 | - | COUNT | no | 0 |
| f.card_count_10m | CARD_TXN | card | 10 | - | COUNT | no | 0 |
| f.card_max_120m | CARD_TXN | card | 120 | - | MAX amount | yes | missing |
| f.card_max_30m | CARD_TXN | card | 30 | - | MAX amount | no | missing |
| f.card_txn_15m | CARD_TXN | card | 15 | - | COUNT | no | 0 |
| f.cash_count_60m | MFS_CASHOUT | cust | 60 | - | COUNT | no | 0 |
| f.cash_max_45m | MFS_CASHOUT | acct | 45 | - | MAX amount | no | missing |
| f.cashouts_10m | MFS_CASHOUT | acct | 10 | - | COUNT | no | 0 |
| f.cp_senders_30m | TRANSFER | cp | 30 | - | DISTINCT account_id | yes | 0 |
| f.cust_amt_60m | TRANSFER, LOGIN | cust | 60 | - | SUM amount | no | 0 |
| f.dev_big_60m | TRANSFER, MFS_CASHOUT | dev | 60 | amount >= 10000 | COUNT | no | 0 |
| f.dev_fail_30m | LOGIN | dev | 30 | success == false | COUNT | no | 0 |
| f.dev_people_60m | LOGIN, TRANSFER | dev | 60 | - | DISTINCT customer.id | no | 0 |
| f.devices_60m | LOGIN | cust | 60 | - | DISTINCT device_id | no | 0 |
| f.failed_25m | LOGIN | cust | 25 | success == false | COUNT | no | 0 |
| f.failed_logins_{20,30,45,60}m | LOGIN | cust | N | success == false | COUNT | no | 0 |
| f.last_memo | TRANSFER | acct | all | - | LAST memo | no | missing |
| f.last_out_memo | TRANSFER, MFS_CASHOUT | acct | all | - | LAST memo | no | missing |
| f.last_reset_method | PASSWORD_RESET | cust | all | - | LAST method | no | missing |
| f.mins_since_device_change | DEVICE_CHANGE | cust | all | - | MINS_SINCE | no | missing |
| f.mins_since_fail | LOGIN | cust | all | success == false | MINS_SINCE | no | missing |
| f.mins_since_login | LOGIN | cust | all | success == true | MINS_SINCE | no | missing |
| f.mins_since_out | OUT4 | acct | all | - | MINS_SINCE | no | missing |
| f.mins_since_reset | PASSWORD_RESET | cust | all | - | MINS_SINCE | no | missing |
| f.mins_since_sim_swap | SIM_SWAP | cust | all | - | MINS_SINCE | no | missing |
| f.new_device | DEVICE_CHANGE | cust | all | - | LAST new_device_id | no | missing |
| f.out_cnt_60m | OUT4 | acct | 60 | - | COUNT | no | 0 |
| f.out_count_{10,15,20,25,30}m | OUT4 | acct | N | - | COUNT | no | 0 |
| f.out_new_sum_90m | TRANSFER | acct | 90 | counterparty.first_seen missing/null | SUM amount | no | 0 |
| f.out_sum_30m_inc | OUT4 | acct | 30 | - | SUM amount | yes | 0 |
| f.out_sum_{15,30,60,90}m | OUT4 | acct | N | - | SUM amount | no | 0 |
| f.payers_60m | TRANSFER | cp | 60 | - | DISTINCT account_id | no | 0 |
| f.senders_15m | TRANSFER | cp | 15 | - | DISTINCT account_id | yes | 0 |
| f.senders_to_cp_60m | TRANSFER | cp | 60 | - | DISTINCT account_id | yes | 0 |
| f.small_card_10m | CARD_TXN | card | 10 | amount <= 100 | COUNT | no | 0 |
| f.tr_max_60m | TRANSFER | acct | 60 | - | MAX amount | no | missing |
Implement as ONE generic engine driven by this table (data, not 40 hand-written methods). Any other f.* name (e.g. f.failed_logins_15m) is undefined -> missing. Never compute undefined features.

Built-in facts (money-out events only):
- account.balance: available balance just before this event.
- txn.hour: hour 0-23 of ts (already +06:00).
- txn.geo_is_home: geo == customer.home_geo exactly; only events that carry geo (TRANSFER, MFS_CASHOUT); else missing.
- txn.amount_pct_of_monthly_avg: floor(amount*100 / max(1, avg_monthly_out)).
- counterparty.is_new (first_seen == null), counterparty.first_seen_days (calendar days from first_seen date to ts date; missing if null), counterparty.confirmed_fraud (boolean, payee in confirmedFraudPayees), counterparty.mins_since_beneficiary_add (floor minutes since the latest earlier BENEFICIARY_ADD of the same customer.id with beneficiary.account_id == counterparty.account_id; missing if never). All four: TRANSFER only, missing otherwise.
- event.<dotted.path>: any field of the current event; absent or null -> missing; "" is present; arrays not addressable.

Response "facts": the value of EVERY feature and built-in fact read by ANY enabled rule of the live ruleset (even rules after a stop / not reached), null when missing. Do NOT include event.* names or disabled rules' facts. Undefined names: omit.

## 5. Rule engine (Rule Language §1.1–1.4)
- Ruleset in force = SESSION_START's or the latest RULES_UPDATE before this seq.
- Enabled rules sorted by priority asc, then id by codepoint asc. For each: if `when` true -> append id to matched_rules; if stop -> break.
- No match -> decision = default.decision, reason_codes = [default.reason], matched_rules [].
- Matches -> ASSUMPTION (not stated in spec; keep in ONE configurable method `combine()`): final decision = most severe matched (DECLINE > HOLD > APPROVE); reason_codes = reasons of matched rules whose decision equals the final decision, in evaluation order, de-duplicated.
- Conditions: all (empty = true), any (empty = false), not. Every leaf is strictly true/false, never throws.
- Leaf: fact missing/null -> false for EVERY op (including neq, not_in) except is_missing -> true. eq/neq need same JSON type (boolean is not number). gt/gte/lt/lte need both numbers (use BigInteger/long). in/not_in: element of different type never equals; empty in = false, empty not_in = true. contains_any: fact must be a string; NFC-normalize + lowercase(Locale.ROOT) both sides; substring; empty list = false; "" element matches any present string.

## 6. Rule compiler (LLM) — translation quality = 40+ marks
- SESSION_START / RULES_UPDATE: answer ACK IMMEDIATELY, compile in background (CompletableFuture). The next event that reaches the rule engine waits for it (<= ~6 s). Never return 422 (it is never the expected answer). On total failure: RULES_UPDATE keeps the previous ruleset; SESSION_START uses default only.
- Cache by sha256(rule text) in a global ConcurrentHashMap<String, CompletableFuture<CompiledRule>> so identical texts across nights compile once and always compile the same.
- One LLM call per ruleset with all uncached texts; output JSON array [{ "key": <index>, "when": cond, "then": {"decision","reason","freeze"}, "stop": bool }]. id/priority/enabled come from JSON, never from the LLM.
- Providers in order: Claude (CLAUDE_MODEL default "claude-sonnet-5-5", temperature 0, system prompt with cache_control {"type":"ephemeral"}) -> Gemini (GEMINI_MODEL) -> NVIDIA NIM (OpenAI-compatible https://integrate.api.nvidia.com/v1/chat/completions, NVIDIA_MODEL). Per-call timeout ~5 s. Budget guard: track Claude token spend; above $1.80 skip Claude.
- Validate output strictly (ops, decision/reason enums, freeze only on DECLINE, depth <= 5, value types per op). Invalid -> retry once with the validation error, then next provider.
- System prompt (src/main/resources/compiler_prompt.txt) must contain: the full Rule Language §1 text incl. §1.7 conventions and the FULL keyword table §2, the Night 0 R-1/R-2 texts with their compiled JSON as examples, and these rules:
  * Output only the condition the text says. Map each phrase to exactly ONE keyword by meaning. "it's a transfer to a payee they have never paid before" is counterparty.is_new eq true ONLY (no extra event.type check) — see Night 0.
  * Boundaries: "X or more"/"at least X" gte; "X or less"/"no more than X" lte; "more than X" gt; "less than X" lt.
  * "is one of"/"is none of" -> in/not_in with every element in order; "is not equal to"/"is something other than" -> neq; "it is not the case that ..." -> not over that group; "is missing or null" -> is_missing; "contains any of these, ignoring case" -> contains_any.
  * Types: booleans true/false; quoted values are strings exactly as quoted (case, spaces, Bangla kept); digits are integers; "the number 1" -> 1 (number), "the string \"7000\"" -> "7000" (string) even if the fact holds another type. Plain-word enums -> exact enum value ("elderly customers" -> "ELDERLY", "aged 60 or more" -> "60+", "sent by RTGS" -> rail "RTGS").
  * Empty lists/groups said explicitly -> empty arrays.
  * If the text refers to something the keyword table does NOT define (a score, an undefined window like 15-minute failed logins), emit a plausible non-table name like "f.failed_logins_15m" — never snap to the nearest defined window.
  * Window + "current event also counts" vs "does not count" distinguishes look-alike features (e.g. out_sum_30m vs out_sum_30m_inc). Same window but different key/type = different feature (cash_count_60m is per customer, cashouts_10m per account).
  * freeze only when "freeze the account" is said; stop true for "don't check any further rules", false for "keep checking the rest".

## 7. Testing
- `tests/replay_night0.py` (or a JUnit test): send Night 0 deliveries in file order; for "ooo" waves send the block concurrently with ~50 ms stagger; compare status and body field by field (ignore "explanation"). Must be 100% before submitting.
- Unit tests: feature windows/boundaries/missing keys, evaluator type strictness, gap timeout -> STALE_SEQ, duplicates, PAYLOAD_MISMATCH, rush of 30 concurrent same-account events (balance never negative), hold capacity, freeze, verdict release/capture.
- Compiler tests: 15+ tricky texts written in desk style (all ops, nesting, not, types, undefined facts) with expected JSON.

## 8. Deploy
- Multi-stage Dockerfile: maven:3.9-eclipse-temurin-21 build -> eclipse-temurin:21-jre run. JAVA_OPTS "-Xmx300m -XX:+UseSerialGC -XX:TieredStopAtLevel=1". Listen on $PORT.
- Render web service (Docker). Free plan -> keep-alive ping to /health every 10 min (cron-job.org). Turn OFF auto-deploy before 22:00. After 22:00: no commits, no redeploys until 14 Dec 22:00.
- README: setup, run, env vars, stack, architecture, AI tools used (Claude Code, Claude API, Gemini API, NVIDIA NIM), libraries credited, deployed commit hash.
