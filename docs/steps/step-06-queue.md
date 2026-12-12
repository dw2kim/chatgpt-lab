# Step 06: Queue the GPUs (none / queue / bounded)

**Design link:** `docs/design/05-deep-dives.md` section 3, `docs/design/03-api.md`, ADR-0007
**Idea in one sentence:** Put waiting runs in one shared queue that free GPU slots pull from,
and cap its length, so overload gets a fast "no" (429) instead of an endless wait.

## What we built

- **`RunQueue`**: how a new run reaches a GPU slot. Pick one with `lab.chat.queue`:
  - `none` (`NoQueue`): what steps 2-5 did. Each run gets a thread at once, which waits for a
    free slot of **this** instance, in memory, with no limit.
  - `queue` (`RedisRunQueue`): a Redis list, `runs:queue`, of run ids. The Chat Service
    pushes (`RPUSH`). Each instance starts one worker per GPU slot (20); a worker takes the
    next run (`BLPOP`) the moment it is free. Workers **pull**, so any instance with a free
    slot takes the next run. No limit.
  - `bounded` (default): the same list, but at most `lab.chat.queue-max` (20) runs may wait.
    The next prompt gets **429 "at capacity, try again in a few seconds"**, and its message
    and run are deleted, and the chat's title and place in the list are put back, so the chat
    shows nothing of it.
- **One Lua script** checks the length and pushes in one step. Without it, 200 requests at
  once could all see "19 waiting" and all push.
- **`RunWorker`**: the generation code from `RunService`, moved. It needs only the run id:
  it rebuilds the prompt from Postgres, so any instance can take any run.
- `BoundedQueueTest`: 2 slots, room for 2 more, 8 prompts. At most 4 are taken; the rest get
  429 and leave no message and no run behind; every taken run gives one whole answer.
- `load/queue.js` (k6): counts accepted prompts and 429s, the time to the first word, and
  checks every answer: the stream must end with `done` and match the answer saved in Postgres.
  A 429 is an expected answer here, not an error.
- Every 2 s, while runs wait, the app logs `queue: N runs waiting`.

Different from the source: there, the queue sits between the Chat Service and separate GPU
servers. Here the workers live in the same app, one per fake slot. And **continuous
batching is notes only** (see "Not built" below): simulating it would change the fake model's
timing, so the numbers would no longer compare with steps 3-5.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. Part B adds **Terminal 3** = a second
copy of the app on port 8081. All in the `chatgpt-lab` folder, on branch `step-06-queue`.

The k6 commands are for a **Mac**. On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

Each k6 run takes about a minute. Your numbers will differ a little; the shape will not.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-06-queue
```

```bash
docker compose down -v
```

```bash
docker compose up -d
```

### Part A: no queue, then a queue. Same wait.

**Terminal 1.** Start the app with no queue (as in steps 2-5):

```bash
LAB_CHAT_QUEUE=none ./mvnw spring-boot:run
```

Wait for `Started LabApplication`.

**Terminal 2.** 200 users send a prompt at the same moment:

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/queue.js
```

You should see every prompt taken, and a long wait for the first word:

```
accepted.......................: 200
broken_answers.................: 0
time_to_first_word.............: min=2.2s  med=28.96s p(95)=52.57s max=56.57s
```

While it runs, Terminal 1 shows the line, hidden in the app's memory:

```
GPU slots busy 20/20, callers waiting 177
```

**Terminal 1.** Ctrl+C, then start it with the queue, no limit:

```bash
LAB_CHAT_QUEUE=queue ./mvnw spring-boot:run
```

**Terminal 2.** The same test:

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/queue.js
```

You should see almost the same wait. A queue does not add GPUs:

```
accepted.......................: 200
broken_answers.................: 0
time_to_first_word.............: min=553ms med=28.53s p(95)=52.53s max=54.97s
```

Terminal 1 now shows the line in Redis: `queue: 180 runs waiting`. While it runs, you can
count it yourself:

```bash
docker compose exec redis redis-cli LLEN runs:queue
```

### Part B: a second instance. Only the queue lets it help.

All requests still go to 8080. The question: can 8081's idle slots take some of them?

**Terminal 1.** Ctrl+C, then no queue again:

```bash
LAB_CHAT_QUEUE=none ./mvnw spring-boot:run
```

**Terminal 3.** A second copy, also no queue:

```bash
LAB_CHAT_QUEUE=none PORT=8081 ./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/queue.js
```

You should see the same wait as with one instance (`med=28.19s p(95)=54.17s`), and
Terminal 3 prints **nothing**: its 20 slots sat idle the whole time.

**Terminal 1 and Terminal 3.** Ctrl+C both, then start both with the queue:

```bash
LAB_CHAT_QUEUE=queue ./mvnw spring-boot:run
```

```bash
LAB_CHAT_QUEUE=queue PORT=8081 ./mvnw spring-boot:run
```

**Terminal 2.** The same test, still only to 8080:

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/queue.js
```

You should see the wait cut in half, and both terminals print `GPU slots busy 20/20`:

```
accepted.......................: 200
broken_answers.................: 0
time_to_first_word.............: min=557ms med=13.86s p(95)=25.66s max=28.01s
```

8081 took no requests, but its workers pulled runs from the shared list.

**Terminal 3.** Ctrl+C. Leave it stopped for the rest of the step.

### Part C: a full queue says 429

First by hand, with a tiny GPU: 1 slot, room for 1 waiting run, and slow tokens (500 ms
each), so the first answer takes about 100 s and you have time to type.

**Terminal 1.** Ctrl+C, then:

```bash
LAB_INFERENCE_SLOTS=1 LAB_CHAT_QUEUE_MAX=1 LAB_INFERENCE_PER_TOKEN_MS=500 ./mvnw spring-boot:run
```

The queue is `bounded`, the default.

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":N}`. Parts A-B made chats too, so N is large. Below, use your N
in place of `1`.

2. Send three prompts quickly, one after the other. The first takes the slot, the second
   waits, the third finds the queue full. (`-w` prints the HTTP status.)

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"explain the universe"}'
```

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"and the stars"}'
```

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"and the moon"}'
```

You should see (if all three go out within the 100 s the first answer takes):

```
{"runId":...} 202
{"runId":...} 202
{"timestamp":"...","status":429,"error":"Too Many Requests","message":"at capacity, try again in a few seconds","path":"/chats/1/messages"} 429
```

3. Look at the queue: one run id waiting.

```bash
docker compose exec redis redis-cli LRANGE runs:queue 0 -1
```

4. Look at the chat: "and the moon" is not there. A refused prompt leaves no trace. (The two
   answers show up only when they are done: about 100 s, then about 70 s more.)

```bash
curl -s localhost:8080/chats/1/messages -H 'X-User-Id: daewon'
```

Now the real size: 20 slots, 20 waiting.

**Terminal 1.** Ctrl+C, then the defaults:

```bash
./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/queue.js
```

You should see 20 + 20 taken, 160 told "no" at once, and a short wait for those taken:

```
accepted.......................: 40
broken_answers.................: 0
refused_429....................: 160
time_to_first_word.............: min=931ms med=2.85s p(95)=9.79s max=10.38s
```

Terminal 1 never shows more than `queue: 20 runs waiting (max 20)`.

### Part D: a minute of overload, with and without the bound

6 prompts per second for 60 s; the GPUs answer about 3.4 per second (step 3).

**Terminal 1.** Ctrl+C, then no queue:

```bash
LAB_CHAT_QUEUE=none ./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=steady -e RATE=6 grafana/k6 run -q - < load/queue.js
```

You should see the wait grow all minute long, by when the prompt was sent:

```
first_word_sent_0_20s..........: med=6.31s
first_word_sent_20_40s.........: med=20.28s
first_word_sent_40_60s.........: med=33.73s
```

**Terminal 1.** Ctrl+C, then the default (bounded):

```bash
./mvnw spring-boot:run
```

**Terminal 2.** The same test:

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=steady -e RATE=6 grafana/k6 run -q - < load/queue.js
```

You should see a flat wait, and the extra prompts told 429:

```
accepted.......................: 237
first_word_sent_0_20s..........: med=3.68s
first_word_sent_20_40s.........: med=5.65s
first_word_sent_40_60s.........: med=5.68s
refused_429....................: 123
```

### When you are done

**Terminal 1** (and Terminal 3). Ctrl+C.

**Terminal 2.**

```bash
docker compose stop
```

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| `connection refused`, `http_req_failed ... rate=100.00%` | k6 cannot reach the app | `curl -s localhost:8080/actuator/health` must say `UP`; on a Mac use `host.docker.internal` |
| Part B, no queue: Terminal 3 prints `GPU slots busy` | k6 sent requests to 8081 too | Use only `BASE_URL=...:8080` |
| A run never starts; `LLEN runs:queue` stays above 0 with no app running | Leftovers from a test you stopped | Start the app with a queue: its workers take them. Or `docker compose exec redis redis-cli DEL runs:queue` |
| `broken_answers` above 0 | Another copy of the app (another branch or terminal) shares Redis and takes runs from the queue | Stop every other copy: one app per terminal in this step |
| Part C: all three prompts get 202 | The first answer ended before the third prompt, so the waiting run moved to the slot and freed the queue | Send them faster, or use `LAB_INFERENCE_PER_TOKEN_MS=1000` |
| `Port 8081 was already in use` | An old second copy is still running | Ctrl+C it, or close that terminal |

## Numbers

20 GPU slots, fake model as before (first token 200 ms, then 50 ms per token, answers 20-200
tokens). Capacity is about 3.5 prompts per second per instance. Measured on a Raspberry Pi 5
(k6 and the apps on the same machine). 0 broken answers in every run.

**Burst: 200 users at once**

| Option | Instances | Accepted | 429 | First word med / p95 / max | Line seen in the logs |
| --- | --- | --- | --- | --- | --- |
| none | 1 | 200 | 0 | 29.0 / 52.6 / 56.6 s | 177 waiting (in memory) |
| queue | 1 | 200 | 0 | 28.5 / 52.5 / 55.0 s | 180 waiting (Redis) |
| none | 2 (all requests to 8080) | 200 | 0 | 28.2 / 54.2 / 57.0 s | 8081: never busy |
| queue | 2 (all requests to 8080) | 200 | 0 | 13.9 / 25.7 / 28.0 s | both 20/20 busy |
| bounded (20) | 1 | 40 | 160 | 2.9 / 9.8 / 10.4 s | 20 at most |

**Steady: 6 prompts per second for 60 s** (360 prompts)

| Option | Accepted | 429 | First word, sent 0-20 s | 20-40 s | 40-60 s |
| --- | --- | --- | --- | --- | --- |
| none | 361 | 0 | med 6.3 s | med 20.3 s | med 33.7 s |
| bounded (20) | 237 | 123 | med 3.7 s | med 5.7 s | med 5.7 s |

Bounded took 3.2 prompts per second: about what the GPUs can do. The rest got a 429 in a few
milliseconds instead of a 30 s wait.

## Not built: continuous batching

A real GPU does not run one answer per "slot". Making each token means reading the whole
model's weights from GPU memory; the math per token is small. So a GPU runs many answers in
one pass (a batch): it reads the weights once and makes one token for each of them. 8 answers
in a batch cost little more time per step than 1. **Continuous** batching swaps a finished
answer out and a new one in at every step, instead of waiting for the whole batch to end.
This is why the source's "one request per slot wastes GPU" matters: our fake 20 slots are a
GPU with batching turned off. It would raise capacity, not change the lesson: any capacity has
a limit, and beyond it you need a queue and a bound.

## Quiz (multiple choice)

### Q1. With one instance, the unbounded queue gave the same wait as no queue (28.5 s vs 29.0 s). So what did the queue buy?

- A) Nothing; a queue only helps under light load.
- B) More GPU slots, but they were not used.
- C) A shared line: any instance with a free slot pulls the next run (two instances halved the wait), and a line we can measure and cap.
- D) Faster tokens, because Redis is faster than the app's memory.

<details><summary>Answer</summary>

**C.** The queue adds no capacity, so with one instance nothing changes. With two, 8081's
workers pulled runs that 8080 took, and the median fell from 28.2 s to 13.9 s. And with the
line in one place, `LLEN` tells us how long it is, which is what the bound needs. A is wrong:
it is under heavy load that the queue matters. B is wrong: the queue adds no slots. D is
wrong: tokens come at the same 50 ms each; only where runs wait changed.
</details>

### Q2. Bounded queue, 6 prompts per second. Why does the wait stay flat at about 5.7 s instead of growing?

- A) The GPUs run faster when the queue is short.
- B) At most 20 runs wait, and they leave at about 3.4 per second, so no one waits much more than 20 / 3.4 = 6 s. Prompts beyond that get 429 instead of joining the line.
- C) k6 sends fewer prompts when it gets a 429.
- D) The bound drops the longest answers.

<details><summary>Answer</summary>

**B.** The line cannot grow past 20, and the wait is about the line's length divided by how
fast it moves. A is wrong: the fake GPU's speed never changes. C is wrong: `RATE=6` sends 6
per second no matter what (360 in total: 237 + 123). D is wrong: the queue does not look at
answers; it refuses the newest prompts.
</details>

### Q3. A prompt is refused with 429. What is in Postgres for it?

- A) The user message, and a run with status `failed`.
- B) The user message only.
- C) Nothing: the message and the run were written, then deleted when the queue said no, so the chat does not show a prompt that was never answered.
- D) A run with status `queued`, which a worker will pick up later.

<details><summary>Answer</summary>

**C.** We need the run id before we can offer it, so the message and run are written first;
when the Lua script says "full", `RunStore.forget` deletes both in one transaction (and puts
back the chat's title, which the prompt had set). A and B
are wrong: that would leave a prompt with no answer in the chat, and the next prompt would
send it to the model as context. D is wrong: a refused run never enters the queue, so no
worker would ever take it.
</details>

## What surprised us

- **The queue alone changed nothing** (one instance: 28.5 s vs 29.0 s). It was the second
  instance, with nothing sent to it, that showed what a queue is for: workers pull, so
  requests do not have to land where the free GPUs are.
- **Bounded still had a 9.8 s p95, not 6 s.** A run that waits must also wait for a slot to
  free, and an answer takes up to 10 s. The bound caps the line, not the time of the answer
  ahead of you.
- **A bound of 0 would refuse everything.** The idle workers sit in `BLPOP`, so the list is
  empty even when slots are free, and "length >= 0" is always true. The check counts only
  runs that wait, not free slots.
- **Shared Redis bites.** My first try had 20 broken answers: an app from another branch,
  sharing the same Redis, pulled 20 runs off the queue and sent their tokens over Pub/Sub.
  A shared queue has no idea who should take from it.
- **"Leaves no trace" was harder than deleting two rows** (found in review). Saving the prompt
  had also set the chat's title and moved the chat up the list; a refused first prompt kept its
  text as the title for good. `forget` now puts both back. The review also found that the load
  test passed an answer that ended early; it now compares with Postgres. (`load/stream.js`,
  from step 4, still has that gap.)
- **A worker that dies after `BLPOP` loses its run** (not handled; ADR-0007). It stays
  `queued` or `streaming` forever. A Stream consumer group (or `BLMOVE` to a "processing"
  list) would let another worker take it over.

## What to understand

1. A queue does not make the GPUs faster. It puts every waiting run in one place, so any free
   slot on any instance can pull the next one (two instances: 28.2 s -> 13.9 s median), and
   so the line can be measured.
2. Without a bound, overload means an endless wait: at 6/s the median grew from 6 s to 34 s
   within a minute. With a bound of 20 it stayed flat at about 6 s, and the excess got a
   429 in milliseconds.
3. The bound is a dial between waiting and refusing, and someone must choose it. It holds
   for everyone at once, so one heavy user can fill it: that is step 7 (fair sharing).
