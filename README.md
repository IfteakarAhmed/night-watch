# Night Watch — RUET Byte City AI Hackathon, Mission 01

## What it does
Night Watch is a fraud-decision service for a bank's night shift. A grader sends one event at a time to
`POST /decide` (logins, SIM swaps, transfers, cash-outs, card payments, salary credits, analyst verdicts, rule
updates, ...), possibly out of order, duplicated or with gaps. The service validates each event, puts it back in
`seq` order, runs the bank's decision pipeline (frozen account, funds, rules, hold capacity, freeze), keeps the
ledger (balances, reserved holds, freezes, confirmed-fraud payees), and answers with the decision, reason codes,
matched rules, actions, `balance_after` and the facts the live rules read. The fraud rules arrive as English text;
an LLM translates them into the exact rule language (Rule Language §1) which a deterministic engine then runs.

## Tech stack
Java 21 (virtual threads), Spring Boot 3.3 (web only), Maven, Jackson (JSON, strict `JsonNode` checks),
`java.net.http` (LLM calls), JUnit 5. One process, in-memory state, no database.

## Architecture
```
POST /decide
   |
 DecideController        raw bytes -> UTF-8 String, never a 5xx
   |
 EventGateway
   |-- EventValidator    MALFORMED_JSON, MISSING/INVALID_FIELD, UNKNOWN_TYPE/SESSION/ACCOUNT
   |-- SessionRegistry   one Session per session_id (fully isolated)
   `-- Sequencer         per-session lock, pending futures, duplicates, PAYLOAD_MISMATCH,
         |               gap timer -> STALE_SEQ, strict seq order
         v
 DecisionPipeline        §10: money-in -> frozen -> funds -> rules -> hold capacity -> freeze -> apply
   |-- Ledger            available balance, holds, frozen set, hold capacity per hour, fraud payees
   |-- FeatureEngine     one generic engine driven by FeatureCatalog (keyword table) + BuiltinFacts
   |                     over the session history; SessionFactResolver serves event.* / built-ins / f.*
   `-- RuleEngine        Evaluator (strict types), priority/id order, stop, default, combine()

 SESSION_START / RULES_UPDATE: ACK at once; compile in the background
   BackgroundRuleCompiler -> LlmRuleCompiler
        sha256(text) cache (shared across nights) -> one LLM call per ruleset for uncached texts
        providers in order: Claude -> Gemini -> NVIDIA NIM, strict output validation + one corrective retry
        Claude spend guard ($1.80); the first event that needs rules waits for the compile (<= ~6 s)
        on failure: RULES_UPDATE keeps the previous ruleset, SESSION_START uses the default only
```
Package layout: `com.nightwatch.{controller, validate, session, order, ledger, feature, rule, rule.compiler, pipeline}`.
`GET /health` answers `{"status":"ok"}` instantly, even while compiling.

## Run locally
```
mvn -q package
java -jar target/app.jar          # listens on $PORT (default 8080)
curl localhost:8080/health
```
Without any API key the service still starts; rule texts then cannot be translated and every event gets the
ruleset default. Keys are read from the environment, or from a local `.env` file (git-ignored).

## Run with Docker
```
docker build -t night-watch .
docker run --rm -p 8080:8080 -e ANTHROPIC_API_KEY -e GEMINI_API_KEY -e NVIDIA_API_KEY night-watch
```
Multi-stage build (Maven + Temurin 21 -> Temurin 21 JRE), `JAVA_OPTS="-Xmx300m -XX:+UseSerialGC -XX:TieredStopAtLevel=1"`.
Deployed on Render as a Docker web service (health check path `/health`, a single instance).

## Environment variables
| Variable | Meaning |
|---|---|
| `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `NVIDIA_API_KEY` | provider keys (secrets, never committed) |
| `CLAUDE_MODEL` | default `claude-sonnet-5-5` |
| `GEMINI_MODEL`, `NVIDIA_MODEL` | model overrides; unset = the models are discovered automatically |
| `CLAUDE_STRATEGY` | `sonnet` (default) or `haiku_first` (Haiku, then Sonnet, then the fallbacks) |
| `NIGHTWATCH_CLAUDE_EFFORT` | `low`, `medium` or `high`; unset = no effort setting is sent. (Not `CLAUDE_EFFORT`: Claude Code exports that name itself.) |
| `CLAUDE_WARMUP` | `true`/`false`: one small Claude compile at startup to warm the connection and prompt cache; default `true` in the jar, `false` in unit tests |
| `PORT` | HTTP port, default 8080 |

Further optional tuning: `CLAUDE_HAIKU_MODEL`, `CLAUDE_BUDGET_USD` (default 1.80), `COMPILER_TIMEOUT_MS`, `COMPILER_RULES_PER_CALL`.

### Time limits
- **7.0 s request budget:** every request has one total budget of 7.0 s from the moment it arrives (the grader's limit is 8 s).
  Time already spent, for example waiting for a missing seq (gap timeout 1.5 s), is subtracted from what is left.
- **6.5 s compile deadline:** an event that needs the rules waits for a pending compile at most
  `min(6.5 s, 7.0 s - time already spent)`. If the compile is not ready, the event continues with the best ruleset available
  (the previous rules, or the ruleset default after a failed SESSION_START) and never times out. The late compile result
  still replaces the live rules for the events after it. A request that has waited out a compile is not followed by others
  waiting for that same compile again.
- **Provider order:** Claude, then Gemini, then NVIDIA NIM. Gemini and NVIDIA keep per-model cooldowns and failover, so a
  rate-limited or failing model is skipped for a while instead of costing time on every compile.

## Tests
```
mvn test                                              # unit tests + Night 0 replay (rules injected in the test only)
java -jar target/app.jar &                            # then, against the running service:
python3 tests/replay_night0.py --url http://localhost:8080   # Night 0 over HTTP, LLM-compiled rules, PASS/FAIL per delivery
python3 tests/stress.py --url http://localhost:8080          # 3 parallel nights: rush of 30, gap + late copy,
                                                             # duplicates, mid-night RULES_UPDATE; fails if latency >= 3 s
```
Both scripts use only the Python standard library. A live compiler test (`CompilerLiveTest`) runs only when
`ANTHROPIC_API_KEY` is set.

## AI tools used
- **Claude Code** (Claude Opus and Sonnet): wrote and refactored the Java code, tests and scripts under review of the team.
- **Claude API** (default `claude-sonnet-5-5`, prompt caching, temperature 0): primary translator of English rule texts into the rule language.
- **Gemini API**: first fallback translator when Claude fails or its budget guard trips (per-model cooldowns).
- **NVIDIA NIM** (OpenAI-compatible endpoint): second fallback translator.

No model decides a transaction: the LLM only compiles rule text; all decisions come from deterministic code.

## Libraries
Spring Boot (Spring Web, embedded Tomcat, Logback), Jackson, JUnit 5 and Spring Boot Test. Everything else is the JDK
(`java.net.http`, `java.util.concurrent`, `java.text.Normalizer`). All credited to their authors under their open-source licenses.

## Confirmed by organizers (Discord)
- Several matched rules: the strictest decision wins, DECLINE > HOLD > APPROVE.
- `reason_codes` holds reasons only from matched rules whose decision equals that winning decision, not from every
  matched rule. Both points are implemented in `DefaultRuleEngine.combine()`.
- Duplicates have the same `session_id`, `seq` and payload, except that `received_at` may differ. `received_at` is
  removed before comparing a re-delivery with the stored event (duplicate vs `PAYLOAD_MISMATCH`).

## Assumptions
- Reasons of the winning rules are listed in evaluation order (priority, then id) and de-duplicated: two winning rules
  with the same reason give that reason once.
- A matched rule with reason `NONE` is treated like any other: if its decision equals the winning decision, `NONE` is
  listed in its evaluation-order position next to the real reasons (e.g. `["ACCOUNT_TAKEOVER","NONE"]`); if its
  decision lost, it is not listed. `freeze` applies if any matched DECLINE rule says so.
- Integers are 64-bit (`long`) in the ledger; JSON integers are parsed as big integers so values past 32 bits are exact.
- Validation checks only what the spec states: required fields present and non-null, JSON types (`15000.0` and `true` are
  not integers), enums, `amount` > 0, `seq` >= 1, timestamp format and real date, `first_seen` null or a real date, known
  type / session / account. Signs of `avg_monthly_out`, `balance` etc. are not checked, to avoid false 400s.
- **Crash fallback:** if processing an event throws, or a request waits more than 7.5 s, the answer is a plain 200
  (ACK, or APPROVE for money events) instead of a 5xx; unexpected errors outside the pipeline answer 400.
- The request body is read as raw bytes and decoded as UTF-8 whatever the `Content-Type` says; answers are UTF-8 JSON.
- `version`, `default`, `id`, `priority` and `enabled` come from the ruleset JSON, never from the LLM; priorities may
  exceed 32 bits, so rules are ranked by exact (priority, id code points).
- Compilation never returns 422: a failed RULES_UPDATE keeps the previous ruleset, a failed SESSION_START uses the default only.
- Hold capacity hour is the date and hour of the event's own `ts` (Dhaka time); only final HOLDs use capacity.
- A FRAUD verdict on any processed TRANSFER marks its payee as a confirmed fraudster; LEGIT never does.

## Deployed version
Commit: `c3b9474cbad41ae93ad8ba327d698d7f345a8295` — URL: `https://night-watch-yyiy.onrender.com`
