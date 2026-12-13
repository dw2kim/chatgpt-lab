# 03: API

The smallest interface that meets the functional requirements. One row per endpoint; later
steps may change it (say which step and why).

No login in the lab, so the caller is named by a header `X-User-Id`. The source takes the
user from a session token and never from the body (a client can forge a body). The header
is our stand-in for that token. Chat ownership is still checked on every request.

| Method | Path | Body / params | Returns | Requirement |
| --- | --- | --- | --- | --- |
| POST | `/chats` | `{}` | `{ chatId }` | FR1 |
| POST | `/chats/{chatId}/messages` | `{ content }` | step 2: the assistant `Message` (waits for the whole answer). From step 4: `{ runId }` at once. | FR1 |
| GET | `/runs/{runId}/stream` | `Last-Event-ID` header (step 5): the last token number seen. Lab only: `dropAfterMs` | SSE: one event per token delta (`id:` = token number), then `done` | FR1, NFR1, NFR2 |
| GET | `/runs/{runId}/tokens` | `after` (tokens already seen) | `{ tokens, next, status }` | step 4 only: polling, to compare with SSE. Removed in step 5 |
| POST | `/runs/{runId}/cancel` | none | 202 `{ runId, status }`: `cancelled` (had not started) or `cancelling` (the worker stops within 5 tokens) | deep dive 6 |
| GET | `/chats` | `cursor`, `limit` (default 20, max 100) | `{ items: Chat[], nextCursor }`, newest activity first | FR2 |
| GET | `/chats/{chatId}/messages` | `cursor`, `limit` (default 50, max 100) | `{ items: Message[], nextCursor }`, oldest first | FR2 |

Lists come wrapped with `nextCursor` (null on the last page), where the source returns a
bare array: the client needs the cursor for the next page somewhere. Cursors are keyset,
not offsets: for chats it is `<updatedAt>_<id>` of the last chat; for messages, the last
message id.

Why `stream` is a GET: the browser's `EventSource` only opens GET requests. Anything the
client must send mid-stream (like stop) goes in a separate request, because SSE is one-way.

**Changes over the steps:**

| Step | Change |
| --- | --- |
| 4 | `POST .../messages` stops waiting and returns `{ runId }` at once (202). `GET /runs/{runId}/stream` appears, plus the polling endpoint to compare against. |
| 5 | The stream accepts `Last-Event-ID` so a reconnect resumes where it stopped, on any instance. The polling endpoint is removed (ADR-0004 picked SSE). `dropAfterMs` (lab only) ends a response early, as if the connection dropped. |
| 6, 7 | `POST .../messages` can answer 429: "at capacity" (the GPU queue is full, step 6) or "over your limit" (the user's rate limit or token budget, step 7). Step 7 also adds 413 "too long for your budget": the chat plus the prompt cost more than the whole bucket, so waiting would not help. Nothing is saved for a refused prompt. |
| 8 | `POST .../messages` can answer 413 "chat too long for the model": what the model would read (`lab.chat.context`) is longer than its context window. Nothing is saved. |
| 9 | `POST /runs/{runId}/cancel` appears. The stream can end with `event: cancelled`; the words made before the stop are kept as the answer. 409 if the run already ended. |

## Errors

| Status | When |
| --- | --- |
| 404 | chat or run not found, or not owned by this user |
| 409 | conflict with the invariant (e.g. cancel a run that is already `done`) |
| 413 | the chat plus the prompt cost more than the user's whole token budget (step 7), or are longer than the model's context window (step 8); waiting will not help |
| 429 | over capacity or over the user's budget; says honestly we are busy |
