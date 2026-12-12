# ADR-0007: A bounded Redis list feeds the GPU workers; a full queue answers 429

- **Status:** accepted
- **Date:** 2026-12-11
- **Step:** 06

## Context

Up to step 5, each run got a thread at once and waited for a free GPU slot of the same
instance, with no limit (ADR-0003, option B). Step 3 showed the wait growing without end
when prompts come faster than about 3.5 per second. NFR4 wants the GPUs busy and the system
honest under overload (`docs/design/05-deep-dives.md` section 3).

Two questions: where do waiting runs live, and what happens when too many are waiting?

## Options

**Where runs wait:**

| Option | Pros | Cons |
| --- | --- | --- |
| In memory, per instance (steps 2-5) | Nothing to build | Only that instance's slots can take the run; a restart forgets the waiting runs; nobody can see the line |
| Postgres, `runs` rows with `FOR UPDATE SKIP LOCKED` | Already the record; survives anything | Workers must poll; a hot table under load; the stack table names Redis |
| Redis Stream with a consumer group | Remembers who took what; a dead worker's run can be claimed again (`XAUTOCLAIM`) | More to learn than this step needs; the bound needs its own count |
| Redis list: `RPUSH` to offer, `BLPOP` to take | Tiny; `LLEN` is the line's length; workers block, no polling | A run popped by a worker that then dies is lost |

**When the line is too long:**

| Option | Pros | Cons |
| --- | --- | --- |
| No bound | Nobody is refused | Waits grow without end (step 3: 32 s and climbing) |
| Bound the queue; 429 to the next | The wait has a ceiling; the "no" comes in milliseconds | Some users are refused; someone must pick the bound |

## Decision

A Redis list, `runs:queue`, of run ids, with a bound (`lab.chat.queue=bounded`,
`lab.chat.queue-max=20`). Each instance starts one worker per GPU slot; a worker pulls the
next run with `BLPOP` the moment it is free. The check and the push are one Lua script, so the
bound holds when 200 requests arrive at once. A refused prompt is deleted with its run, so the
chat shows nothing of it.

Measured in step 6 (`docs/steps/step-06-queue.md`), 200 users at once, 20 slots:

| Option | Accepted / 429 | First word med / p95 |
| --- | --- | --- |
| No queue | 200 / 0 | 29.0 / 52.6 s |
| Queue, unbounded | 200 / 0 | 28.5 / 52.5 s |
| Queue, 2 instances | 200 / 0 | 13.9 / 25.7 s |
| Bounded (20) | 40 / 160 | 2.9 / 9.8 s |

Steady 6/s: no queue, the median grew to 33.7 s; bounded, flat at 5.7 s.

Why 20: it holds about 20 / 3.5 = 6 s of work, so the worst wait is the queue plus one
answer (up to 10 s). A bound of 0 is not allowed: with every worker waiting in `BLPOP`, the
list is empty, so "length >= 0" would refuse everything.

## Consequences

- A queue alone adds no capacity (28.5 s vs 29.0 s). What it buys: any instance's free slot
  can take any run (2 instances halved the wait), and a line we can measure and bound.
- The bound is a dial between waiting and refusing. It is per queue, not per user: one heavy
  user can fill it for everyone. That is step 7 (fair sharing).
- Not handled: a worker that dies after `BLPOP` loses its run (it stays `queued` or
  `streaming`). A Stream consumer group or `BLMOVE` to a "processing" list would fix it.
- Not built: continuous batching. One run per slot, as before.
- A 429 has no `Retry-After` header yet; the client is told only "try again in a few seconds".
