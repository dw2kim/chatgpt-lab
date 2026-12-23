# ADR-0003: A fake model stands in for the Inference Service; full slots make callers wait

- **Status:** accepted
- **Date:** 2026-12-04
- **Step:** 02

## Context

The source treats the model as a black box (`docs/design/04-high-level-design.md`). The lab
is about the serving system around it, so we need the model's timing and scarcity, not
its text. We also had to pick what the naive design does when every GPU slot is busy.

## Options

**What plays the model:**

| Option | Pros | Cons |
| --- | --- | --- |
| A real local model (e.g. Ollama) | Real text | Speed depends on the laptop; output differs per run; slow on CPU; adds nothing to scheduling |
| A fake model in `lab.inference` | Fixed, tunable timing; repeatable; numbered tokens make gaps visible | Text is meaningless |

**When all slots are busy (naive design, step 2):**

| Option | Pros | Cons |
| --- | --- | --- |
| A) Fail fast with 503 "GPU full" | Simple; load test shows errors | Already a kind of admission control, which the naive design does not have |
| B) Wait for a free slot, no limit | Matches the source: nothing decides who to admit | Waits grow without bound under load |

## Decision

A fake model, behind an interface that streams tokens:
`generate(prompt, maxTokens, sink)`, calling `sink.onToken(...)` then `sink.onDone()`.

- First token after 200 ms (plus a little per input token), then 1 token per 50 ms.
- Answer length 20-200 tokens, picked from a hash of the prompt, so runs repeat.
- Tokens are numbered words (`w001 w002 ...`); 1 word = 1 token. (The live demo uses words of
  a fixed text instead: ADR-0011.)
- N "GPU slots" (default 20) as a semaphore. **Option B: a caller waits for a free slot,
  with no limit.**
- All numbers are config (`lab.inference.*`).

Later steps add a context window limit (8) and a cancel flag (9). Simulated batching was
planned for step 6 but left as notes (see `docs/steps/step-06-queue.md`).

## Consequences

- Step 3 shows the wait growing without bound when users exceed slots; step 6 then adds a
  bounded queue and 429.
- The worker-to-Chat-Service hop is an in-process call, not gRPC (noted, not built).
- Requests run on virtual threads, so hundreds of waiting callers are cheap.
- Numbers show relative differences between options, not real GPU capacity. A real model
  can be swapped in behind the interface as an optional extra.
