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

## AI tools used
Claude Code, Claude API, Gemini API, NVIDIA NIM.

## Assumptions
_TODO._

## Deployed commit
_TODO._
