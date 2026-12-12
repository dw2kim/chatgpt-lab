# Step 05w: A web client for steps 2-5

**Design link:** `docs/design/03-api.md`, `docs/design/05-deep-dives.md` sections 1-2, ADR-0006
**Idea in one sentence:** See in a browser what steps 4 and 5 measured: tokens arriving live,
and the stream surviving drops with no gaps and no repeats (or breaking, with Pub/Sub).

This is a companion ("w") step. It adds no backend code. Each later backend step gets its
own small web part, in the same branch and notes, never ahead of the backend.

## What we built

- `web/`: Vite + React + TypeScript. `npm run dev` serves it on :5173 and forwards
  `/chats` and `/runs` to the app on :8080 (`vite.config.ts`). Same origin, so no CORS.
- Sidebar: user name (sent as `X-User-Id`, saved in the browser), "New chat", the chat list.
- Chat pane: past messages, a composer, and the answer streaming in.
- `src/sse.ts`: reads SSE with `fetch()` because `EventSource` cannot send `X-User-Id`
  (ADR-0006). On a drop it waits 1 s and reconnects with `Last-Event-ID`.
- A status line under the chat checks the invariant live: TTFT, tokens, reconnects,
  **gaps**, **repeats**, and at the end "matches Postgres: yes/no" (the shown text against
  the saved answer).
- "Drop every" select: passes `?dropAfterMs=` (step 5) so the server cuts each response.

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. **Terminal 3** = the web client.
All in the `chatgpt-lab` folder, on branch `step-05w-web-client`.

### 0. Once, before you start

```bash
git checkout step-05w-web-client
```

```bash
node -v
```

You should see `v22...` (Node 20 or newer works).

```bash
docker compose up -d
```

**Terminal 3**, once:

```bash
npm --prefix web install
```

You should see `found 0 vulnerabilities`.

### Part A: tokens stream in the browser

**Terminal 1.**

```bash
./mvnw spring-boot:run
```

Wait for `Started LabApplication`.

**Terminal 3.**

```bash
npm --prefix web run dev
```

You should see `Local: http://localhost:5173/`. Open it.

Click **+ New chat**, type `hi`, press Enter. The answer appears word by word. The status
line turns green: `run 1: done · TTFT ~240 ms · tokens 57 · reconnects 0 · gaps 0 ·
repeats 0 · matches Postgres: yes`. (Token counts vary: the fake answer length is random.)

### Part B: drop the connection (Redis Stream)

1. In the sidebar, click a chat (or **+ New chat**).
2. At the bottom, right of **Send**, change **Drop every** from `never` to `1 s`.
3. Type a prompt and press Enter.

The text pauses for about 1 s each time the server cuts the stream, then goes on. When it
ends, the status line is green: `reconnects 2 · gaps 0 · repeats 0 · matches Postgres: yes`.
The reconnect count depends on the answer length (1-4 is normal); gaps and repeats must be 0.

### Part C: break it (Pub/Sub)

**Terminal 1.** Stop the app (Ctrl+C), then:

```bash
LAB_CHAT_TOKEN_CHANNEL=pubsub ./mvnw spring-boot:run
```

Keep **Drop every** at `1 s` and send a prompt. Words go missing after each reconnect. The
status line turns red: `gaps 38 · matches Postgres: NO`. Reload the chat (click it in the
sidebar): the saved answer is whole. Postgres has the record; the stream lost the words.

### When you are done

Ctrl+C in Terminal 3 and Terminal 1.

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| Red `POST /chats -> 502` in the browser console | The app on :8080 is not running | Start it in Terminal 1 |
| `npm: command not found` | No Node | Install Node 22 LTS (https://nodejs.org) |
| Red status line in Part B | The app runs with `LAB_CHAT_TOKEN_CHANNEL=pubsub` | Restart it with `./mvnw spring-boot:run` |
| Empty chat list after changing the user | Chats belong to a user | Change the name back |

## Numbers

One prompt each, one instance, fake model, 1 s reconnect pause. Measured on a Raspberry Pi 5.

| Channel | Drop every | Tokens shown | Reconnects | Gaps | Repeats | Matches Postgres |
| --- | --- | --- | --- | --- | --- | --- |
| Redis Stream | never | 57 | 0 | 0 | 0 | yes |
| Redis Stream | 1 s | 91 | 2 | 0 | 0 | yes |
| Pub/Sub | never | 57 | 0 | 0 | 0 | yes |
| Pub/Sub | 1 s | 53 | 2 | 38 | 0 | no |

With a 200 ms pause, Pub/Sub showed 0 gaps in one try: short pauses often lose nothing.
Step 5's load test (20 users) found 2% missing at 0 s and 42% at 1 s.

## Quiz (multiple choice)

### Q1. Why does `web/src/sse.ts` use `fetch()` and not the browser's `EventSource`?

- A) `EventSource` does not support `text/event-stream`.
- B) `EventSource` cannot send the `X-User-Id` header.
- C) `fetch()` is faster for SSE.
- D) `EventSource` cannot reconnect.

<details><summary>Answer</summary>

**B.** Every endpoint needs `X-User-Id`, and `EventSource` cannot set headers. A is wrong:
`text/event-stream` is exactly what it reads. C is wrong: both use one HTTP response.
D is wrong: reconnecting with `Last-Event-ID` is what `EventSource` does best; we lose that
and write it by hand.
</details>

### Q2. With Pub/Sub, the status line shows `gaps 38`, but reloading the chat shows the whole answer. Why?

- A) The browser cached the full answer.
- B) The page fetched the missing tokens from Redis on reload.
- C) The tokens were lost on the stream, but the final message was saved in Postgres.
- D) Pub/Sub sends the missing tokens again at the end.

<details><summary>Answer</summary>

**C.** Postgres is the record; the stream is only delivery. A: the reload calls
`GET /chats/{id}/messages`. B: Pub/Sub keeps nothing in Redis. D: Pub/Sub is fire and
forget, it never resends.
</details>

### Q3. Why does the Vite dev server forward `/chats` and `/runs` to :8080?

- A) So the browser sees one origin and Spring needs no CORS setup.
- B) Because Spring cannot serve JSON to browsers.
- C) To cache API responses.
- D) To add the `X-User-Id` header.

<details><summary>Answer</summary>

**A.** Page and API on :5173 means same origin, so the browser does not block the calls.
B: Spring serves JSON fine; the browser would block a cross-origin call without CORS
headers. C: the proxy does not cache. D: the client code adds the header.
</details>

## What surprised us

A short reconnect pause (200 ms) hid the Pub/Sub break in one try; 1 s showed it at once.
Losses depend on how long the client is away, which is why a test must control the pause.

## What to understand

1. The browser is just one more client of the same API. The invariant check (gaps,
   repeats, matches Postgres) works the same as in k6, just live on screen.
2. `EventSource` cannot send headers, so we read SSE with `fetch()` and reconnect by hand
   with `Last-Event-ID`. The resume logic is ~10 lines: keep the last id, wait, ask again.
3. The UI only follows the backend: each later step adds its own small web part
   (queued state, rate limit, input tokens, Stop) after the backend part works.
