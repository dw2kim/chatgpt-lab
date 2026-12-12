# 04: High-level design

Built one functional requirement at a time, simplest thing that works. This first pass is
deliberately naive: synchronous calls, no streaming, no queue.

## 1. Send a prompt and get a response (FR1)

Parts:

- **Web client:** the chat UI.
- **API gateway:** auth, rate limit, routing. Out of scope for the lab (notes only).
- **Chat Service:** stateless. Owns chat and message storage, and calls the model.
- **Postgres:** the record. `chats`, `messages`.
- **Inference Service:** the GPU workers that run the model. Separate from the Chat Service
  because chat is cheap and inference is GPU-bound, so we scale them on their own.

Flow:

1. Client sends `POST /chats/{chatId}/messages`.
2. Chat Service saves the user message.
3. Chat Service calls the Inference Service and waits for the full answer.
4. Chat Service saves the assistant message and returns it.

```mermaid
flowchart LR
  C[Web client] --> GW[API gateway]
  GW --> CS[Chat Service]
  CS -->|sync call| INF[Inference Service]
  CS <--> PG[(PostgreSQL)]
```

What is wrong with it (the next steps fix these):

- Up to 30 s of blank screen. That breaks TTFT.
- The Chat Service calls a worker directly. Nothing decides who to accept when workers are
  full.

## 2. View past chats and resume with context (FR2)

No new service. Two read endpoints on the same tables, and a context step in the Chat
Service.

- `GET /chats`: the user's chats, newest activity first, cursor-paginated.
- `GET /chats/{chatId}/messages`: one chat's messages, cursor-paginated.
- On a follow-up prompt: load the chat's earlier messages in time order, put them (with
  roles) before the new message, and send all of it to the model. The model sees the whole
  conversation each turn, so it behaves as if it remembers.

What is wrong with it: cost and latency grow with every turn (a 50-turn chat of about 500
tokens per turn sends about 25k input tokens), and a long enough chat no longer fits in the
model's context window. Deep dive 5.

## Final design (after the deep dives)

```mermaid
flowchart LR
  C[Web client] -- SSE --> GW[API gateway]
  GW --> CS[Chat Service x N]
  CS <--> PG[(PostgreSQL: chats, messages, runs)]
  CS --> RL[Rate limiter]
  CS -- enqueue run --> Q[Priority queue]
  Q -- pull --> INF[Inference Service x N, batching, prefix cache]
  INF -- append token --> RS[(Redis Stream run:runId)]
  CS -- read from last id --> RS
```

## What the lab actually runs

One app process with one package per service, plus Postgres and Redis. The "GPU" is a fake
model with a fixed number of slots. Parts not built stay as notes. See the stack table in
`/CLAUDE.md`.

| Source part | In the lab |
| --- | --- |
| API gateway | not built; auth is the `X-User-Id` header |
| Chat Service | package `lab.chat` |
| Inference Service | package `lab.inference` (fake model, N slots) |
| gRPC stream worker -> Chat Service | an in-process call (same app), noted |
| Redis Stream / Pub/Sub | real Redis (step 5) |
| Request queue | a Redis list; one worker per GPU slot pulls from it (step 6, ADR-0007) |
| Rate limiter | Redis token bucket inside the Chat Service (step 7) |
