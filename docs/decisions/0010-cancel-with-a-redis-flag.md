# ADR-0010: Cancel with a Redis flag checked every 5 tokens, and keep the words already shown

- **Status:** accepted
- **Date:** 2026-12-13
- **Step:** 09

## Context

When the user presses stop, the GPU should stop too, so the next run gets the slot
(`docs/design/05-deep-dives.md` section 6). A closed connection cannot mean stop: step 5 made
reconnects resume the run. So cancel is its own request, and it may reach a different
instance than the one whose worker runs the answer. Two choices: how the worker learns about
the stop, and what happens to the words already made.

## Options

How the worker learns:

| Option | Pros | Cons |
| --- | --- | --- |
| Worker reads the run's status in Postgres every token | One place, already the record | 20 reads a second per slot (400 with 20 slots) on the database we least want to load |
| Redis key per run, checked every 5 tokens | Cheap (4 calls a second per slot), works across instances, no subscription to keep | Up to 4 more tokens (250 ms) after stop |
| Push: Pub/Sub message to the worker | Instant | The worker must subscribe per run; a message sent while it is not listening is lost, and the run never stops (the step 5 lesson) |

What to keep:

| Option | Pros | Cons |
| --- | --- | --- |
| Drop the partial answer | "One run, one complete answer" stays simple | The user saw words that then vanish; the next turn's context misses them |
| Keep it as the answer, status `cancelled` | What was shown is what is saved; the chat reads naturally | A run can have a short answer, or none (stopped before its first word) |

## Decision

A Redis key `run:<id>:cancel`, checked every 5 tokens; the run's status in Postgres is the
record, and both the cancel and the worker change a queued run only `WHERE status = 'queued'`,
so one of them wins a race. Keep the words already made as the answer.

Measured in step 9 (`docs/steps/step-09-cancel.md`), 40 users on 20 slots, 190+ word answers:

| Mode | GPU words | First word med / p95 | Words after stop med / max | Stop to "cancelled" med / p95 |
| --- | --- | --- | --- | --- |
| Read to the end | 7,843 | 6.07 / 11.58 s | - | - |
| Stop after 40 words | 1,750 | 1.55 / 3.05 s | 3 / 4 | 210 / 267 ms |

## Consequences

- Stopping frees the slot within 250 ms; the users waiting behind it start sooner.
- The invariant becomes "at most one answer per run": a run stopped while queued has none.
- The user pays (step 7 budget) only for the words made; a queued run costs nothing.
- At real scale, stopping a sequence in a continuous batch also frees its KV-cache memory.
  The Pub/Sub push could come back as a speed-up, with the flag kept as the safety net.
