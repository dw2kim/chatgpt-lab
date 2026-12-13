# ADR-0008: Limit each user by a token budget, not by a request count

- **Status:** accepted
- **Date:** 2026-12-12
- **Step:** 07

## Context

Step 6 bounded the GPU queue, but the bound is shared: whoever sends most fills it. One
prompt can cost far more GPU time than another (a long prompt with a long answer vs a short
question). NFR4 wants fair sharing: nobody starves everyone (`docs/design/05-deep-dives.md`
section 4). The limit lives in the Chat Service, because only it knows the prompt's size
after it adds the chat history.

## Options

All three are the same token bucket in Redis (one Lua script: refill since the last call,
then take); they differ in the key and in what one prompt costs.

| Option | Key | Cost of a prompt | Pros | Cons |
| --- | --- | --- | --- | --- |
| Flat | one for everyone | 1 | One number to tune | A heavy user empties it for all; light users get 429s for traffic they never sent |
| Per user | user id | 1 | Nobody can take everyone's share of requests | Counts requests, not cost: a 10,000-word prompt costs the same as "hi" |
| Token budget | user id | input tokens + max output (200), unused output given back at the end | Pays by cost; tiers are just bigger buckets | Reserving the worst case holds tokens until the run ends; needs a refund path |

## Decision

Token budget (`lab.chat.limit=budget`). Free: 20,000 tokens, refilling 200 per second;
plus x2.5; pro x5. Before anything is saved, the prompt is charged its input tokens plus 200;
when the run ends (done or failed), the unused output is given back. If the GPU queue then
refuses the prompt, or anything after the charge fails, the whole charge is given back.

Measured in step 7 (`docs/steps/step-07-fair-sharing.md`): 3 heavy users (10,000-word
prompts, ~200-token answers) and 30 light users (short prompts, ~20-token answers), 60 s,
20 slots:

| Option | Light accepted | Light 429 (limit / queue full) | Light first word med / p95 | Heavy accepted |
| --- | --- | --- | --- | --- |
| None | 105 / 180 | 0 / 75 | 5.7 / 8.5 s | 111 / 181 |
| Flat | 108 / 181 | 20 / 53 | 5.2 / 8.0 s | 111 / 180 |
| Per user | 99 / 181 | 0 / 82 | 5.8 / 9.1 s | 113 / 180 |
| Token budget | 181 / 181 | 0 / 0 | 0.22 / 0.24 s | 9 / 181 |

## Consequences

- Light users are not touched by heavy ones. The heavy users get 9 prompts a minute: their
  budget, not everyone's.
- A prompt bigger than the whole bucket (input + 200 > capacity) can never pass, so it gets
  413 "too long for your budget", not a 429 that says to wait. Making long chats cheaper is
  step 8.
- The refund runs after the answer is saved. If Redis fails then, the user loses the unused
  part of that one reservation (logged); the run itself is not affected.
- Tiers only change bucket sizes here. "Paid goes first when the GPUs are full" is a
  different idea (priority), step 7b.
- At real scale the per-user check is one Redis call per prompt; hot users could be sharded
  or checked locally with a small allowance.
