# Step 02: The naive app

**Design link:** `docs/design/04-high-level-design.md` sections 1 and 2, ADR-0003
**Idea in one sentence:** The simplest ChatGPT that works: save the prompt, call the model,
wait for the whole answer, save it, return it.

## What we built

- `lab.inference.FakeModel`: plays the GPUs (ADR-0003). 20 slots. First token after
  200 ms, then 1 token per 50 ms. Answers are numbered words `w001 w002 ...`, 20 to 200
  of them, the same for the same prompt. When all slots are busy, a caller waits.
- `lab.chat`: `POST /chats`, `POST /chats/{id}/messages`, `GET /chats`,
  `GET /chats/{id}/messages`. The caller is the `X-User-Id` header.
- `V1__chat.sql`: `users`, `chats`, `messages`.
- Context carry-over: every prompt sends the whole chat so far to the model.
- The template's `/status` endpoint is gone. The health check is `/actuator/health`.

Two short transactions, not one long one: save the prompt (commit), call the model (no
transaction, seconds), save the answer (commit). A transaction must never stay open while
the model runs.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. Both in the `chatgpt-lab` folder.

### 0. Once, before you start

**Terminal 2.**

1. Get the branch.

```bash
git fetch origin
```

```bash
git checkout step-02-naive-app
```

2. Check Java. You should see `openjdk version "25...`.

```bash
java -version
```

3. Start Postgres and Redis on an empty database, so your ids and numbers match the ones
below.

```bash
docker compose down -v
```

```bash
docker compose up -d
```

You should see `Container chatgpt-lab-postgres-1 Started` and the same for redis.

### Part A: send a prompt, wait for the whole answer

**Terminal 1.** Start the app:

```bash
./mvnw spring-boot:run
```

Wait for `Started LabApplication in ... seconds`. Above it you should see
`Migrating schema "public" to version "1 - chat"`.

**Terminal 2.**

1. Create a chat.

```bash
curl -s -X POST localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"chatId":1}`.

2. Send a prompt. Watch the screen: nothing for about 3 seconds, then all of it at once.

```bash
curl -s -w '\ntime: %{time_total}s\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"hello, who are you?"}'
```

You should see `{"id":2,"chatId":1,"role":"assistant","content":"w001 w002 ... w062",
"tokenCount":62,...}` and then `time: 3.3...s`.

3. Send a follow-up. The model now gets the whole chat, so this is a different prompt with
a different answer length.

```bash
curl -s -w '\ntime: %{time_total}s\n' -X POST localhost:8080/chats/1/messages -H 'X-User-Id: daewon' -H 'Content-Type: application/json' -d '{"content":"tell me more"}'
```

You should see `"tokenCount":84` and `time: 4.4...s`.

### Part B: read it back

**Terminal 2.**

1. The sidebar: your chats, most recent first. The title is the first prompt.

```bash
curl -s localhost:8080/chats -H 'X-User-Id: daewon'
```

You should see `{"items":[{"id":1,"title":"hello, who are you?",...}],"nextCursor":null}`.

2. Someone else asks for your chat.

```bash
curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/chats/1/messages -H 'X-User-Id: mallory'
```

You should see `404`. Someone else's chat looks the same as no chat.

3. Look at the table.

```bash
docker compose exec postgres psql -U lab -c "SELECT id, chat_id, role, token_count, left(content, 30) AS content FROM messages ORDER BY id;"
```

You should see 4 rows: user (4 tokens), assistant (62), user (3), assistant (84).

### When you are done

**Terminal 1.** Stop the app with Ctrl+C.

**Terminal 2.** Stop Postgres and Redis (keeps the data):

```bash
docker compose stop
```

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| `release version 25 not supported` | Maven uses an older Java | Install Java 25 and point `JAVA_HOME` at it |
| `Connection refused` from the app at start | Postgres is not up | `docker compose up -d`, then start the app again |
| `{"chatId":3}` instead of 1, other token counts | Old data in the database | `docker compose down -v`, `docker compose up -d`, restart the app |
| `400` on send | Missing `X-User-Id` header or empty `content` | Copy the command exactly |

## Numbers

One user, one request at a time. Time = what curl measured on the cloud machine I ran this
on. Model time = 200 ms + 1 ms per 10 input tokens + 50 ms per token after the first.

| Prompt | Input tokens (words) | Answer tokens | Model time | Measured | Time to first word |
| --- | --- | --- | --- | --- | --- |
| "hello, who are you?" | 5 | 62 | 3250 ms | 3.31 s | 3.31 s |
| "tell me more" (with history) | 72 | 84 | 4357 ms | 4.41 s | 4.41 s |

The last column is the point: **time to first word = total time.** The design wants it
under 500 ms. Step 3 shows how bad it gets with many users; step 4 fixes it.

Input tokens grow too: the second prompt carries the first turn. Every turn re-sends the
whole chat (step 8).

## Quiz (multiple choice)

### Q1. The answer has 62 tokens and the request took 3.3 s. When did the user see the first word?

- A) After 200 ms, when the model made the first token.
- B) After 250 ms: the first token plus one more.
- C) After about 3.3 s, together with all the other words.
- D) It depends on the user's network speed only.

<details><summary>Answer</summary>

**C.** The Chat Service collects every token and returns one HTTP response at the end, so
the first word arrives with the last. A is when the *model* made it, but nobody sent it
to the user. B is the same mistake. D is wrong: on localhost the network adds about
nothing; the 3.3 s is all generation.
</details>

### Q2. Why is `ChatService.send` not one `@Transactional` method?

- A) `JdbcClient` cannot run two statements in one transaction.
- B) The transaction would stay open for the whole generation (seconds), holding a database
  connection. A few slow answers would use up the connection pool for everyone.
- C) Postgres does not allow an INSERT and an UPDATE in one transaction.
- D) It makes the model generate faster.

<details><summary>Answer</summary>

**B.** The pool has 10 connections by default. Hold one for 3-10 s per request and 10
users block everyone else, even people only listing chats. So: one short transaction to
save the prompt, no transaction during the model call, one short one to save the answer.
A and C are false (`addMessage` does an UPDATE and an INSERT in one transaction). D:
the model does not know about transactions.
</details>

### Q3. The fake model has 20 slots. 25 users send a prompt at the same moment. What happens to the last 5?

- A) They get a 503 "GPU full" right away.
- B) The model runs all 25 at once, each a bit slower.
- C) Their requests are dropped and never answered.
- D) They wait for a free slot. Their time is the wait plus their own generation.

<details><summary>Answer</summary>

**D.** ADR-0003, option B: a caller waits for a slot with no limit. Nothing decides who to
admit. A is option A, which we did not pick. B is batching, which comes in step 6. C does
not happen: they wait, they are not dropped. Step 3 measures how long that wait gets.
</details>

## What surprised us

To fill in after you run it.

## What to understand

1. In a synchronous design, time to first word equals total time: 3.3 s for 62 tokens,
   about 10 s for 200. The model makes tokens early, but nobody sends them.
2. Never hold a database transaction while the model runs. Save, call, save: two short
   transactions around a long call with no transaction.
3. The model "remembers" only because we send it the whole chat every turn. Input tokens
   grow with every turn, and so does the cost.
