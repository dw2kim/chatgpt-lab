# Step 07: Fair sharing (flat / per-user / token budget)

**Design link:** `docs/design/05-deep-dives.md` section 4, `docs/design/03-api.md`, ADR-0008
**Idea in one sentence:** Give each user their own budget, counted in tokens (what a prompt
really costs the GPU), so a few heavy users cannot crowd out everyone else.

## What we built

- **`RateLimiter`**: checks, before anything is saved, whether this user may send a prompt
  now. Over the limit: **429 "over your limit, try again later"**, and nothing is written.
  Bigger than the whole bucket: **413 "too long for your budget"**, since no wait would help.
  Pick one with `lab.chat.limit`:
  - `none`: no limit; only the GPU queue says no (step 6).
  - `flat`: one bucket for everyone, 1 per request (10 at most, refills 4 per second).
  - `per-user`: one bucket per user, 1 per request (5 at most, refills 1 per second).
  - `budget` (default): one bucket per user, in **tokens**. A prompt costs its input tokens
    (the whole chat plus the new prompt) plus 200, the most output it may get. When the run
    ends, the output it did not use is given back. Bigger buckets for paid tiers: free 20,000
    tokens refilling 200 per second, plus x2.5, pro x5.
- **A token bucket** is one Lua script in Redis: add what has dripped in since the last call
  (capped at the bucket's size), then take the cost if it is there. Redis runs it as one step,
  so two instances, or two requests, never take the same tokens.
- If the GPU queue is full after the limiter said yes, or saving the prompt fails, the charge
  is given back (the user got nothing for it).
- `FlatLimitTest`, `PerUserLimitTest`, `BudgetLimitTest`, `RefundOnErrorTest`: the light user
  refused for the heavy one's traffic (flat); a 5,000-word prompt costs one request
  (per-user); a 900-word prompt too big for a free budget (413) but fine for pro, a second big
  prompt told to wait (429), and the unused output given back (budget); a send that fails
  costs nothing.
- `load/fair.js` (k6): 3 heavy users and 30 light users for 60 s. Counts each group's 429s,
  apart: "over your limit" (step 7) and "at capacity" (the queue, step 6).

Different from the source: there, tiers also get **priority** (paid goes first when the GPUs
are full). That is a separate idea, so it is its own step, 7b. Here a tier is only a bigger
budget.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. All in the `chatgpt-lab` folder, on
branch `step-07-fair-sharing`.

The k6 commands are for a **Mac**. On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-07-fair-sharing
```

```bash
docker compose down -v
```

```bash
docker compose up -d
```

### Part A: a budget in tokens, by hand

A tiny free budget, so it is easy to see: 1,000 tokens, refilling almost never (0.01 per
second).

**Terminal 1.**

```bash
LAB_CHAT_LIMITS_BUDGET_FREE_CAPACITY=1000 LAB_CHAT_LIMITS_BUDGET_FREE_PER_SECOND=0.01 ./mvnw spring-boot:run
```

Wait for `Started LabApplication`. The limit is `budget`, the default.

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":1}`.

2. Send a 900-word prompt (`printf` writes "word" 900 times). It would cost 901 input tokens
   ("user:" counts too) + 200 = 1,101: more than the whole budget. Waiting would never help,
   so the answer is 413, not 429, and nothing is taken from your bucket.

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d "{\"content\":\"$(printf 'word %.0s' {1..900})\"}"
```

You should see:

```
{"timestamp":"...","status":413,"error":"Content Too Large","message":"too long for your budget: start a new chat or shorten the prompt","path":"/chats/1/messages"} 413
```

3. A short prompt fits.

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"explain the universe"}'
```

You should see `{"runId":1} 202`.

4. Look at your bucket at once. It was charged 4 input tokens + 200 reserved:

```bash
docker compose exec redis redis-cli HGET limit:budget:daewon tokens
```

You should see `796`.

5. Wait about 10 s for the answer to end (197 tokens), then look again:

```bash
docker compose exec redis redis-cli HGET limit:budget:daewon tokens
```

You should see about `799.1`. The answer used 197 of the 200 reserved, so 3 came back (plus
a tiny refill). You paid 4 + 197 = 201: what the GPU really did.

6. Make yourself a Pro user (no sign-up in the lab, so we change the row by hand):

```bash
docker compose exec postgres psql -U lab -c "UPDATE users SET tier = 'pro' WHERE id = 'daewon'"
```

You should see `UPDATE 1`.

7. The same 900-word prompt again:

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d "{\"content\":\"$(printf 'word %.0s' {1..900})\"}"
```

You should see `{"runId":2} 202`: a pro budget is 100,000 tokens.

### Part B: heavy users vs light users, four ways

Each run: 60 s, 3 heavy users (one 10,000-word prompt per second each, ~200-token answers:
about 11 s of a GPU slot each) and 30 light users (one short prompt every 10 s each, ~20-token
answers: about 1 s of a slot). About a minute and a half per run.

**Terminal 1.** Ctrl+C, then no limit:

```bash
LAB_CHAT_LIMIT=none ./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/fair.js
```

You should see the heavy users fill the GPUs, and about 4 in 10 light prompts refused
because the queue is full (your numbers will differ a little):

```
broken_answers.................: 0
heavy_429_queue_full...........: 70
heavy_accepted.................: 111
heavy_sent.....................: 181
light_429_queue_full...........: 75
light_accepted.................: 105
light_first_word...............: min=224.47ms med=5.73s p(95)=8.53s max=9.08s
light_sent.....................: 180
```

**Terminal 1.** Ctrl+C, then one bucket for everyone:

```bash
LAB_CHAT_LIMIT=flat ./mvnw spring-boot:run
```

**Terminal 2.** The same test:

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/fair.js
```

You should see no better for the light users, and now some refused by the limiter itself
(`light_429_over_limit`), for traffic they never sent:

```
heavy_429_over_limit...........: 15
heavy_accepted.................: 111
light_429_over_limit...........: 20
light_429_queue_full...........: 53
light_accepted.................: 108
light_first_word...............: min=224.16ms med=5.23s p(95)=7.96s max=8.65s
```

**Terminal 1.** Ctrl+C, then one bucket per user, counting requests:

```bash
LAB_CHAT_LIMIT=per-user ./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/fair.js
```

You should see no `over_limit` at all: 1 prompt per second is within a per-user limit. But
each heavy prompt costs ten light ones, so the light users still lose:

```
heavy_accepted.................: 113
light_429_queue_full...........: 82
light_accepted.................: 99
light_first_word...............: min=224.65ms med=5.84s p(95)=9.05s max=9.26s
```

**Terminal 1.** Ctrl+C, then the default, a token budget per user:

```bash
./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/fair.js
```

You should see every light prompt taken, fast, and the heavy users held to their budget:

```
broken_answers.................: 0
heavy_429_over_limit...........: 172
heavy_accepted.................: 9
heavy_sent.....................: 181
light_accepted.................: 181
light_first_word...............: min=212.55ms med=217.94ms p(95)=238.55ms max=503.75ms
light_sent.....................: 181
```

### When you are done

**Terminal 1.** Ctrl+C.

**Terminal 2.**

```bash
docker compose stop
```

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| `connection refused`, `http_req_failed ... rate=100.00%` | k6 cannot reach the app | `curl -s localhost:8080/actuator/health` must say `UP`; on a Mac use `host.docker.internal` |
| Part A step 2 gives 202 | The app was not started with the small budget | Ctrl+C, start it with the two `LAB_CHAT_LIMITS_...` variables |
| Part A step 4 shows `(nil)` | The bucket expired (it is deleted once it would be full again) or the user id differs | Send the short prompt again and look at once |
| Part A step 7 still gives 413 | The tier change did not happen | Check `UPDATE 1`; the user id is `daewon` |
| Part B: numbers far from these | Leftovers in Redis from an earlier run, or another copy of the app | Stop other copies; `docker compose exec redis redis-cli FLUSHALL` between runs |

## Numbers

20 GPU slots, fake model as before, bounded queue (20) from step 6. 60 s: 3 heavy users at 1
prompt per second each, 30 light users at 1 per 10 s each (both groups 3 per second). A heavy
run holds a slot about 11.2 s, a light one about 1.2 s. Measured on a Raspberry Pi 5 (k6 and
the app on the same machine). 0 broken answers in every run.

| Limit | Light accepted | Light 429: limit / queue full | Light first word med / p95 | Heavy accepted | Heavy share of GPU time (est.) |
| --- | --- | --- | --- | --- | --- |
| none | 105 / 180 | 0 / 75 | 5.7 / 8.5 s | 111 / 181 | 91% |
| flat | 108 / 181 | 20 / 53 | 5.2 / 8.0 s | 111 / 180 | 90% |
| per-user | 99 / 181 | 0 / 82 | 5.8 / 9.1 s | 113 / 180 | 91% |
| budget | **181 / 181** | 0 / 0 | **0.22 / 0.24 s** | 9 / 181 | 32% |

"Share of GPU time" = accepted runs x slot time (11.2 s heavy, 1.2 s light).

## Quiz (multiple choice)

### Q1. With the flat limit, light users got 20 "over your limit" refusals. Whose traffic used up the limit?

- A) Mostly the heavy users': the bucket is shared, so every heavy prompt took a token the light users could have used.
- B) The light users': each sent too many prompts.
- C) Nobody's: the flat limit refuses at random.
- D) The GPU queue's: it uses the same bucket.

<details><summary>Answer</summary>

**A.** One bucket for everyone means the heaviest senders decide when it is empty. A light
user sending one prompt every 10 s can still be refused. B is wrong: 0.1 per second is far
below any limit. C is wrong: it refuses whoever comes when the bucket is empty, which is not
random, it is "whoever is unlucky". D is wrong: the queue is a separate check (step 6), counted
apart as `queue_full`.
</details>

### Q2. Per-user limit: no heavy prompt was refused by the limiter, yet light users waited as long as with no limit. Why?

- A) The per-user limit was broken.
- B) It counts requests. The heavy users stayed within 1 request per second, but each of their requests holds a GPU slot about 11 s, ten times a light one, so they still filled the GPUs.
- C) Light users shared one bucket.
- D) The heavy users sent more requests than the light ones.

<details><summary>Answer</summary>

**B.** A request count is blind to cost. 1 per second is a fair limit for a person, but 3
users x 1 per second x 11 s = 33 slots wanted, out of 20. A is wrong: the tests show it
limits per user. C is wrong: each light user has their own bucket. D is wrong: both groups
sent 3 per second in all.
</details>

### Q3. A free user sends "explain the universe" (4 input tokens) and gets a 197-token answer. What do they pay from their budget in the end?

- A) 1, one request.
- B) 204: 4 input + 200 reserved.
- C) 201: 4 input + the 197 output tokens made. The 3 reserved but unused come back when the run ends.
- D) 0, because the answer came from the fake model.

<details><summary>Answer</summary>

**C.** 204 is taken up front, because nobody knows the answer's length before it is made
(Part A: 796 left). When the run ends, the unused 3 come back (799.1). A is the per-user
option, not the budget. B is only the moment before the answer ends. D is wrong: the fake
model takes GPU slot time just like a real one, and that is what the budget pays for.
</details>

## What surprised us

- **My first flat-limit run was "too good"**: light users got 179 of 180. Both groups sent on
  the same 333 ms beat, and the light request always reached the limiter a few ms before the
  heavy one (which uploads 50 KB). So the light user took each new token, every time. Real
  users do not send in step; a random 0-300 ms delay before each request fixed it.
- **A request limit cannot be tuned when costs differ ten times.** The flat limit (4 per
  second) is above what the GPUs can do for heavy prompts (about 1.8 per second) and below
  what they can do for light ones (about 17 per second). No single number is right.
- **Per-user changed nothing here.** The heavy users were each at the limit, never over it.
  It would stop a script sending 50 per second, but not three people sending big prompts.
- **The budget reserves the worst case.** Every prompt reserves 200 output tokens, even when
  the answer will be 20. With a small bucket that limits how many prompts can be in flight at
  once; the refund only comes when each run ends.
- **A prompt bigger than the bucket never passes**, however long you wait (Part A step 2).
  At first it got 429 "try again later", which was a lie, so now it gets 413. That is a
  context-size problem, not a fairness one: step 8.
- **Counts are estimates in two corners** (found in review, left as they are): two prompts
  sent to the same chat at the same moment each count the history without the other, so a
  run can be charged a little less than it reads. And a run the worker skips (not `queued`
  any more) never gets its 200 reserved tokens back; nothing skips a run yet, but cancel
  (step 9) will.

## What to understand

1. A limit is only as fair as its key and its cost. One key for everyone lets a few heavy
   users empty it for all (flat: 20 light prompts refused for others' traffic). A key per user
   but a cost of 1 per request ignores that one prompt can cost ten others (per-user: heavy
   users still took 91% of the GPU time).
2. Charge what the GPU really does: input tokens, plus the output reserved up front and given
   back when the run ends. With that, light users got every prompt through in 0.22 s, and the
   heavy users got 9 big prompts a minute: their share, not everyone's.
3. Check the limit before anything is saved, in one Redis step shared by all instances. A
   refused prompt costs a few ms and leaves no trace. Tiers here are just bigger buckets; who
   goes first when the GPUs are full is step 7b.
