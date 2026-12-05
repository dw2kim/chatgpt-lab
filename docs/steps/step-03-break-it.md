# Step 03: Break it

**Design link:** `docs/design/05-deep-dives.md` sections 1 and 3, ADR-0003
**Idea in one sentence:** Load the naive app: the first word comes with the last one (4-9 s
even when GPUs are free), and when users outnumber slots, the wait grows without limit.

## What we built

No new feature. Only ways to see the problem:

- `load/break-it.js`: a k6 script. Each user creates a chat and sends one prompt.
  - `MODE=burst USERS=200`: everyone at the same moment.
  - `MODE=steady RATE=6`: 6 new prompts per second for 60 s.
  - It splits each request's time into **generating** (worked out from the fake model's
    settings and the answer's token count) and **slot_wait** (the rest).
  - It has a threshold "first word under 500 ms". It fails on purpose.
- `SlotMonitor`: every 2 s, while anything is running, Terminal 1 prints
  `GPU slots busy 20/20, callers waiting 177`.

**Capacity, on paper:** 20 slots. An answer is 20-200 tokens, so about 5.6 s on average.
20 / 5.6 s = **about 3.5 prompts per second**. More than that, and someone has to wait.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. Both in the `chatgpt-lab` folder, on
branch `step-03-break-it`.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-03-break-it
```

Start on an empty database:

```bash
docker compose down -v
```

```bash
docker compose up -d
```

**Terminal 1.**

```bash
./mvnw spring-boot:run
```

Wait for `Started LabApplication`. Keep this terminal in view: the slot lines show up here.

The k6 commands below are for a **Mac** (Docker Desktop). On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

Every run ends with `ERRO ... thresholds on metrics 'time_to_first_word' have been
crossed`. That is expected: the design wants the first word under 500 ms.

### Part A: 20 users, 20 slots (enough GPUs)

**Terminal 2.** About 10 s.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=20 grafana/k6 run -q - < load/break-it.js
```

You should see (your numbers will be close, not equal):

```
'p(95)<500' p(95)=8.83s      (k6 marks this line with a red cross)
generating.....................: min=4.3s    med=6.67s   p(95)=8.75s   max=8.9s
slot_wait......................: min=57.28ms med=71.65ms p(95)=85.74ms max=87.42ms
time_to_first_word.............: min=4.36s   med=6.74s   p(95)=8.83s   max=8.98s
```

Nobody waits for a slot. The first word still takes 4 to 9 s. That is the blank screen.

On a Mac, `slot_wait` shows about 0.4-0.7 s instead of 0.07 s. That is not waiting: the
script counts everything except generation as wait, and Docker Desktop's network path plus a
cold JVM add that much. It shrinks on a second run.

### Part B: 200 users at once, 20 slots

**Terminal 2.** About 65 s.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=burst -e USERS=200 grafana/k6 run -q - < load/break-it.js
```

**Terminal 1** meanwhile. The line of waiting callers drains about 20 every 6 s:

```
GPU slots busy 20/20, callers waiting 177
GPU slots busy 20/20, callers waiting 156
...
GPU slots busy 20/20, callers waiting 16
```

**Terminal 2** at the end:

```
answered.......................: 200    3.173057/s
slot_wait......................: min=26.35ms med=25.86s   p(95)=50.96s max=53.15s
time_to_first_word.............: min=1.34s   med=30.53s   p(95)=56.06s max=1m2s
http_req_failed................: 0.00%  0 out of 400
```

No errors. The median user waits half a minute before seeing a word.

### Part C: steady load, under and over capacity

**Terminal 2.** 3 prompts per second (under 3.5/s). About 75 s.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=steady -e RATE=3 grafana/k6 run -q - < load/break-it.js
```

You should see the wait stay small in every 20 s window:

```
slot_wait_sent_0_20s...........: min=14.47ms med=26.91ms p(95)=1.48s  max=2.19s
slot_wait_sent_20_40s..........: min=7.79ms  med=20.42ms p(95)=1.61s  max=2.19s
slot_wait_sent_40_60s..........: min=9.65ms  med=22.11ms p(95)=1.23s  max=2.19s
```

Now 6 per second (over 3.5/s). About 110 s.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e MODE=steady -e RATE=6 grafana/k6 run -q - < load/break-it.js
```

You should see the wait grow with every window:

```
slot_wait_sent_0_20s...........: min=13.78ms med=5.28s  p(95)=11.15s max=12.76s
slot_wait_sent_20_40s..........: min=11.96s  med=19.04s p(95)=25.47s max=25.6s
slot_wait_sent_40_60s..........: min=24.87s  med=32.24s p(95)=38.53s max=39.04s
```

And Terminal 1 shows the line growing (`callers waiting 16 ... 66 ... 106 ... 130`), then
draining once k6 stops sending.

### When you are done

**Terminal 1.** Ctrl+C.

**Terminal 2.**

```bash
docker compose stop
```

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| `connection refused`, `http_req_failed ... rate=100.00%`, `chat created` 0% | k6 cannot reach the app: it is not running, or `--network host` was used on a Mac | `curl -s localhost:8080/actuator/health` must say `UP`; on a Mac use `-e BASE_URL=http://host.docker.internal:8080` |
| `request timeout` in k6 | A wait went past 300 s | You changed RATE or slots; lower RATE |
| Much bigger waits than below | An older run is still draining | Wait until Terminal 1 stops printing slot lines |
| `generating` looks wrong | You changed `lab.inference.*` | The script assumes 200 ms + 50 ms per token; edit its constants too |

## Numbers

20 slots. Fake model: first token 200 ms, then 50 ms per token, answers 20-200 tokens.
Measured on the cloud machine I ran this on.

**Burst: everyone at once.**

| Users | Answered | Failed | Slot wait med / p95 / max | First word med / p95 / max |
| --- | --- | --- | --- | --- |
| 20 | 20 | 0 | 0.07 / 0.09 / 0.09 s | 6.7 / 8.8 / 9.0 s |
| 200 | 200 | 0 | 25.9 / 51.0 / 53.2 s | 30.5 / 56.1 / 62 s |

**Steady: new prompts every second for 60 s.** Capacity is about 3.5 per second.

| Rate | Answered per s | Wait (sent 0-20 s) | Wait (sent 20-40 s) | Wait (sent 40-60 s) | First word p95 |
| --- | --- | --- | --- | --- | --- |
| 3/s | 2.8 | med 0.03 s | med 0.02 s | med 0.02 s | 10.1 s |
| 6/s | 3.4 | med 5.3 s | med 19.0 s | med 32.2 s | 44.3 s |

At 6/s the GPUs answer about 3.4 per second, so about 2.6 more arrive than leave, every
second. The line grows by that much each second, and so does the wait. It stops only
because k6 stops.

## Quiz (multiple choice)

### Q1. 200 users at once: 0 failed requests, every prompt answered. Why do we still call this broken?

- A) Users wait a median of 31 s, up to a minute, with a blank screen and no word on why. Nothing decides who to admit or says "we are busy".
- B) Some answers had missing tokens.
- C) The database ran out of connections.
- D) It is not broken; 0% failed means it works.

<details><summary>Answer</summary>

**A.** Success rate hides the wait. Every caller is let in and queued behind the slots with
no limit, so the last ones wait about 60 s. B is wrong: every answer was complete (the
invariant holds here). C is wrong: we never hold a connection while waiting (step 2). D
is the trap this step exists to show.
</details>

### Q2. Why does the wait keep growing at 6 prompts per second but stay flat at 3?

- A) Postgres gets slower as the messages table grows.
- B) The fake model slows down when it is busy.
- C) 20 slots finish about 3.5 answers per second. At 6/s, about 2.5 more arrive than finish every second, so the line only grows. At 3/s the slots keep up.
- D) k6 sends faster as the test goes on.

<details><summary>Answer</summary>

**C.** Arrivals above the service rate make the line grow linearly, for as long as the load
lasts: 5 s, then 19 s, then 32 s. A is wrong: a few hundred rows change nothing. B is
wrong: each slot always takes the same time per token (batching is step 6). D is wrong:
`constant-arrival-rate` sends exactly RATE per second.
</details>

### Q3. In Part A (20 users, 20 slots) nobody waited for a slot. Why was the first word still 4 to 9 s?

- A) The slot wait was really 4 s but k6 measured it wrong.
- B) The API is synchronous: it returns the answer only when the last token is made, so the first word arrives with the last.
- C) Creating the chat took most of the time.
- D) k6 adds a few seconds per request.

<details><summary>Answer</summary>

**B.** Even with a free GPU, time to first word = generation time = 200 ms + 50 ms per
token. A is wrong: the wait was 0.07 s (mostly HTTP and SQL). C is wrong: `POST /chats`
takes milliseconds. D is wrong: k6's own overhead is milliseconds.
</details>

## What surprised us

To fill in after you run it.

## What to understand

1. Two separate problems. **Blank screen:** even with free GPUs, the first word comes with
   the last (4-9 s). **Waiting:** when users outnumber slots, they queue (31 s median for
   200 users). Step 4 fixes the first, step 6 the second.
2. Capacity = slots / average answer time = 20 / 5.6 s, about 3.5 per second. Below it, the
   wait is flat. Above it, the wait grows for as long as the overload lasts. It is not a
   fixed delay.
3. 0% errors does not mean healthy. Letting everyone in with no limit turns overload into
   long silent waits. We need to say "busy, try later" (backpressure, step 6).
