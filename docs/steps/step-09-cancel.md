# Step 09: Cancel a run

**Design link:** `docs/design/05-deep-dives.md` section 6, `docs/design/03-api.md`, ADR-0010
**Idea in one sentence:** Stop is an explicit request, not a closed tab: it marks the run, the
GPU worker sees it within a few tokens and lets go of the slot, and what the user already saw
is kept as the answer.

## What we built

- **`POST /runs/{runId}/cancel`** -> 202 `{"runId":1,"status":"..."}`:
  - `cancelled`: the run had not reached a GPU yet. It ends right here: its stream ends with
    `event: cancelled`, no answer is saved, and its whole charge goes back to the user's
    budget (step 7).
  - `cancelling`: a GPU worker has it. A Redis key (`run:<id>:cancel`) tells the worker,
    which looks every 5 tokens (`CancelSignal`), then stops.
  - 409 `run already done` (or `failed`, `cancelled`); 404 for someone else's run.
- **The worker stops**: it throws from inside the token loop, which ends `generate()` and frees
  the GPU slot at once. It saves the words made so far as the assistant message, with status
  `cancelled`, then ends the stream with `event: cancelled`. The user pays only for those words.
- **The database decides who wins** when cancel and a worker meet: a queued run is cancelled
  only `WHERE status = 'queued'`, and a worker starts streaming only `WHERE status = 'queued'`.
  One of the two updates finds the row; the other finds nothing and backs off.
- Closing the stream is still **not** a cancel: the run goes on, and a reconnect gets the rest
  (step 5).
- `CancelTest`: a streaming run stops early, what was shown equals what was saved, a second
  cancel is 409, another user's is 404; a waiting run is cancelled at once with no answer, and
  stopping the running one lets the next one through.
- `load/cancel.js` (k6): 40 users at once on 20 slots, each with a long answer (190+ tokens,
  about 10 s). `MODE=finish`: everyone reads to the end. `MODE=stop`: everyone presses stop
  after 40 words.

Different from the source: the design says the worker "drops the sequence". We keep the words
already shown, like ChatGPT does when you press stop; a run stopped before its first word has
no answer at all.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. All in the `chatgpt-lab` folder, on
branch `step-09-cancel`.

The k6 commands are for a **Mac**. On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-09-cancel
```

```bash
docker compose down -v
```

```bash
docker compose up -d
```

### Part A: stop a waiting run and a running one, by hand

One GPU slot, and slow words (500 ms each), so a long answer takes about 100 s and you have
time to type.

**Terminal 1.**

```bash
LAB_INFERENCE_SLOTS=1 LAB_INFERENCE_PER_TOKEN_MS=500 ./mvnw spring-boot:run
```

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":1}`.

2. Ask for something long (this prompt gets a 194-word answer).

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"tell me a long story 50"}'
```

You should see `{"runId":1}`.

3. Watch it for 3 seconds, then "close the tab" (curl gives up after 3 s).

```bash
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon' --max-time 3 | tail -3
```

You should see the last word you got, about `data: w006`.

4. Did closing it stop the run?

```bash
docker compose exec postgres psql -U lab -c "SELECT id, status FROM runs"
```

You should see run 1 still `streaming`. The GPU is still working for nobody.

5. Open a second chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":2}`.

6. Send a prompt there. The only slot is busy, so it waits.

```bash
curl -s -X POST localhost:8080/chats/2/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"hi"}'
```

You should see `{"runId":2}`.

7. Stop the waiting one.

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/runs/2/cancel -H 'X-User-Id: daewon'
```

You should see `{"runId":2,"status":"cancelled"} 202`: it never reached the GPU, so it ended
right away.

8. Stop the running one.

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/runs/1/cancel -H 'X-User-Id: daewon'
```

You should see `{"runId":1,"status":"cancelling"} 202`: the worker stops within 5 words.

9. Read run 1's stream again (from the start; only the end is shown).

```bash
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon' | tail -6
```

You should see the last word (its number depends on how fast you typed; here `w060`), then:

```
event: cancelled
data:
```

10. What was saved?

```bash
docker compose exec postgres psql -U lab -c "SELECT r.id, r.status, r.output_tokens, m.token_count AS saved_words FROM runs r LEFT JOIN messages m ON m.run_id = r.id ORDER BY r.id"
```

You should see (your run 1 numbers differ, but the two columns match):

```
 id |  status   | output_tokens | saved_words
----+-----------+---------------+-------------
  1 | cancelled |            60 |          60
  2 | cancelled |             0 |
```

Run 1 kept the 60 words that were made; run 2 has no answer at all.

11. Stop it again.

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/runs/1/cancel -H 'X-User-Id: daewon'
```

You should see:

```
{"timestamp":"...","status":409,"error":"Conflict","message":"run already cancelled","path":"/runs/1/cancel"} 409
```

**Terminal 1.** Ctrl+C.

### Part B: 40 users, read to the end or press stop

**Terminal 1.** The normal settings (20 slots, 50 ms a word):

```bash
./mvnw spring-boot:run
```

**Terminal 2.**

1. Everyone reads to the end.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=finish grafana/k6 run -q - < load/cancel.js
```

You should see (no `broken_answers` line means 0):

```
    checks_succeeded...: 100.00% 40 out of 40
    gpu_words......................: 7843   360.221196/s
    time_to_first_word.............: avg=6.19s  min=877.71ms med=6.07s    max=11.66s p(90)=11.49s p(95)=11.58s
    time_to_last_word..............: avg=16.16s min=10.84s   med=16.09s   max=21.6s  p(90)=21.28s p(95)=21.45s
```

2. Everyone presses stop after 40 words.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=stop grafana/k6 run -q - < load/cancel.js
```

You should see:

```
    checks_succeeded...: 100.00% 80 out of 80
    gpu_words......................: 1750   318.789233/s
    stop_to_end....................: avg=177.3ms  min=54ms     med=209.5ms  max=278ms p(90)=265.1ms  p(95)=267.39ms
    time_to_first_word.............: avg=1.66s    min=402.87ms med=1.55s    max=3.11s p(90)=3.03s    p(95)=3.05s
    time_to_last_word..............: avg=3.89s    min=2.47s    med=3.78s    max=5.32s p(90)=5.28s    p(95)=5.31s
    words_after_stop...............: avg=2.325    min=0        med=3        max=4     p(90)=4        p(95)=4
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
| Part A step 4 says `done` | The app was started with the normal speed: the answer took 10 s | Ctrl+C, start it with both `LAB_INFERENCE_...` variables, start again from step 1 |
| Part A step 6 gives run 2 a slot (step 7 says `cancelling`) | The app has 20 slots | Start it with `LAB_INFERENCE_SLOTS=1` |
| Part A step 8 says 409 `run already done` | More than about 100 s passed since step 2 | Send step 2 again (it is run 3 then) and be quicker |
| Part B: `refused_429` lines | Leftovers from an earlier run fill the queue | Wait 20 s, or `docker compose exec redis redis-cli FLUSHALL` |

## Numbers

Raspberry Pi 5, 40 users at once on 20 slots, each answer 190-200 words (about 10 s on a
slot), all 40 accepted, 0 broken answers in both runs. "GPU words" is every word a slot made;
at 50 ms each it is GPU time.

| Mode | GPU words (GPU time) | First word med / p95 | Stream end med / max | Words after stop med / max | Stop to "cancelled" med / p95 |
| --- | --- | --- | --- | --- | --- |
| Read to the end | 7,843 (392 slot-s) | 6.07 / 11.58 s | 16.1 / 21.6 s | - | - |
| Stop after 40 words | 1,750 (88 slot-s) | 1.55 / 3.05 s | 3.8 / 5.3 s | 3 / 4 | 210 / 267 ms |

The first 20 users got a slot at once either way. The other 20 waited for one: about 11 s when
everyone read to the end, about 3 s when everyone pressed stop. That is the slot coming back.

## Quiz (multiple choice)

### Q1. In Part A, curl gave up after 3 s, yet run 1 was still `streaming`. Why does the server not stop it?

- A) It has not noticed yet; a few seconds later it would stop.
- B) A closed connection is not a stop. Connections drop for many reasons (a train tunnel, a deploy), and step 5 made sure the user can come back and get the rest. Only `POST /runs/{id}/cancel` means "stop".
- C) Because the run was the only one on the GPU.
- D) Because curl does not tell the server it closed.

<details><summary>Answer</summary>

**B.** If a dropped stream stopped the run, every flaky connection would lose its answer, and
the reconnect design of step 5 would be useless. The cost is that a closed tab keeps the GPU
busy until the answer ends. A is wrong: the server never stops a run on its own; it ran to the
end. C is wrong: the number of runs does not matter. D is wrong: even when the server sees the
connection close, it keeps going on purpose.
</details>

### Q2. The waiting users' first word went from 11.6 s (p95) to 3.1 s when everyone pressed stop. Why?

- A) The stop requests made the GPUs faster.
- B) The waiting users got a smaller queue limit.
- C) A stopped run frees its slot after about 2 s instead of 10 s, so the next run in the queue gets it 8 s sooner.
- D) Users who press stop skip the queue.

<details><summary>Answer</summary>

**C.** Each slot is busy for as long as its answer is being made. Stopping after 40 words cut
that from about 10 s to about 2 s, and the run waiting behind it started then. A is wrong: a
word still takes 50 ms. B is wrong: the queue limit (20) did not change, and nobody was
refused. D is wrong: the queue is first come, first served, stop or not.
</details>

### Q3. After pressing stop, users still got up to 4 more words. Why not 0?

- A) The worker looks for the stop signal every 5 words, not after every word, so up to 4 more can come out before it sees it.
- B) Redis delays the signal by about 200 ms.
- C) The words were already in the user's browser.
- D) The fake model ignores the first stop request.

<details><summary>Answer</summary>

**A.** Looking after every word would be 20 Redis calls per second per slot (400 a second with
20 slots), just to catch a rare stop. Every 5 words is 4 a second per slot, and the stop takes
at most 250 ms to land. B is wrong: Redis answers in about a millisecond. C is wrong: they
came after the stop; they were made after it. D is wrong: the first stop is the one that
counts; a second one gets 409.
</details>

## What surprised us

- **Stopping the model was one `throw`.** The fake model calls us for every word; throwing from
  there ends `generate()`, and its `finally` gives the slot back. No flag inside the model.
- **Cancel and the worker can race for a queued run.** The worker may take the run just as the
  user cancels it. Both now update the row only `WHERE status = 'queued'`, so exactly one wins,
  and the loser backs off (the worker stops before its first word).
- **Two things a review found (Codex on PR #12).** A cancelled queued run stayed in the Redis
  list and still counted toward `queue-max` until a worker skipped it, so a full queue kept
  refusing prompts; the cancel now also removes it (`LREM`). And a stopped answer did not
  fold the chat into its summary (only "done" did), so a chat stopped again and again grew
  until 413; the cancelled path now folds too.
- **The reply's field order changed between runs.** `Map.of` has no fixed order; a record
  keeps `runId` before `status`, so the expected output above stays true.
- **50 ms a word was too fast to type along.** A 194-word answer took 10 s, so by step 8 it
  was done (409). Part A uses 500 ms a word.
- **The invariant is "at most one answer" now.** A run stopped before its first word has none.
  What the user saw and what Postgres holds still match, word for word (0 broken in both runs).

## Not built here: a Stop button in the web client

That is step 9w (`docs/steps/step-09w-cancel-web.md`), using the same endpoint. On a real GPU server with continuous
batching, stopping a sequence also frees its KV-cache memory, so a new sequence can join the
batch; our fake model only has a slot counter.

## What to understand

1. **Stop must be its own request.** A closed tab looks the same as a train tunnel, and step 5
   made reconnects work, so the server cannot guess. The cost of guessing "keep going" is GPU
   time for nobody (Part A: run 1 kept streaming after curl left).
2. **Stopping gives the GPU back, and that is what other users feel.** Pressing stop after 40
   words cut GPU work by 78% (7,843 to 1,750 words) and the waiting users' first word from
   11.6 s to 3.1 s (p95).
3. **The signal is cheap and a little late on purpose.** A Redis key checked every 5 words
   costs 4 calls a second per slot and lands within 250 ms (up to 4 words after stop). The run's
   status in Postgres, updated only from the state we expect, decides who wins a race.
