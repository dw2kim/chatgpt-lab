# ADR-0004: Server-Sent Events carry tokens to the browser

- **Status:** accepted
- **Date:** 2026-12-05
- **Step:** 04

## Context

Step 3 measured a 4-9 s blank screen with free GPUs: the API returned the answer only when
the last token was made. NFR1 wants the first word in under 500 ms
(`docs/design/05-deep-dives.md` section 1).

## Options

| Option | Pros | Cons |
| --- | --- | --- |
| Polling `GET /runs/{id}/tokens?after=N` | Plain requests; easy to reason about | First word late by up to one poll interval; tokens arrive in lumps; a request every interval, even when there is nothing |
| WebSocket | Server pushes at once | Two-way, but we only push one way; upgrade handshake, per-connection state; every proxy must support it |
| Server-Sent Events `GET /runs/{id}/stream` | Server pushes at once; plain HTTP; browser `EventSource` reconnects by itself | One-way only (stop needs its own request, step 9) |

## Decision

SSE. Measured in step 4 (`docs/steps/step-04-streaming.md`), 20 users, enough GPU slots:

| | First word med / p95 | Requests per answer |
| --- | --- | --- |
| SSE | 264 / 289 ms | 1 |
| Polling, 300 ms | 344 / 361 ms | 23.5 (med) |
| Polling, 1 s | 1040 / 1040 ms | 8 (med) |

With 200 users, polling made 21,250 requests (16,983 empty); SSE made 600 in total.
WebSocket is not built: it would match SSE on speed and adds nothing we use.

## Consequences

- `POST /chats/{id}/messages` returns `{ runId }` at once; generation runs in the
  background, independent of any connection.
- Tokens are kept in the app's memory (`TokenBuffer`). If the app restarts mid-answer, live
  tokens are lost. Step 5 moves them to Redis and adds resume (`Last-Event-ID`).
- The polling endpoint stays, to compare against. (Removed in step 5, ADR-0005.)
