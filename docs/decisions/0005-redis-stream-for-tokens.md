# ADR-0005: A Redis Stream per run carries the tokens

- **Status:** accepted
- **Date:** 2026-12-06
- **Step:** 05

## Context

Step 4 kept live tokens in the app's memory. A dropped connection, a restart or a reconnect
that lands on another instance lost them (410 Gone). NFR2 wants the stream to survive
reconnects and deploys, with no gap and no repeat (`docs/design/05-deep-dives.md`
section 2).

## Options

| Option | Pros | Cons |
| --- | --- | --- |
| App memory (step 4) | Fastest; no extra service | One instance only; a restart loses live tokens |
| Redis Pub/Sub, channel per run | Any instance can listen; the generator does not care who | Fire and forget: tokens sent while nobody listens are gone. A reconnect cannot ask for "after token N" |
| Redis Stream, key per run | Any instance can read; remembers, so a reader starts after any token number | Memory per run until it expires; each waiting reader holds a Redis connection (XREAD BLOCK) |

## Decision

Redis Stream. The entry id is the token number (`7-0` is token 7), so the browser's
`Last-Event-ID: 7` maps straight onto `XREAD ... 7-0`, and Redis refuses to store the same
number twice. Measured in step 5 (`docs/steps/step-05-reconnect.md`): every stream dropped
after 1 s, the client back after 1 s:

| | Broken answers | Missing tokens |
| --- | --- | --- |
| Pub/Sub, 20 users | 14 / 20 | 779 of 1,866 (42%) |
| Redis Stream, 20 users | 0 / 20 | 0 |
| Pub/Sub, 200 users | 192 / 200 | 8,445 of 19,850 (43%) |
| Redis Stream, 200 users | 0 / 200 | 0 |

Time to first word did not get worse: 249 / 267 ms (med / p95) at 20 users, against
264 / 289 ms from memory in step 4.

## Consequences

- The stream is working state, not the record. It is capped (`MAXLEN ~ 1000`) and expires
  10 min after the first token, or 60 s after the end. A reader who comes later gets the
  answer from Postgres.
- Each reader waiting in `XREAD BLOCK` holds one Redis connection (pool of 500). At real
  scale, one reader per instance would serve many streams.
- The polling endpoint from step 4 is removed: ADR-0004 picked SSE.
- Not handled: the instance that generates the answer (our stand-in for the GPU worker)
  dying mid-answer. The run stays `streaming`.
