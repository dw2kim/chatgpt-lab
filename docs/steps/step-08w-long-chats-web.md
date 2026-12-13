# Step 08w: Long chats in the browser

**Design link:** `docs/design/05-deep-dives.md` section 5, step 8's notes
**Idea in one sentence:** Make a 50-turn chat with one click, and see "replay" refuse it
(413) while "summary" keeps going.

A companion ("w") step, like 05w. It adds no backend code and uses only step 8's API.

## What we built

- **Fill** select (right of **Drop every**): sends 10, 25 or 50 prompts in a row,
  `turn N: my lucky number is 7N, please remember it for later`. Each one waits for the
  answer to end. It stops at the first refusal or failed run.
- **Refusals on screen:** a 413 or 429 shows as a red line with the server's reason, e.g.
  `refused, 413: chat too long for the model (4207 tokens, the limit is 4096): start a new
  chat`. Before, the page failed silently. A typed prompt goes back in the box.
- **Chat size line:** `chat: 78 messages · 4,116 tokens`. That is the sum of every message's
  `tokenCount`: what replay would send each turn.
- **All messages load:** `listMessages` follows `nextCursor`. A 50-turn chat has 100+
  messages and the old client stopped at the first page (100).
- `vite.config.ts`: `API_URL=http://localhost:8081 npm --prefix web run dev` points the
  client at another instance (default :8080).

## How to run it

Terminal 1 = the app. Terminal 2 = everything else. **Terminal 3** = the web client.
All in the `chatgpt-lab-web8` folder (a worktree), on branch `step-08w-long-chats-web`,
after the backend of step 8 is merged in (step 0).

### 0. Once, before you start

**Terminal 2.**

```bash
cd ~/Repository/chatgpt-lab-web8
```

```bash
git merge step-08-long-chats
```

You should see a merge with no conflicts: this branch touches only `web/` and this file.

```bash
docker compose up -d
```

If you get `port is already allocated`, run `docker compose down` in the `chatgpt-lab`
folder first, then `docker compose up -d` here.

**Terminal 3**, once:

```bash
npm --prefix web install
```

You should see `up to date` or `found 0 vulnerabilities`.

### Part A: replay runs out of room

**Terminal 1.** A small window (4096), no rate limit, fast tokens:

```bash
LAB_CHAT_CONTEXT=replay LAB_INFERENCE_CONTEXT_WINDOW=4096 LAB_CHAT_LIMIT=none LAB_INFERENCE_PER_TOKEN_MS=5 ./mvnw spring-boot:run
```

Wait for `Started LabApplication`.

**Terminal 3.**

```bash
npm --prefix web run dev
```

Open http://localhost:5173/. Click **+ New chat**, then set **Fill** to `50 turns`.

The status line shows `filling: turn 7 of 50` and the chat grows. At turn 40 it stops:

`refused, 413: chat too long for the model (4207 tokens, the limit is 4096): start a new chat`

`chat: 78 messages · 4,116 tokens`

Nothing was saved for turn 40 (39 turns = 78 messages).

### Part B: summary keeps going

**Terminal 1.** Ctrl+C, then the same without `LAB_CHAT_CONTEXT` (summary is the default):

```bash
LAB_INFERENCE_CONTEXT_WINDOW=4096 LAB_CHAT_LIMIT=none LAB_INFERENCE_PER_TOKEN_MS=5 ./mvnw spring-boot:run
```

Click **+ New chat**, set **Fill** to `50 turns`. All 50 finish (about 1 minute):

`chat: 100 messages · 5,303 tokens`

The chat is bigger than the window, but each prompt is a short summary plus the newest
messages, so it fits. (Your token count may differ a little: answer lengths vary.)

### Part C (optional): with step 7's limit on

Start the app with only `LAB_INFERENCE_CONTEXT_WINDOW=4096 LAB_INFERENCE_PER_TOKEN_MS=5`
and fill 50 turns in replay mode. The budget runs out first:
`refused, 429: over your limit, try again later` (turn 29 in our run). Long chats cost
the user's budget too.

### When you are done

Ctrl+C in Terminal 3 and Terminal 1.

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| Fill stops with `429: over your limit` | Step 7's budget is on | Add `LAB_CHAT_LIMIT=none` |
| Fill never reaches 413 | The window is the default 16384 | Add `LAB_INFERENCE_CONTEXT_WINDOW=4096` |
| `refused, 502` | The app on :8080 is not running | Start it in Terminal 1 |
| `port is already allocated` | Containers from the `chatgpt-lab` folder are running | `docker compose down` there |

## Numbers

One chat per row, fake model, window 4096, `LAB_CHAT_LIMIT=none`, per-token 5 ms. Driven
in headless Chromium and with curl through the Vite proxy, on a Raspberry Pi 5.

| Context | Turns asked | Turns done | Messages | Chat tokens | Ended with |
| --- | --- | --- | --- | --- | --- |
| replay | 50 | 39 | 78 | 4,116 | 413 at 4,207 tokens |
| summary | 50 | 50 | 100 | 5,303 | done |
| summary | 60 | 60 | 120 | - | done (2 pages: 100 + 20) |
| replay + step 7 budget (50 ms per token) | 60 | 28 | 56 | - | 429 at turn 29 |

## Quiz (multiple choice)

### Q1. In replay mode, Fill stops at turn 40 with a 413. What did the server save for turn 40?

- A) The user message only.
- B) The user message and a failed run.
- C) Nothing.
- D) The user message and a summary.

<details><summary>Answer</summary>

**C.** The prompt is counted before anything is saved, so a refusal writes nothing (same
as step 6's 429). A and B would leave half a turn in Postgres. D: replay mode writes no
summaries.
</details>

### Q2. Why does the web client now follow `nextCursor` when it loads messages?

- A) The server stopped sending messages oldest first.
- B) A 50-turn chat has 100+ messages, more than one page (at most 100).
- C) The summary hides old messages from the API.
- D) To load messages faster.

<details><summary>Answer</summary>

**B.** One page holds at most 100 messages; a long chat needs more. A: the order did not
change. C: summaries change what the *model* reads, not what the API lists. D: more
requests is slower, not faster.
</details>

### Q3. The line says `chat: 100 messages · 5,303 tokens` in summary mode, and the window is 4096. Why did every run succeed?

- A) The browser trimmed the prompt.
- B) The model reads a short summary plus the newest messages, not all 5,303 tokens.
- C) Summary mode raises the window.
- D) The fake model ignores the window in summary mode.

<details><summary>Answer</summary>

**B.** The line counts the whole chat (what replay would send). Summary mode sends far less.
A: the browser sends only the new prompt. C and D: the window is the same 4096 for
every mode; replay hit it.
</details>

## What to understand

1. The chat the user sees and the prompt the model reads are different things. Postgres
   keeps every message; the context builder decides what to send.
2. Refusals (413, 429) save nothing, so the client must show why and let the user try
   again. A silent failure looks like a hang.
3. Long chats break the client too: a list that "always fits one page" stops being true.
