# Step 05: Survive reconnects (Pub/Sub vs Redis Stream)

**Design link:** `docs/design/05-deep-dives.md` section 2, `docs/design/03-api.md`, ADR-0005
**Idea in one sentence:** Put each run's tokens in Redis under the run id, in a log that
remembers, so a reader can come back on any instance and continue after the last token it saw.

## What we built

- **`TokenChannel`**: how tokens travel from the generator to the stream reader. It is now in
  Redis, not in the app's memory. Pick one with `lab.chat.token-channel`:
  - `stream` (default, `RedisStreamChannel`): one Redis Stream per run, key `run:<id>:tokens`.
    The entry id is the token number: token 7 is entry `7-0`. The stream is capped
    (`MAXLEN ~ 1000`) and expires 60 s after the run ends.
  - `pubsub` (`PubSubChannel`): Redis Pub/Sub, channel `run:<id>:tokens`. Fire and forget.
    It is here to break the invariant on purpose.
- **`GET /runs/{id}/stream` takes `Last-Event-ID`**: the last token number the client saw.
  The stream continues after it. A browser's `EventSource` sends this header by itself when it
  reconnects. We send it by hand with curl and k6.
- **`?dropAfterMs=N`** (lab only): the server ends the response after about N ms, as if the
  connection dropped. k6 cannot cut a request halfway and keep what it got, so the server
  does the cutting.
- If the run had already ended when you connect, the rest of the answer comes from Postgres
  (the record), whichever channel is on.
- **`server.shutdown=immediate`**: stopping the app drops its open streams at once, like a
  crash. The default ("graceful") waited for the answer to finish: about 7 s in my test.
- `load/reconnect.js` (k6): every stream is dropped after `DROP_MS`, and the client
  reconnects after `PAUSE_MS` with the last id it saw. At the end it compares what was shown
  with the answer saved in Postgres, and counts missing and repeated tokens.
- The polling endpoint from step 4 is gone (ADR-0004 picked SSE). `load/stream.js` still
  works with `TRANSPORT=sse`.

Different from the source: there, GPU workers append tokens and Chat Service instances read
them. Here the instance that took the prompt also generates the answer: it plays the GPU
worker. So we can stop the instance that **serves** a stream (and see the reader move), but
stopping the one that **generates** ends the answer. That is a worker crash, not handled here.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. Part B adds **Terminal 3** = a second
copy of the app on port 8081. All in the `chatgpt-lab` folder, on branch
`step-05-reconnect`.

The k6 commands are for a **Mac**. On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-05-reconnect
```

```bash
docker compose down -v
```

```bash
docker compose up -d
```

**Terminal 1.** Start the app with slow tokens (150 ms instead of 50 ms), so a long answer
takes about 30 s and you have time to type in Parts A-C:

```bash
LAB_INFERENCE_PER_TOKEN_MS=150 ./mvnw spring-boot:run
```

Wait for `Started LabApplication`. The token channel is the Redis Stream (the default).

### Part A: drop the connection, come back, miss nothing

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":1}`.

2. Send a prompt with a long answer: 197 tokens, about 30 s.

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"explain the universe"}'
```

You should see `{"runId":1}`.

3. Follow it, but give up after 2 s (`--max-time 2`). This is our dropped connection.

```bash
curl -sN --max-time 2 localhost:8080/runs/1/stream -H 'X-User-Id: daewon'
```

You should see it start at `id: 1`, even if you were a few seconds late (the stream
remembers), and stop without `event: done`. I was 4 s late:

```
id: 1
data: w001
...
id: 36
data: w036
```

4. Come back, and tell the server the last id you saw (here 36; use yours).

```bash
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon' -H 'Last-Event-ID: 36'
```

You should see it continue at the very next token, up to the end:

```
id: 37
data: w037
...
id: 197
data: w197

event: done
data:
```

5. Look inside Redis (within 60 s of the end; after that the stream is gone). The first two
entries:

```bash
docker compose exec redis redis-cli XRANGE run:1:tokens - + COUNT 2
```

```
1-0
t
w001
2-0
t
w002
```

The entry id is the token number. The last two entries:

```bash
docker compose exec redis redis-cli XREVRANGE run:1:tokens + - COUNT 2
```

```
198-0
end
done
197-0
t
w197
```

How long it stays, in seconds (60 at most):

```bash
docker compose exec redis redis-cli TTL run:1:tokens
```

How big it is, in bytes:

```bash
docker compose exec redis redis-cli MEMORY USAGE run:1:tokens
```

You should see `7264`: about 37 bytes per token.

### Part B: the instance holding your stream dies

**Terminal 3.** A second copy of the app, on port 8081:

```bash
PORT=8081 ./mvnw spring-boot:run
```

Wait for `Started LabApplication`.

**Terminal 2.**

1. A new chat, and the prompt goes to the first instance (8080). That one generates it.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":2}`.

```bash
curl -s -X POST localhost:8080/chats/2/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"explain the universe"}'
```

You should see `{"runId":2}`.

2. Follow it through the **second** instance (8081). It works: the tokens are in Redis, not
in 8080's memory. 8080 generates; 8081 only serves the stream.

```bash
curl -sN localhost:8081/runs/2/stream -H 'X-User-Id: daewon'
```

**Terminal 3.** While tokens are still coming, press Ctrl+C.

**Terminal 2** stops in the middle, for example at:

```
id: 52
data: w052
```

3. Come back on the instance that is still alive, with your last id:

```bash
curl -sN localhost:8080/runs/2/stream -H 'X-User-Id: daewon' -H 'Last-Event-ID: 52'
```

You should see `id: 53` ... `id: 197`, then `event: done`. Nothing missing.

### Part C: the same with Pub/Sub (break it)

**Terminal 1.** Ctrl+C, then start it with Pub/Sub (still slow tokens):

```bash
LAB_INFERENCE_PER_TOKEN_MS=150 LAB_CHAT_TOKEN_CHANNEL=pubsub ./mvnw spring-boot:run
```

**Terminal 2.**

1. A new chat and the same prompt.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":3}`.

```bash
curl -s -X POST localhost:8080/chats/3/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"explain the universe"}'
```

You should see `{"runId":3}`.

2. Follow it for 2 s.

```bash
curl -sN --max-time 2 localhost:8080/runs/3/stream -H 'X-User-Id: daewon'
```

You should see it start **after** `id: 1`: I was 4 s late and it started at `id: 25`.
Tokens 1-24 were sent while nobody was listening. It stopped at `id: 36`.

3. Come back with your last id, before the answer ends (about 30 s after you sent it).

```bash
curl -sN localhost:8080/runs/3/stream -H 'X-User-Id: daewon' -H 'Last-Event-ID: 36'
```

I asked for 37 and got `id: 64` first: tokens 37-63 were sent while I was away. Pub/Sub
ignores `Last-Event-ID`. It has nothing to replay.

4. There is nothing in Redis to replay from:

```bash
docker compose exec redis redis-cli EXISTS run:3:tokens
```

You should see `0`.

5. But the record is whole: once the run is done, the same reconnect comes from Postgres.

```bash
curl -sN localhost:8080/runs/3/stream -H 'X-User-Id: daewon' -H 'Last-Event-ID: 36'
```

You should see `id: 37` ... `id: 197`, `event: done`. The holes were only on the screen of
whoever was watching live.

### Part D: count it, 20 users

Every stream is dropped after 1 s, and the client comes back 1 s later with its last id.
About 10 s each.

**Terminal 1.** Ctrl+C, then start it with Pub/Sub at normal speed (50 ms per token):

```bash
LAB_CHAT_TOKEN_CHANNEL=pubsub ./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/reconnect.js
```

You should see the invariant broken (the exact counts change from run to run):

```
broken_answers
'count==0' count=14     (k6 marks this line with a red cross)
answer_tokens..................: 1866
broken_answers.................: 14
missing_tokens.................: 779
reconnects_per_answer..........: min=1 med=1.5 p(95)=4 max=4
repeated_tokens................: 0
```

**Terminal 1.** Ctrl+C, then start it with the Redis Stream, normal speed:

```bash
./mvnw spring-boot:run
```

**Terminal 2.**

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 grafana/k6 run -q - < load/reconnect.js
```

```
broken_answers
'count==0' count=0      (green check)
answer_tokens..................: 1866
broken_answers.................: 0
missing_tokens.................: 0
reconnects_per_answer..........: min=1 med=1.5 p(95)=4 max=4
repeated_tokens................: 0
```

Optional, with Terminal 3 running again (`PORT=8081 ./mvnw spring-boot:run`): every request
goes to the other instance in turn.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080,http://host.docker.internal:8081 grafana/k6 run -q - < load/reconnect.js
```

You should see `missing_tokens: 0` again.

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
| Part A step 5 shows `(empty array)` or `TTL` says `-2` | The stream expired: 60 s after the end | Send a new prompt, and look within a minute |
| Part C: no hole after the reconnect | The answer had already ended, so it came from Postgres | Send the prompt again and reconnect sooner |
| Part B: the curl hangs, no new tokens | You stopped Terminal 1 (8080), the one generating: the answer stops for everyone | Stop Terminal 3 (8081), the one only serving the stream |
| `Port 8081 was already in use` | An old second copy is still running | Ctrl+C it, or close that terminal |
| A stream waits forever with no tokens | The instance generating that run died: the run stays `streaming` | Expected (worker crash, not handled). Send a new prompt |
| `{"runId":4}` instead of 1 | Old data | `docker compose down -v`, `docker compose up -d`, restart the app |

## Numbers

20 GPU slots, fake model as before. Every stream dropped after 1 s (`DROP_MS=1000`).
"Pause" = how long the client waits before reconnecting. "Broken" = what was shown differs
from the answer saved in Postgres. Measured on the cloud machine I ran this on.

**20 users (enough slots), one instance**

| Channel | Pause | Broken answers | Missing tokens | Repeated |
| --- | --- | --- | --- | --- |
| Pub/Sub | 0 s | 20 / 20 | 41 of 1,866 (2%) | 0 |
| Pub/Sub | 1 s | 14 / 20 | 779 (42%) | 0 |
| Pub/Sub | 3 s | 9 / 20 | 1,055 (57%) | 0 |
| Redis Stream | 0 s | 0 / 20 | 0 | 0 |
| Redis Stream | 1 s | 0 / 20 | 0 | 0 |
| Redis Stream | 3 s | 0 / 20 | 0 | 0 |

**Reconnect on the other instance** (two instances, requests take turns), pause 1 s

| Channel | Broken answers | Missing tokens |
| --- | --- | --- |
| Pub/Sub | 18 / 20 | 829 (44%) |
| Redis Stream | 0 / 20 | 0 |

**200 users (most wait for a slot)**, pause 1 s, median 13-14 reconnects per answer

| Channel | Broken answers | Missing tokens |
| --- | --- | --- |
| Pub/Sub | 192 / 200 | 8,445 of 19,850 (43%) |
| Redis Stream | 0 / 200 | 0 |

**Does Redis slow the first word down?** `load/stream.js`, SSE, 20 users: 249 / 267 ms
(med / p95), against 264 / 289 ms from memory in step 4. No. 200 users: median 23.6 s, the
same slot wait as before (step 6).

**Memory:** a 197-token answer is 198 entries, 7,264 bytes (about 37 bytes per token).

## Quiz (multiple choice)

### Q1. With Pub/Sub, the client reconnected with `Last-Event-ID: 58` and the next token it got was `w117`. Why?

- A) The server skipped tokens to catch up faster.
- B) `Last-Event-ID` was sent wrong; with the right header it would start at 59.
- C) Redis Pub/Sub delivers a message to whoever is subscribed at that moment and keeps nothing. Tokens 59-116 were published while nobody was subscribed.
- D) The model stopped and restarted at token 117.

<details><summary>Answer</summary>

**C.** Pub/Sub is fire and forget: there is no "after 58" to ask for, so `Last-Event-ID`
has nothing to work with. A is wrong: the server writes every message it receives. B is
wrong: the same header gives 59 with the Redis Stream. D is wrong: the saved answer in
Postgres has all 197 tokens.
</details>

### Q2. In Part B you stopped the instance serving your stream, and the other instance continued at the next token. What made that possible?

- A) The tokens live in Redis under the run id. The generator does not know who reads, so any instance can read from any token number.
- B) Sticky sessions sent you back to the same instance.
- C) Postgres saves every token as it is made.
- D) curl kept the missing tokens and sent them back.

<details><summary>Answer</summary>

**A.** The generator appends to `run:2:tokens`; whoever serves the stream reads from it with
`XREAD` after the last id. B is wrong: you deliberately went to the other instance. C is
wrong: Postgres gets the answer once, at the end (per-token durability is below the line).
D is wrong: the client only sends the last id it saw.
</details>

### Q3. The Redis Stream of a run is deleted 60 s after the run ends. A user opens the chat 10 minutes later. What do they see?

- A) `410 Gone`, as in step 4.
- B) The whole answer: it comes from Postgres, which is the record. The stream was only for live readers.
- C) Nothing, because the stream is gone.
- D) The first 60 seconds of the answer.

<details><summary>Answer</summary>

**B.** When a run has ended, the stream endpoint reads the saved answer from Postgres. A is
wrong: that was step 4 for a run that never finished. C and D are wrong: Redis holds only
short-lived state; losing it loses nothing that matters.
</details>

## What surprised us

- **Even an instant reconnect loses tokens with Pub/Sub**: pause 0 s, all 20 answers broken,
  about 2 tokens each. Between the old subscription closing and the new one starting, a
  token or two goes by.
- **A longer pause broke fewer answers** (9 at 3 s, 14 at 1 s) **but lost more tokens**
  (57% vs 42%). Short answers ended while the client was away, so its reconnect got the rest
  from Postgres, whole.
- **My first Pub/Sub reader repeated tokens.** It used Spring's shared subscription
  container, with readers coming and going all the time. Redis showed about 30 connections
  still subscribed to old runs, and tokens arrived twice (10,857 repeats in one run). One
  subscription per reader, closed with the reader, fixed it: 0 repeats since. A subscriber
  shared by thousands of streams is harder to get right than it looks.
- **Every waiting reader holds a Redis connection.** `XREAD BLOCK` blocks the connection, not
  just the thread, so readers get a pool (500 here). At real scale, one reader per instance
  would read many streams in one `XREAD`.
- **Keeping finished streams costs real memory.** About 7 KB per 200-token answer. At the
  source's 20k prompts per second, 60 s of finished streams is 1.2 million streams, about
  8.7 GB, only for late readers that Postgres could serve. Keep that time short.
- **Graceful shutdown waits for long streams.** On Ctrl+C, the app waited about 7 s for the
  open answer to finish before stopping. With reconnect working, dropping at once is fine.

## What to understand

1. Connections drop all the time (deploys, networks, a closed laptop). The fix is a token
   log that remembers: the client says "the last one I saw was 58", the server continues at
   59. Redis Stream: 0 missing in every run. Pub/Sub: 42% missing at a 1 s pause, and even
   instant reconnects lost tokens.
2. Keep the generator and the reader apart: the generator appends to a key named after the
   run, and any instance reads it. That is what lets the instance holding your stream die
   mid-answer without you noticing more than a reconnect.
3. Redis is working state; Postgres is the record. The stream is capped and expires 60 s after
   the end; anyone later gets the answer from Postgres. That is why the Pub/Sub holes were
   only on the live screen, never in the saved chat.
