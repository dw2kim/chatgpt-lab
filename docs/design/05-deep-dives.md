# 05: Deep dives

Each deep dive starts from a non-functional requirement. Options are summarized in our own
words from the source (bad / good / great). In the lab we **run** them where we can.

Per dive, the lab does one of: **built and measured**, **built simpler**, or **notes only**.

---

## Section 1: Stream tokens to the client (NFR1; steps 3-4)

**Problem.** The naive design returns the answer only when it is complete, so the user stares
at a blank screen for up to about 30 s. We need tokens on screen as the model makes them.
There are two hops: worker -> Chat Service, and Chat Service -> browser. We take the first
hop as a given (the worker streams tokens as it generates; the source uses gRPC).

**Options we will run and compare (Chat Service -> browser):**

| Option | Idea | Trade-off |
| --- | --- | --- |
| Poll for chunks (bad) | Client asks "any new tokens?" every few hundred ms. Tokens must be parked somewhere readable. | TTFT gains up to one poll interval of dead time. At 120k streams and 300 ms that is about 400k requests per second, mostly empty. Tokens arrive in lumps. |
| WebSocket (good) | One two-way connection that the server pushes into. | Works, but we only push one way. Needs the upgrade handshake, per-connection state, and every proxy must speak it. |
| Server-Sent Events (great) | Plain HTTP response held open; server writes `data:` events. | One-way is all we need. No protocol upgrade. Browser reconnects by itself. |

**Built and measured:** polling vs SSE (step 4). **Notes only:** WebSocket.

**Measure:** TTFT p50 / p95, requests per answer, and how even the token arrival is.

**What this adds:** the Run entity. `POST .../messages` returns `{ runId }` at once and the
client follows `GET /runs/{runId}/stream`.

**Lab result (step 3):** synchronous API, 20 slots. With enough GPUs (20 users), time to
first word was 4.4-9.0 s (median 6.7 s): it equals the whole generation. Target is
500 ms. See `docs/steps/step-03-break-it.md`.

**Lab result (step 4):** 20 users, enough slots. SSE: first word 264 ms median, 289 ms
p95, 1 request per answer. Polling every 300 ms: 344 / 361 ms, 23.5 requests per answer,
tokens in lumps of 6. Polling every 1 s: 1.04 s, misses the target. With 200 users,
polling made 21,250 requests (16,983 empty) and SSE 600; both still waited about 24 s
(median) for a slot. Decision: SSE (ADR-0004). See `docs/steps/step-04-streaming.md`.

---

## Section 2: Keep the stream alive across reconnects and deploys (NFR2; step 5)

**Problem.** The Chat Service instance holding the browser connection is also the one holding
the worker's stream. Instances are redeployed all day, so one will vanish mid-answer. The
worker must not need to know which instance serves the user, and a reconnect that lands on
another instance must pick up where the last one stopped.

**Options we will run and compare:**

| Option | Idea | Trade-off |
| --- | --- | --- |
| Redis Pub/Sub keyed by run id (good) | Worker publishes each token delta; whichever instance holds the connection subscribes. | Fire and forget. Tokens published while nobody is subscribed are lost for good. A hole in the answer. |
| Redis Stream keyed by run id (great) | Worker appends each delta (XADD). Instance reads (XREAD) from the last id the client saw. | Remembers entries, so a reconnect replays exactly what it missed. Needs a length cap (MAXLEN) and a short TTL. |

Send **deltas**, not the whole text so far. Resending the growing text every token would be
quadratic.

The Redis Stream is not the record. When generation ends, the worker writes the full
assistant message to Postgres and marks the Run `done`. Per-token durability stays below the
line.

**Built and measured:** both (step 5). This is the "break it on purpose" step for the
invariant: with Pub/Sub we drop the connection mid-answer and count the missing tokens.

**Measure:** tokens missing or repeated after N forced reconnects (expect many with Pub/Sub,
zero with Stream), memory per stream with MAXLEN.

**Lab result (step 5):** every stream dropped after 1 s, the client back 1 s later with its
last id. 20 users: Pub/Sub broke 14 of 20 answers and lost 779 of 1,866 tokens (42%); even
an instant reconnect lost about 2 tokens per answer. Redis Stream: 0 missing, 0 repeated,
also with 200 users (19,850 tokens, median 13 reconnects each) and with each reconnect on
another instance. Entry id = token number, so `Last-Event-ID: 7` becomes `XREAD ... 7-0`.
Time to first word unchanged (249 / 267 ms). A 197-token stream is about 7 KB. Decision:
Redis Stream (ADR-0005). See `docs/steps/step-05-reconnect.md`.

---

## Section 3: Route and schedule work across limited GPUs (NFR4; step 6)

**Problem.** GPUs are the costliest, scarcest part. A frontier model spans a whole server
(often 8 GPUs), so 120k streams means thousands of servers and tens of thousands of GPUs.
Every idle percent is real money. And "hand the prompt to a worker, it starts" assumes a
worker is idle. At 20k prompts per second, often none is.

**Options we will run and compare:**

| Option | Idea | Trade-off |
| --- | --- | --- |
| Queued worker pool (good) | Chat Service enqueues (prompt + run id); workers pull when they have capacity. | Absorbs bursts. But the queue is unbounded, so sustained overload means an endless wait, and one request per slot wastes GPU. |
| Queue + continuous batching + backpressure (great) | Each worker runs many sequences in one forward pass, swapping finished ones for new ones. Bounded queue: shed or defer when too deep, and say "at capacity, try again". | More complex serving layer. Mixed prompt lengths can still idle some GPU work. Someone must choose what to reject. |

**Built simpler:** a queue in Redis (a list), workers = N slots of the fake model, one
worker per slot, pulling. Backpressure is a real bounded queue with 429. Continuous batching
is **notes only** (step 6 notes): simulating it would change the fake model's timing and
break the comparison with steps 3-5, and one step is one idea. Notes explain why GPUs batch
well (decoding is bound by moving weights, not by math).

**Measure:** TTFT p95 and queue wait at 200 users on 20 slots: no queue, unbounded queue,
bounded queue. Count 429s. Show that without a bound, the wait grows without limit.

**Before (step 3):** no queue limit, callers wait for a slot. Capacity about 3.5 prompts/s.
200 users at once: 0 errors, slot wait median 25.9 s, max 53 s. Steady 6/s: the wait grew
from a median of 5.3 s to 19.0 s to 32.2 s over the minute (it never settles). Steady 3/s:
flat, about 0.02 s.

**Lab result (step 6):** 200 users at once, 20 slots (`docs/steps/step-06-queue.md`):

| Option | Accepted / 429 | First word med / p95 |
| --- | --- | --- |
| No queue | 200 / 0 | 29.0 / 52.6 s |
| Queue (unbounded) | 200 / 0 | 28.5 / 52.5 s |
| Queue, 2 instances (all requests to one) | 200 / 0 | 13.9 / 25.7 s (no queue: 28.2 / 54.2 s, the 2nd instance idle) |
| Bounded queue (20) | 40 / 160 | 2.9 / 9.8 s |

Steady 6/s for 60 s: no queue, the median first word grew 6.3 -> 20.3 -> 33.7 s; bounded,
flat at 3.7 -> 5.7 -> 5.7 s, with 123 of 360 prompts told 429. A queue alone does not add
capacity; it lets any free slot pull work, and its bound turns an endless wait into a fast,
honest "no".

---

## Section 4: Fair sharing and tier priority (NFR4; step 7)

**Problem.** One shared GPU pool, wildly uneven cost: one 30k-token prompt burns more than a
hundred one-liners. We need fairness (nobody starves everyone) and business priority (paid
tiers feel it when things are tight).

**Options we will run and compare:**

| Option | Idea | Trade-off |
| --- | --- | --- |
| Flat global rate limit (bad) | One counter for all traffic, 429 past the limit. | One heavy user burns the budget, and everyone else gets 429s for traffic they never sent. |
| Per-user limits (good) | Same limiter, keyed by user id; e.g. a cap on in-flight generations. | Stops starvation. Still counts requests, not cost: 5 short replies equal 5 huge ones. Paid tiers get no real edge. |
| Token-cost quota + tier priority queue (great) | Token bucket per user, refilled by tier. Debit exact input tokens, reserve max output, refund the unused part when the run ends. The queue pulls paid before free. | Reserving the worst case limits throughput to the worst case. Strict priority can starve free users, so keep a floor for free traffic. |

The limiter lives in the Chat Service, not the gateway, because only the Chat Service
knows the prompt size after it assembles the prompt.

**Built and measured:** all three limits in step 7, with the fake model's token counts. One
token bucket in Redis (a Lua script) used three ways: one bucket for everyone, one per user
counting requests, one per user counting tokens (sized by tier). The tier priority queue is
its own step, 7b: limits decide **who may send**, priority decides **who goes first**, and
each needs its own measurements.

**Measure:** with one heavy user plus many light users, how many light requests get 429 or
wait long, per option. Free vs Pro TTFT when the pool is full.

**Lab result (step 7):** 3 heavy users (10,000-word prompts, ~200-token answers) and 30
light users (short prompts, ~20-token answers), 60 s, 20 slots, bounded queue
(`docs/steps/step-07-fair-sharing.md`):

| Limit | Light accepted | Light first word med / p95 | Heavy accepted | Heavy share of GPU time |
| --- | --- | --- | --- | --- |
| None | 105 / 180 | 5.7 / 8.5 s | 111 / 181 | 91% |
| Flat (4/s) | 108 / 181 (20 refused by the limit) | 5.2 / 8.0 s | 111 / 180 | 90% |
| Per user (1/s) | 99 / 181 | 5.8 / 9.1 s | 113 / 180 | 91% |
| Token budget | 181 / 181 | 0.22 / 0.24 s | 9 / 181 | 32% |

Counting requests could not protect light users: a heavy prompt costs ten light ones.
Counting tokens did. Free vs Pro wait when the pool is full: step 7b (priority).

---

## Section 5: Long chats without a huge bill (FR2 + cost; step 8)

**Problem.** Replaying the whole chat each turn costs more every turn and hits the context
window eventually. We want the assistant to still feel like it remembers.

**Options we will run and compare:**

| Option | Idea | Trade-off |
| --- | --- | --- |
| Full replay (naive, from step 2) | Send everything every turn. | Cost grows with chat length; fails past the context window. |
| Truncation (good) | Keep the newest N turns (bounded query, newest first, then reverse). | Fixed cost. Visible amnesia about older turns. |
| Rolling summary + prefix caching (great) | Prompt = system prompt, then summary of older turns, then the last few turns verbatim, then the new message. Servers cache the model state for a stable prefix. | Summary is an extra (cheaper) model call and can lose a detail. Rewriting the summary every turn kills the cache, so update it slowly. A cold prefix costs full price. |

**Built and measured:** full replay vs truncation vs rolling summary, using the fake model
and a fake summarizer (step 8). **Notes only:** real prefix caching (needs a real inference
server). We can still show the principle by counting input tokens per turn.

**Measure:** input tokens per turn over a 50-turn chat; where each option stops fitting a
fixed context window we set in the fake model.

**Built (step 8):** `lab.chat.context = replay | truncate | summary` (default summary: fold
when 16 messages are open, keep the newest 4). A fake 4,096-token window for the test, a fake
summarizer (first 6 words of each prompt), and `runs.cached_tokens`: how much of each prompt's
start matched the previous prompt.

**Lab result (step 8):** one chat, 50 turns, ADR-0009.

| Option | Turns answered | Input, total | Cached | Not cached | Summarizer read | Turn 1 on the last turn |
| --- | --- | --- | --- | --- | --- | --- |
| Replay | 32 (then 413) | 61,946 | 93% | 4,043 | 0 | Both facts |
| Truncate (newest 12) | 50 | 34,258 | 3% | 33,366 | 0 | Neither |
| Summary | 50 | 36,633 | 75% | 8,990 | 7,523 | The name, not the number |

Replay is cheap only while it fits and the cache is warm; it hit the window at turn 33.
Truncation's sliding start defeats the cache. Folding the summary in batches keeps the start
stable between folds.

---

## Section 6: Cancel a run and get the GPU back (step 9)

**Problem.** When the user hits stop, the GPU should stop too. Closing the tab is **not** a
cancel: the reconnect design exists so a dropped connection does not end a run. Cancel must
be an explicit request.

**Design.** `POST /runs/{runId}/cancel` sets the Run to `cancelled` and signals a control
channel keyed by run id. The worker checks it between token batches and drops the sequence.

**Built and measured:** slots freed after cancel, versus a run left to finish.

**Built (step 9):** a Redis key `run:<id>:cancel`, checked by the worker every 5 tokens. A
queued run is cancelled by the request itself. The words already made are kept as the answer
(ADR-0010).

**Lab result (step 9):** 40 users at once on 20 slots, answers of 190+ words.

| Mode | GPU words | First word med / p95 | Words after stop med / max | Stop to "cancelled" med / p95 |
| --- | --- | --- | --- | --- |
| Read to the end | 7,843 | 6.07 / 11.58 s | - | - |
| Stop after 40 words | 1,750 | 1.55 / 3.05 s | 3 / 4 | 210 / 267 ms |

Stopping cut GPU work by 78%, and the users waiting for a slot got their first word 8 s
sooner (p95).

---

## Notes only (not built)

| Topic | Why we skip it |
| --- | --- |
| Safety and moderation | Below the line. Shape: cheap classifier on the prompt, second pass on the output as it streams (hard part: tokens already shown). |
| Splitting one model across GPUs | Needs real GPUs. Tensor parallelism (slice of every layer per GPU) vs pipeline parallelism (whole layers per GPU); interconnect can be the bottleneck. |
| Speculative decoding | Needs a real model. A small draft model guesses tokens; the big one verifies several in one pass. |
| Cheaper requests: routing and semantic cache | Needs real models and embeddings. Route simple prompts to a small model; free tier gets routed down first. |
| Multimodal input, cross-chat memory | Out of scope (text only). Cross-chat memory is a retrieval problem, not a summary problem. |
| Availability over consistency | One Postgres on a laptop has no replicas to make this real. We state the choice (AP) and move on. |
