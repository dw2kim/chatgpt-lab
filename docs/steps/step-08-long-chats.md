# Step 08: Long chats (replay / truncate / rolling summary)

**Design link:** `docs/design/05-deep-dives.md` section 5, `docs/design/03-api.md`, ADR-0009
**Idea in one sentence:** What the model reads each turn is a choice. Every message costs more
each turn and hits a wall. The newest few forget. A summary plus the newest few, folded in
batches, keeps the cost flat and the start of the prompt stable.

## What we built

- **`ContextBuilder`**: builds the prompt for each turn. Pick one with `lab.chat.context`:
  - `replay`: every message, every turn (what steps 2-7 did).
  - `truncate`: only the newest 12 messages (`truncate-keep`). One bounded query: newest
    first with a LIMIT, then put back in order.
  - `summary` (default): `summary: ...`, then the newer messages word for word. When 16
    messages are open (not in the summary yet, `summary-fold-at`), all but the newest 4
    (`summary-keep`) are folded into the summary. Between folds the prompt only grows at the
    end.
- **A context window** in the fake model: 16,384 tokens (`lab.inference.context-window`).
  A prompt longer than that gets **413 "chat too long for the model ... start a new chat"**,
  and nothing is saved.
- **`FakeSummarizer`**: plays a small, cheap model. It keeps the first 6 words of each user
  message and drops the answers. Short, and it loses details on purpose.
- **Prefix cache, counted**: each run records `input_tokens` (what the model read) and
  `cached_tokens` (how much of the start, in whole messages, matched the last prompt of the
  same chat). A server that kept the model's state for that start would not read it again.
  The last prompt is kept in Redis for 10 minutes (`context:last:<chatId>`), so you can read
  exactly what the model saw.
- Flyway `V3__context.sql`: `runs.cached_tokens`, and a `summaries` table (one row per fold,
  with what the summarizer read: its cost).
- `ReplayContextTest`, `TruncateContextTest`, `SummaryContextTest`: each previous prompt is
  a prefix of the next (replay), the chat is refused past the window and nothing is saved;
  only the newest messages are read, and nothing is cached (truncate); the summary keeps the
  name but not the number, folds once per batch, and between folds the whole previous prompt
  is a prefix (summary).
- `load/long-chat.js` (k6): one user, one chat, 50 turns one after another. Turn 1 says
  "my name is Daewon and my favorite number is 42".

Different from the source: the summary there is written by a real, cheaper model, in the
background. Ours is a fake one, called by the GPU worker right after the answer is saved
(before "done"), so the next turn always sees it. No real prefix cache: we count what one
could reuse.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. All in the `chatgpt-lab` folder, on
branch `step-08-long-chats`.

The k6 commands are for a **Mac**. On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-08-long-chats
```

```bash
docker compose down -v
```

```bash
docker compose up -d
```

### Part A: watch a summary form, by hand

Fold early so it is easy to see: when 4 messages are open, fold all but the newest 2.

**Terminal 1.**

```bash
LAB_CHAT_SUMMARY_FOLD_AT=4 LAB_CHAT_SUMMARY_KEEP=2 ./mvnw spring-boot:run
```

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":1}`.

2. Tell it two facts.

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"my name is Daewon and my favorite number is 42"}'
```

You should see `{"runId":1}`.

3. Wait for the answer to end.

```bash
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon' | grep event:
```

You should see `event: done` after about 2 s.

4. Ask a second question.

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"what is my name?"}'
```

You should see `{"runId":2}`.

5. Wait for it to end.

```bash
curl -sN localhost:8080/runs/2/stream -H 'X-User-Id: daewon' | grep event:
```

You should see `event: done`. Now 4 messages are open, so turn 1 (prompt and answer) was
folded.

6. Read the summary.

```bash
docker compose exec postgres psql -U lab -c "SELECT through_message_id, content, input_tokens FROM summaries"
```

You should see:

```
 through_message_id |           content            | input_tokens
--------------------+------------------------------+--------------
                  2 | my name is Daewon and my ... |           42
```

The name survived. "favorite number is 42" did not: the summarizer keeps 6 words. It read
42 tokens (turn 1's prompt and answer, with their `user:` and `assistant:` labels) to write it, once.

7. Ask a third question.

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"what is my favorite number?"}'
```

You should see `{"runId":3}`.

8. Read exactly what the model got for it (the answer line is cut at 70 characters):

```bash
docker compose exec redis redis-cli GET context:last:1 | cut -c1-70
```

You should see:

```
summary: my name is Daewon and my ...
user: what is my name?
assistant: w001 w002 w003 w004 w005 w006 w007 w008 w009 w010 w011 w012
user: what is my favorite number?
```

The model is asked for the number, but nothing it reads holds it.

9. What each turn cost.

```bash
docker compose exec postgres psql -U lab -c "SELECT id, input_tokens, cached_tokens FROM runs ORDER BY id"
```

You should see:

```
 id | input_tokens | cached_tokens
----+--------------+---------------
  1 |           11 |             0
  2 |           47 |            11
  3 |           52 |             0
```

Run 2 started with all of run 1's prompt (11 tokens could come from a cache). Run 3 starts
with the new summary line, so its start changed: nothing to reuse. That is the price of a
fold, and why we fold in batches, not every turn.

**Terminal 1.** Ctrl+C.

### Part B: 50 turns, three ways

A small model's window (4,096 tokens), so 50 turns overflow it. No rate limit (this step
measures the context, not fairness), and 5 ms per token so each run takes about a minute.
Answer lengths do not depend on the speed.

For each of `replay`, `truncate` and `summary`:

**Terminal 1.** Start the app (here: replay; then the same with `truncate`, then `summary`):

```bash
LAB_CHAT_CONTEXT=replay LAB_INFERENCE_CONTEXT_WINDOW=4096 LAB_CHAT_LIMIT=none LAB_INFERENCE_PER_TOKEN_MS=5 ./mvnw spring-boot:run
```

**Terminal 2.**

1. Send the 50 turns.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/long-chat.js
```

You should see, for replay (the chat id differs):

```
time="..." level=info msg="chat 2, turn 33: chat too long for the model (4140 tokens, the limit is 4096): start a new chat" source=console
    first_413_turn.................: 33     min=0       max=33
    turns_done.....................: 32     0.910134/s
```

For truncate and summary: `all 50 turns answered`, `first_413_turn: 0`, `turns_done: 50`.

2. Input tokens at a few turns (the newest chat of the user `long-chat`):

```bash
docker compose exec postgres psql -U lab -c "WITH r AS (SELECT row_number() OVER (ORDER BY id) AS turn, input_tokens, cached_tokens FROM runs WHERE chat_id = (SELECT max(id) FROM chats WHERE user_id = 'long-chat')) SELECT turn, input_tokens AS input, cached_tokens AS cached FROM r WHERE turn IN (1, 10, 20, 30, 40, 50) OR turn = (SELECT max(turn) FROM r) ORDER BY turn"
```

You should see, for replay, the input growing every turn and almost all of it cached:

```
 turn | input | cached
------+-------+--------
    1 |    11 |      0
   10 |  1045 |    895
   20 |  2482 |   2411
   30 |  3673 |   3571
   32 |  4043 |   3871
```

3. The totals for the chat:

```bash
docker compose exec postgres psql -U lab -c "WITH c AS (SELECT max(id) AS id FROM chats WHERE user_id = 'long-chat') SELECT count(*) AS turns, sum(input_tokens) AS input, sum(cached_tokens) AS cached, sum(input_tokens - cached_tokens) AS not_cached, (SELECT coalesce(sum(input_tokens), 0) FROM summaries WHERE chat_id = (SELECT id FROM c)) AS summarizer FROM runs WHERE chat_id = (SELECT id FROM c)"
```

You should see, for replay:

```
 turns | input | cached | not_cached | summarizer
-------+-------+--------+------------+------------
    32 | 61946 |  57903 |       4043 |          0
```

4. What the model still knew on the last turn: the first line of its last prompt. Use the
   chat id k6 printed (here 2):

```bash
docker compose exec redis redis-cli GET context:last:2 | head -1 | cut -c1-80
```

You should see, for replay, `user: my name is Daewon and my favorite number is 42`. For
truncate, `assistant: w001 w002 ...`: the answer to turn 44, the oldest of the newest 12. For summary, `summary: my name is Daewon
and my ... / question 2: tell me more about ...`.

**Terminal 1.** Ctrl+C, and start the next one.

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
| Part A step 6 shows `(0 rows)` | The app was not started with `FOLD_AT=4`, or step 5 was skipped (the fold happens just before "done") | Ctrl+C, start it with both `LAB_CHAT_SUMMARY_...` variables, start again from step 1 with a new chat |
| Part A step 8 shows `(nil)` | More than 10 minutes passed (the last prompt expires), or the chat id differs | Send step 7 again with a new question and read it at once |
| Part B: replay answers all 50 turns | The app was started without `LAB_INFERENCE_CONTEXT_WINDOW=4096` (the default is 16,384) | Ctrl+C, start it with the four variables |
| Part B: `turns_done` stops early with 429 | The rate limit is on | Start the app with `LAB_CHAT_LIMIT=none` |
| Part B: numbers differ from these | An old database: ids and prompts differ, so answers differ | `docker compose down -v`, then `docker compose up -d` |

## Numbers

Raspberry Pi 5, one user, one chat, 50 turns (each prompt about 10 words, each answer 20-200
tokens). Context window 4,096 tokens. "Not cached" is what a server with a warm prefix cache
would still have to read. The summarizer column is what the summarizer read, over all its
folds.

| Context | Turns answered | Input at turn 10 / 20 / 30 / last | Input, total | Cached | Not cached | Summarizer read | Turn 1 on the last turn |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Replay | 32 (turn 33: 413, 4,140 tokens) | 1,045 / 2,482 / 3,673 / 4,043 | 61,946 | 57,903 (93%) | 4,043 | 0 | Both facts |
| Truncate (newest 12) | 50 | 918 / 662 / 855 / 499 | 34,258 | 892 (3%) | 33,366 | 0 | Neither |
| Summary (fold at 16, keep 4) | 50 | 368 / 1,026 / 1,040 / 1,538 | 36,633 | 27,643 (75%) | 8,990 | 7,523 | The name, not the number |

Replay's total covers only 32 turns: it could not go on. Truncate and summary move up and down
with the answer lengths in their window; replay only goes up.

## Quiz (multiple choice)

### Q1. Replay had the most of its input cached (93%). Why is it still the bad option?

- A) It stops at turn 33: the chat no longer fits the window, and the user must start over. And the cache helps only while it is warm: come back tomorrow, and turn 33 is read cold at 4,000+ tokens, every turn.
- B) The cached tokens were counted wrong: replay reads everything, so nothing can be cached.
- C) Replay sends more requests than the others.
- D) Replay loses the name and the number from turn 1.

<details><summary>Answer</summary>

**A.** Replay's prompt only ever grows at the end, which is the best case for a prefix cache.
But it keeps growing: it hit the 4,096-token window at turn 33, and a cache does not make the
window bigger. A cache is short-lived too (ours: 10 minutes), so a chat picked up later pays
for the whole history again. B is wrong: each replay prompt starts with the whole previous
one, so all of that could be reused. C is wrong: every option sends one request per turn.
D is wrong: replay is the only one that still had both facts.
</details>

### Q2. Truncate cached only 3%, though most of each prompt was in the previous one too. Why?

- A) The Redis key that holds the last prompt expired between turns.
- B) A prefix cache reuses only the **start** of a prompt. Truncation drops the oldest message every turn, so the start changes every turn, and nothing after it can be reused.
- C) The answers in truncate mode were longer.
- D) The truncate query reads newest first, so the messages are in the wrong order.

<details><summary>Answer</summary>

**B.** The model's state for a token depends on every token before it. Change the first
message, and everything after it must be read again, even if it is the same text. A is wrong:
the key lives 10 minutes, and the 50 turns took under a minute. C is wrong: answer lengths
do not change what can be reused. D is wrong: the query reads newest first only to use the
LIMIT, then puts the messages back in order.
</details>

### Q3. Why does the summary fold in batches (when 16 messages are open), not after every turn?

- A) Postgres cannot insert a summary row on every turn.
- B) The summarizer only works on 16 messages at a time.
- C) Every fold changes the start of the prompt (the summary line), which throws away what a prefix cache holds. Folding in batches keeps the start the same for several turns, and calls the summarizer once per batch instead of every turn.
- D) Folding every turn would lose more details.

<details><summary>Answer</summary>

**C.** Between folds, each prompt is the previous one plus the new messages (Part A: run 2
reused all of run 1's 11 tokens; run 3, just after a fold, reused none). That is why summary
reached 75% cached while truncate got 3%. A is wrong: one insert per turn is nothing for
Postgres. B is wrong: the fake summarizer takes any number of messages; 16 is our setting.
D is wrong: it keeps the same 6 words of each prompt either way; the difference is the cache
and the number of summarizer calls.
</details>

## What surprised us

- **Replay plus a prefix cache is cheap, while it lasts.** I expected replay to lose on every
  number. With a warm cache it read only 4,043 new tokens in 32 turns: 93% of its input
  could be reused. Real servers cache prefixes for exactly this reason. What kills replay is the window (turn
  33) and the cold start, not the warm case.
- **The fake answers fooled the cache count at first.** Every answer starts `w001 w002 ...`,
  so a word-by-word compare said two different answers were the same. Counting whole messages
  fixed it. Then a test that checked "42" was gone failed because of the token `w042`.
- **Our summary still grows**, about 8 tokens a turn (6 words of each prompt, plus `/`): 1,538
  tokens at turn 50, more than truncate's 499. A real summarizer would rewrite it shorter
  now and then. That is a rewrite of the start, so it should be rare too.
- **The summarizer is not free**: 7,523 tokens read over the chat, about a fifth of what the
  main model read. It is a cheaper model, but it has to run.
- **Review found a fold that could eat a waiting prompt.** With two prompts in one chat at
  once, the first run's fold could take in the second prompt before its run started; that run
  would then see its own question only as 6 words of summary. A run now uses only a summary
  that ends before its own prompt. Codex also caught that the summarizer's cost left out the
  `user:` / `assistant:` labels (one token per message); the numbers above include them.
- **The budget (step 7) charges an estimate.** It counts the prompt before it is saved; the
  worker records what the model really read. And cached tokens cost the same in our budget;
  real providers charge them much less.

## Not built: a real prefix cache

A real inference server (for example vLLM, with automatic prefix caching) keeps the model's
attention state (the KV cache) for prompt prefixes in GPU memory, in blocks of a few tokens.
A new prompt that starts with a cached block skips reading it: the first word comes sooner
and the GPU does less work. GPU memory is small, so old prefixes are evicted, and a chat that
comes back later is cold. That needs real GPUs. We only count what could be reused.

## What to understand

1. **What the model reads is a choice with three costs**: tokens per turn, what it still
   knows, and the window. Replay knows everything but grows every turn (4,043 at turn 32)
   and hits the wall at turn 33. Truncate stays flat (about 500-900) but forgot turn 1
   entirely. Summary stays roughly flat and keeps a lossy version (the name, not the number).
2. **A prefix cache rewards prompts whose start does not change.** Append-only prompts (replay,
   summary between folds) could reuse 75-93% of what they read; a sliding window reused 3%.
   So change the start rarely: fold in batches.
3. **Count every token, including the helpers.** The summary is cheaper per turn only once you
   also count what the summarizer read (7,523). Tokens per turn, cached tokens and summarizer
   tokens, in Postgres, turn "summaries are cheaper" into numbers you can check.
