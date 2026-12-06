# Step 04: Stream tokens (polling vs SSE)

**Design link:** `docs/design/05-deep-dives.md` section 1, `docs/design/03-api.md`, ADR-0004
**Idea in one sentence:** Send each token the moment it is made, instead of the whole answer
at the end: the first word drops from seconds to about 0.25 s.

## What we built

- **The Run** (`V2__runs.sql`): one attempt to produce an answer. Status `queued` ->
  `streaming` -> `done` (or `failed`). `messages.run_id` with a unique index: one run can
  never save two answers (the invariant, part 1).
- **`POST /chats/{id}/messages` returns `{ runId }` at once** (202). Generation runs in the
  background on a virtual thread; it no longer belongs to any HTTP request.
- **`TokenBuffer`**: the tokens of each running answer, in the app's memory. Both transports
  read from it, so the comparison is only about the transport.
- **`GET /runs/{id}/stream`** (SSE): one response held open; each token written and flushed
  the moment it exists (`id: 7` / `data: w007`), then `event: done`.
- **`GET /runs/{id}/tokens?after=N`** (polling): "anything after token N?" Answers at once.
- `load/stream.js`: k6, `TRANSPORT=sse|poll`, `POLL_MS`, and the same `MODE=burst|steady`
  as step 3. It checks every answer is `w001 w002 ... wN` (no gap, no repeat).

`load/break-it.js` was written for step 3's synchronous API. It no longer fits the API;
`load/stream.js` replaces it.

Different from the source: there, the worker streams to the Chat Service over gRPC, and the
polling option buffers tokens in Postgres or Redis. Here the model runs in the same app, and
both options read the same in-memory buffer.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. Both in the `chatgpt-lab` folder, on
branch `step-04-streaming`.

The k6 commands are for a **Mac**. On Linux, replace
`-e BASE_URL=http://host.docker.internal:8080` with `--network host`.

### 0. Once, before you start

**Terminal 2.**

```bash
git fetch origin
```

```bash
git checkout step-04-streaming
```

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

Wait for `Started LabApplication`. Above it: `Migrating schema "public" to version "2 - runs"`.

### Part A: watch it type

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":1}`.

2. Send a prompt. It comes back at once with a run id, not the answer.

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"hello, who are you?"}'
```

You should see `{"runId":1}`.

3. Follow the run. If you are quick (within 3 s), you see tokens appear one by one. If not,
send step 2 again and follow the new run id.

```bash
curl -sN localhost:8080/runs/1/stream -H 'X-User-Id: daewon'
```

You should see, growing every 50 ms:

```
id: 1
data: w001

id: 2
data: w002
...
id: 62
data: w062

event: done
data:
```

4. Time it: send a second prompt, then measure when the first byte arrives.

```bash
curl -s -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"tell me more"}'
```

```bash
curl -sN -o /dev/null -w 'first byte: %{time_starttransfer}s, whole answer: %{time_total}s\n' localhost:8080/runs/2/stream -H 'X-User-Id: daewon'
```

You should see `first byte: 0.20...s, whole answer: 4.4...s`. Same model, same 4.4 s
answer as step 2. The first word now comes after 0.2 s, not 4.4 s.

5. Polling, by hand: ask for what comes after token 60.

```bash
curl -s 'localhost:8080/runs/1/tokens?after=60' -H 'X-User-Id: daewon'
```

You should see `{"tokens":["w061","w062"],"next":62,"status":"done"}`.

6. The runs, and the answers that point at them.

```bash
docker compose exec postgres psql -U lab -c "SELECT id, message_id, status, input_tokens, output_tokens FROM runs ORDER BY id;"
```

You should see 2 runs, both `done`, with 62 and 84 output tokens.

### Part B: SSE vs polling, 20 users (enough GPU slots)

**Terminal 2.** Each run takes about 10 s.

1. SSE.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=sse -e USERS=20 grafana/k6 run -q - < load/stream.js
```

You should see the target met:

```
'p(95)<500' p(95)=288.77ms
requests_per_answer............: min=1        med=1        p(95)=1        max=1
time_to_first_word.............: min=216.05ms med=263.79ms p(95)=288.77ms max=289.61ms
whole_answer...................: min=4.4s     med=6.79s    p(95)=8.85s    max=8.97s
```

2. Polling every 300 ms.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=poll -e POLL_MS=300 -e USERS=20 grafana/k6 run -q - < load/stream.js
```

```
requests_per_answer............: min=16     med=23.5   p(95)=31      max=31
time_to_first_word.............: min=330ms  med=344ms  p(95)=360.7ms max=374ms
tokens_per_response............: min=1      med=6      p(95)=6       max=7
```

3. Polling every 1 s (fewer requests, later first word).

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=poll -e POLL_MS=1000 -e USERS=20 grafana/k6 run -q - < load/stream.js
```

```
'p(95)<500' p(95)=1.04s      (k6 marks this line with a red cross)
requests_per_answer............: min=6        med=8      p(95)=10      max=10
time_to_first_word.............: min=1.03s    med=1.04s  p(95)=1.04s   max=1.05s
tokens_per_response............: min=1        med=20     p(95)=20      max=20
```

### Part C: 200 users (more than the slots)

**Terminal 2.** About 65 s each.

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=sse -e USERS=200 grafana/k6 run -q - < load/stream.js
```

```
time_to_first_word.............: min=230.19ms med=23.91s   p(95)=51.03s max=53.7s
http_req_failed................: 0.00%  0 out of 600
```

```bash
docker run --rm -i -e BASE_URL=http://host.docker.internal:8080 -e TRANSPORT=poll -e POLL_MS=300 -e USERS=200 grafana/k6 run -q - < load/stream.js
```

```
empty_polls....................: 16983  271.248565/s
requests_per_answer............: min=5        med=103    p(95)=188.1  max=206
time_to_first_word.............: min=297ms    med=25.89s p(95)=50.35s max=53.73s
http_reqs......................: 21250  339.400106/s
```

Streaming did not help the users who wait for a slot (Terminal 1 shows `callers waiting`
again). And while they wait, polling users keep asking: 80% of the requests came back empty.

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
| `curl` shows the whole answer at once | The run had already finished | Send a new prompt and follow it within 3 s |
| `{"runId":3}` instead of 1 | Old data | `docker compose down -v`, `docker compose up -d`, restart the app |
| `410 Gone` from the stream | The app restarted while that run was going: its live tokens and its generation are gone, and the run stays `streaming` forever | Expected in this step (I tried it). Step 5 moves tokens out of the app |

## Numbers

20 slots, fake model as before. "First word" = from sending the prompt to the first token
on the client. Measured on the cloud machine I ran this on.

**20 users (no waiting for slots)**

| Transport | First word med / p95 | Whole answer med | Requests per answer (med) | Tokens per response | Broken answers |
| --- | --- | --- | --- | --- | --- |
| Step 3: synchronous | 6.74 s / 8.83 s | 6.74 s | 1 | all | 0 |
| SSE | 264 / 289 ms | 6.79 s | 1 | 1 | 0 |
| Polling, 300 ms | 344 / 361 ms | 6.87 s | 23.5 | 6 | 0 |
| Polling, 1 s | 1040 / 1040 ms | 7.06 s | 8 | 20 | 0 |

In a burst all users start together, so their polls line up: first poll at 0 ms (empty),
second at 300 ms. Real users start at random times: polling adds 0 to one interval, on
average half of it, to the first word.

**200 users (more than the 20 slots)**

| Transport | First word med / p95 | Total requests | Empty polls |
| --- | --- | --- | --- |
| SSE | 23.9 s / 51.0 s | 600 | - |
| Polling, 300 ms | 25.9 s / 50.4 s | 21,250 | 16,983 |

## Quiz (multiple choice)

### Q1. Same fake model, same 4.4 s answer as step 2. Why does the first word now arrive after 0.2 s?

- A) The model got faster.
- B) The server writes and flushes each token the moment the model makes it, instead of returning the whole answer at the end.
- C) The answer is shorter now.
- D) Postgres is no longer in the path.

<details><summary>Answer</summary>

**B.** Generation is unchanged (whole answer still 4.4 s). Only delivery changed: the first
token is made after 200 ms and is sent right then. A and C are wrong: same settings, same
token count. D is wrong: the prompt, the run and the answer are still saved in Postgres.
</details>

### Q2. 200 users polling every 300 ms made 21,250 requests, and 16,983 came back empty. Why so many empty?

- A) The poll endpoint is broken and drops tokens.
- B) k6 polls faster than 300 ms.
- C) Polling is fine; empty answers cost nothing.
- D) Most users were waiting for a GPU slot. They kept asking every 300 ms and there was nothing to give them yet.

<details><summary>Answer</summary>

**D.** A user waiting 25 s for a slot polls about 80 times before the first token exists.
Each poll is a full request plus an ownership check in Postgres. A is wrong: 0 broken
answers. B is wrong: k6 sleeps 300 ms between polls. C is wrong: each empty poll is still
an HTTP request and a SQL query, for nothing.
</details>

### Q3. With SSE and 200 users, the median first word is still about 24 s. Why?

- A) Streaming fixes delivery, not capacity. 20 slots, 200 users: most wait for a slot before their first token is even made.
- B) SSE connections are slow to open.
- C) The token buffer is too small.
- D) 200 open connections overload the server.

<details><summary>Answer</summary>

**A.** The first 20 users got their first word in about 0.23 s; the rest waited in line, as
in step 3. Queueing and backpressure are step 6. B is wrong: an SSE request is a plain GET.
C is wrong: the buffer has no size limit. D is wrong: an open connection is a sleeping
virtual thread, and 0 requests failed.
</details>

## What surprised us

To fill in after you run it.

## What to understand

1. Streaming changes when tokens are delivered, not how fast they are made: same model,
   first word 6.7 s -> 0.26 s, whole answer unchanged.
2. Polling pays for every question, answered or not: a late first word (up to one interval),
   lumpy text, and requests that grow with the wait (21,250 for 200 users). SSE: one request
   per answer.
3. The Run decouples generation from the request: `POST` returns at once, tokens wait in a
   buffer. That buffer is in one app's memory, so a restart loses live tokens (step 5), and
   streaming does nothing for users waiting for a GPU slot (step 6).
