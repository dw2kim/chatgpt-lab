# Step 09w: Stop in the browser

**Design link:** `docs/design/05-deep-dives.md` section 6, step 9's notes, ADR-0010
**Idea in one sentence:** A Stop button that calls step 9's cancel, and a status line that
shows what stop cost: the words that still came, and how long until the stream ended.

A companion ("w") step, like 05w and 08w. It adds no backend code and uses only step 9's API.
It also fixes three web bugs found in a review (see "Review fixes").

## What we built

- **Stop button.** While an answer streams, **Send** becomes **Stop**. It calls
  `POST /runs/{id}/cancel`, then keeps reading the stream until `event: cancelled`.
- **The status line after a stop:**
  `run 4: cancelled · ... · stop at word 40, +5 after, ended in 264 ms · matches Postgres: yes`.
  "+5 after" is the words that came after the click; "ended in" is click to `event: cancelled`.
- **Stopping a waiting run** ends it at once, with no answer (`tokens 0`, `matches Postgres:
  yes` because both are empty).
- **Fill stops too:** a stopped run is not `done`, so step 8's Fill loop ends there.
- **Leaving a chat is still not a stop.** The page stops reading; the run goes on (step 9 Q1).

## Review fixes

Found by driving the page in headless Chromium, each one reproduced before it was fixed.

| Bug | How we saw it | Fix |
| --- | --- | --- |
| One failed reconnect and the page gave up for good: stuck on `streaming`, while the server finished the answer | Fail the 2nd stream request at the network level ("Drop every 1 s") | A network error or a 5xx is a dropped connection: wait 1 s, reconnect with `Last-Event-ID`. Only a 4xx or our own abort stops it. |
| Leaving a chat mid-answer threw an uncaught `AbortError` | `pageerror: signal is aborted without reason` | `send()` catches it and returns `left` |
| Enter twice on a slow network started **two** runs | Add 300 ms to `POST /messages`, press Enter twice: 2 user messages | Send is blocked from the click until the `runId` is back |
| Typing a user name reloaded the chat list on every key | `GET /chats` once per letter | The user changes on Enter or when you leave the box |
| A 404 in the console on every load | `/favicon.ico` | An empty icon in `index.html` |

With the reconnect fix: one forced network error, `Drop every 1 s`, 154-word answer ->
15 reconnects, 0 gaps, 0 repeats, `matches Postgres: yes`.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. **Terminal 3** = the web client.
All in the `chatgpt-lab-09w` folder (a worktree), on branch `step-09w-cancel-web`. It is
built on `step-09-cancel`, so the step 9 backend is already here.

### 0. Once, before you start

**Terminal 2.**

```bash
cd ~/Repository/chatgpt-lab-09w
```

```bash
git branch --show-current
```

You should see `step-09w-cancel-web`.

```bash
docker compose down -v
```

```bash
docker compose up -d
```

If you get `port is already allocated`, run `docker compose down` in the `chatgpt-lab`
folder first, then `docker compose up -d` here.

**Terminal 3**, once:

```bash
cd ~/Repository/chatgpt-lab-09w
```

```bash
npm --prefix web install
```

You should see `found 0 vulnerabilities`.

### Part A: stop a running answer

**Terminal 1.** One GPU slot, 200 ms a word, so you have time to click:

```bash
LAB_INFERENCE_SLOTS=1 LAB_INFERENCE_PER_TOKEN_MS=200 ./mvnw spring-boot:run
```

Wait for `Started LabApplication`.

**Terminal 3.**

```bash
npm --prefix web run dev
```

Open http://localhost:5173/. User `daewon`. Click **+ New chat**, send
`tell me a long story 50`. After about 10 words, click **Stop**.

You should see (your word number differs):

`run 1: cancelled · TTFT 394 ms · tokens 10 · ... · stop at word 10, +0 after, ended in 162 ms · matches Postgres: yes`

The 10 words stay as the answer. **Send** is back.

### Part B: stop a waiting answer

**Terminal 2.** Another user takes the only slot for about 40 s:

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: hog'
```

You should see `{"chatId":2}`.

```bash
curl -s -X POST localhost:8080/chats/2/messages -H 'X-User-Id: hog' -H 'Content-Type: application/json' -d '{"content":"tell me a long story 50"}'
```

You should see `{"runId":2}`.

**Browser.** Click **+ New chat**, send `tell me a long story 50`. No words come: it waits for
the slot. Click **Stop**.

You should see:

`run 3: cancelled · TTFT - ms · tokens 0 · ... · stop at word 0, +0 after, ended in 25 ms · matches Postgres: yes`

It never reached a GPU, so it ended at once, with no answer.

**Terminal 2.** Free the slot again:

```bash
curl -s -w ' %{http_code}\n' -X POST localhost:8080/runs/2/cancel -H 'X-User-Id: hog'
```

You should see `{"runId":2,"status":"cancelling"} 202`.

```bash
docker compose exec postgres psql -U lab -c "SELECT r.id, r.status, r.output_tokens, m.token_count AS saved_words FROM runs r LEFT JOIN messages m ON m.run_id = r.id ORDER BY r.id"
```

You should see:

```
 id |  status   | output_tokens | saved_words
----+-----------+---------------+-------------
  1 | cancelled |            10 |          10
  2 | cancelled |            20 |          20
  3 | cancelled |             0 |
```

Run 2's numbers depend on how fast you were. If it still says `streaming`, wait a second
and run the query again.

### Part C: leaving is not stopping

**Browser.** In a chat, send `tell me a long story 50`. After about 10 words, click
**another chat** in the list. Wait 45 s, then click back.

You should see the whole answer, ending `w191 w192 w193 w194`. The run went on without you.

### Part D: words after stop, at normal speed

**Terminal 1.** Ctrl+C, then the normal settings (20 slots, 50 ms a word):

```bash
./mvnw spring-boot:run
```

**Browser.** Reload the page, send `tell me a long story 50`, click **Stop** when you see
about 40 words.

You should see about `+5 after, ended in 264 ms`. At 50 ms a word, the worker's check every
5 words lets a few more out (step 9 Q3).

### When you are done

Ctrl+C in Terminal 3 and Terminal 1. **Terminal 2:**

```bash
docker compose stop
```

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| No **Stop** button | The answer already ended | Use `tell me a long story 50` and the slow settings of Part A |
| Part B gets words at once | The app has 20 slots | Start it with `LAB_INFERENCE_SLOTS=1` |
| `refused, 409: run already done` | The answer ended just before your click | Nothing to stop; send again |
| `refused, 502` or nothing loads | The app on :8080 is not running | Start it in Terminal 1 |
| `port is already allocated` | Containers from the `chatgpt-lab` folder are running | `docker compose down` there |

## Numbers

Driven in headless Chromium through the Vite proxy, Raspberry Pi 5, one browser, a fresh
database.

| Case | Speed | Words shown at stop | Words after stop | Stop to end | Saved |
| --- | --- | --- | --- | --- | --- |
| Running (Part A) | 200 ms / word, 1 slot | 10 | 0 | 162 ms | 10 words |
| Waiting (Part B) | 200 ms / word, 1 slot | 0 | 0 | 25 ms | nothing |
| Running (Part D), 5 tries | 50 ms / word, 20 slots | 40 | 5, 5, 5, 0, 5 | 263-275 ms (27 ms for the 0) | 40-45 words |
| Leave, come back after 45 s (Part C) | 200 ms / word | - | - | - | 194 words, `done` |

All runs: 0 gaps, 0 repeats, `matches Postgres: yes`.

## Quiz (multiple choice)

### Q1. Part D shows `+5 after`, but step 9 said "up to 4 more words". Which is right?

- A) Step 9 is wrong: the worker always makes 5 more.
- B) Both. The worker checks before words 41, 46, ...; a stop that lands just after the check
  at 40 lets 41-45 out. Word 41 was already on its way when you clicked, so the server counts
  up to 4 after it got the stop, and the browser counts up to 5 after the click.
- C) The browser drops the first stop request.
- D) The Vite proxy adds a word.

<details><summary>Answer</summary>

**B.** Where you start counting matters: the click is earlier than the moment the server
reads the Redis key. A is wrong: one try had `+0`, when the stop landed just before a check.
C is wrong: one stop request per click, and it got 202. D is wrong: a proxy forwards
words, it does not make them.
</details>

### Q2. Before the fix, one failed reconnect left the page on `streaming` for good. What did the server do meanwhile?

- A) It stopped the run, because no one was reading.
- B) It finished the answer and saved it; only the page did not know.
- C) It saved half the answer.
- D) It marked the run `failed`.

<details><summary>Answer</summary>

**B.** A closed stream is not a stop (step 9), so the run went on and Postgres got the whole
answer. The bug was only in the client, which is why the fix is "reconnect with
`Last-Event-ID`", not a server change. A, C, D: nothing on the server sees the reader go.
</details>

### Q3. Why block Send from the click until the `runId` comes back, and not only while words stream?

- A) To save a request.
- B) Because the server refuses a second prompt with a 409.
- C) On a slow network the gap between click and `runId` is long enough for a second Enter, and
  each Enter is a new run that costs a GPU slot.
- D) Because the browser can only hold one stream.

<details><summary>Answer</summary>

**C.** With 300 ms of latency, two Enters made two runs. The server takes both: it does not
know the second was a mistake (so B is wrong). A: it is about a GPU slot, not a request. D: a
browser can hold several streams.
</details>

## What surprised us

- **The run view had to move into a ref.** The token loop and the Stop button both change the
  same run; with only React state, each kept its own stale copy and Stop's "cancelling" was
  overwritten by the next word.
- **"Words after stop" depends on where you count.** k6 in step 9 measured up to 4; the
  browser sees up to 5 (Q1).
- **Two backend gaps showed up while testing (not fixed here, a web step changes no backend):**
  - A run whose app is killed mid-answer stays `streaming` forever. Nobody marks it failed,
    so the browser waits forever too, even with the reconnect fix.
  - A second app that failed to start ("port 8080 in use") still took a run off the Redis
    queue before it died; that run stays `queued` forever. Its GPU worker started before the
    app was ready.

  Both break "even across Chat Service restarts". A lease on the run (a worker renews it; an
  expired one is failed or put back on the queue) would fix both. That would be its own step.

## What to understand

1. **Stop is a request; closing is not.** The Stop button calls the API. Leaving a chat only
   stops *reading*, and the answer is still there when you come back (Part C).
2. **Stop is not instant, and that is fine.** A few more words (0 to 5) and about 250 ms at
   50 ms a word. That is the price of checking Redis every 5 words, not every word.
3. **A client that "survives drops" must treat every drop the same.** A clean end, a reset and
   a failed reconnect are all "reconnect with `Last-Event-ID`". Treating one of them as fatal
   left the page stuck while the server had the whole answer.
