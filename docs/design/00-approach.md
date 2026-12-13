# 00: Approach

## The framework

```
Requirements --> Core entities --> API --> High-level design --> Deep dives
 (what, top 3)    (the nouns)     (contract)  (one FR at a time)    (driven by NFRs)
```

Rules:

- **Top 3 functional requirements only.** Everything else is written down as *below the line*
  so we know we chose not to build it. (This source has only two.)
- **Functional requirements first, then non-functional ones.** Get a simple design that works,
  then let the non-functional requirements (consistency, scale, latency) point at what breaks.
- **Start with a simple API and evolve it.**
- **Deep dives compare options.** For each problem, a bad, a good and a great option. In this
  lab we **run** the options and compare numbers.
- **Don't follow rules blindly.** Say why when we deviate from the source design.

Source: Hello Interview, "Design ChatGPT" (Evan King, published 2026-05-20):
https://www.hellointerview.com/learn/system-design/problem-breakdowns/chatgpt
Our PDF copy stays local in `source/` (git-ignored). These docs are our own summary.

## The hard question and the invariant

Many people chat at once, GPUs are few and expensive, and an answer takes seconds. How do you
get every token to the right user, in order, even when connections drop and the GPUs are
full?

**Invariant:** a run produces exactly one assistant message (none if it is cancelled before its
first token, step 9), and the user sees its tokens in
order, with no gaps and no repeats, even across reconnects and Chat Service restarts.
Postgres holds the final message. Redis holds only short-lived stream state.

We keep it true in every step, and we break it on purpose in step 5 (Pub/Sub drops tokens).

## How the lab steps map onto the framework

| Lab step | Framework stage | Design doc | Deep dive mode |
| --- | --- | --- | --- |
| 1. The problem, on paper | Requirements, entities, API | 01, 02, 03 | - |
| 2. The naive app (sync, fake model) | High-level design, simplest version | 04 | - |
| 3. Break it: blank screen and overload | Why NFR1 and NFR4 need work | 05 s1, s3 | measured |
| 4. Stream tokens: polling vs SSE | Deep dive 1 | 05 s1 | measured (WebSocket: notes) |
| 5. Survive reconnects: Pub/Sub vs Stream | Deep dive 2 (the invariant) | 05 s2 | measured |
| 6. Queue the GPUs: none / queue / bounded | Deep dive 3 | 05 s3 | measured (batching: notes) |
| 7. Fair sharing: flat / per-user / token budget | Deep dive 4 (limits) | 05 s4 | measured |
| 7b. Tier priority: paid before free in the queue | Deep dive 4 (priority) | 05 s4 | measured |
| 8. Long chats: replay / truncate / rolling summary | Deep dive 5 | 05 s5 | measured with a fake summarizer (prefix cache: notes) |
| 9. Cancel a run | Deep dive 6 | 05 s6 | measured |

Notes-only topics (moderation, multi-GPU models, speculative decoding, routing, multimodal)
are listed at the end of `05-deep-dives.md`.

## What is expected at each level (source note)

Mid-level: clear API and data model, a working synchronous design, and the insight that a
30 s blank screen needs push-based streaming and that GPUs need a queue. Senior: move fast
through the basics, go deep on two of streaming, scheduling and fairness, and notice that
cost grows with chat length. Staff+: three deep dives with depth, GPU economics unprompted,
prefix caching, fairness (per-user budgets) separated from priority (tiers). We aim for the
senior-to-staff depth, with numbers from a fake GPU.
