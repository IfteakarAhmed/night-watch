# Night Watch — RUET Byte City AI Hackathon, Mission 01

Java 21 / Spring Boot 3 / Maven. One process, in-memory state, no database.

## Run
```
mvn -q package
java -jar target/app.jar        # listens on $PORT (default 8080)
```
Endpoints: `GET /health`, `POST /decide`.

## Environment variables
`ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `NVIDIA_API_KEY` (secrets, env only),
optional `CLAUDE_MODEL`, `GEMINI_MODEL`, `NVIDIA_MODEL`, `PORT`.

## Architecture
See CLAUDE.md package layout (`com.nightwatch.*`). _TODO: fill in._

## Tests
- `mvn package` runs the unit tests and the Night 0 replay (rules injected in the test only).
- `python3 tests/replay_night0.py --url http://localhost:8080` replays Night 0 over HTTP with LLM-compiled rules (PASS/FAIL per delivery).
- `python3 tests/stress.py --url http://localhost:8080` runs 3 parallel nights: 30-request rush, gap timeout + late copy, duplicates, mid-night RULES_UPDATE; fails if any answer is wrong or latency >= 3 s.

## AI tools used
Claude Code, Claude API, Gemini API, NVIDIA NIM.

## Assumptions
Validation (a false 400 on a valid event costs more than a missed invalid one, so only checks the spec states):
- Checked: required fields present and non-null, JSON type (integer = integral JSON number, so `15000.0` and `true` are invalid), enums, `amount` > 0, `seq` >= 1, timestamp format `YYYY-MM-DDTHH:MM:SS+06:00` that is also a real date-time, `first_seen` null or a real `YYYY-MM-DD` date, known type / session / account.
- Not checked: signs of `account_age_days`, `last_active_days`, `avg_monthly_out`, `balance`, `hold_capacity_per_hour`, `gap_timeout_ms`; `night_start`, `night_end` and `accounts[].customer_id` (not needed to run the night); empty strings; ruleset contents (the spec says rulesets are always well-formed).
- `seq` larger than 2^62 is treated as INVALID_FIELD (cannot happen in a real night).
- SESSION_START config needs `hold_capacity_per_hour`, `gap_timeout_ms` (integers), `accounts` (array of objects with string `account_id`, integer `balance`) and `rules` (object).

Pipeline / ordering:
- If processing an event crashes or a request waits over 7.5 s, the answer is a 200 fallback (ACK, or APPROVE for money) instead of a 5xx.
- The request body is read as raw bytes and decoded as UTF-8 whatever the Content-Type header says; answers are UTF-8 JSON.
- Rule compiler: LlmRuleCompiler when any of ANTHROPIC_API_KEY / GEMINI_API_KEY / NVIDIA_API_KEY is set (built on a background thread so startup and /health never wait); with no key at all, StubRuleCompiler (every event gets the ruleset default).
- version, default, id, priority and enabled always come from the ruleset JSON, never from the LLM. Priorities may exceed 32 bits, so rules are ranked by exact (BigInteger priority, id code points) before evaluation.
- Ruleset compilation runs in the background with a 6 s limit; on failure SESSION_START falls back to the default-only ruleset and RULES_UPDATE keeps the previous ruleset. 422 is never returned.
- Hold capacity hour = the date and hour of the event's own `ts` (already Dhaka time).
- ANALYST_VERDICT FRAUD on any processed TRANSFER (whatever its decision) marks its `counterparty.account_id` as a confirmed fraudster; LEGIT never does.

## Deployed commit
_TODO._
