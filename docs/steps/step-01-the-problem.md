# Step 01: The problem, on paper

**Design link:** `docs/design/01-requirements.md` to `03-api.md` (and a first look at 04, 05)
**Idea in one sentence:** ChatGPT is a cheap chat app glued to an expensive, scarce GPU pool,
and almost every hard part comes from that gap.

## What we built

Nothing runs yet. This step is reading and writing, no code.

- Requirements (2 functional, 4 non-functional), with the source's scale and our lab scale.
- Entities: User, Chat, Message, and Run (added at step 4).
- A small API: create chat, send message, follow a run's stream, cancel, list chats, list
  messages.
- The invariant, and the nine-step plan in `docs/design/00-approach.md`.

## How to run it

No commands in this step. Read in this order, about 15 minutes:

1. `docs/design/01-requirements.md` (what and how big)
2. `docs/design/02-core-entities.md` and `03-api.md` (the nouns and the contract)
3. `docs/design/04-high-level-design.md` (the naive version, and what is wrong with it)
4. `docs/design/00-approach.md` (the invariant and the step plan)

Then answer the three questions below.

### If something goes wrong

| You see | Why | Fix |
| --- | --- | --- |
| A link in the docs is broken | Docs moved | Tell me, I will fix the link |

## Numbers

None yet. Back-of-envelope from the source:

| Quantity | Value |
| --- | --- |
| Prompts per second at peak | about 20k |
| Answers streaming at once | about 120k |
| Average answer time | about 6 s (120k / 20k) |
| Input tokens for a 50-turn chat (500 tokens per turn) | about 25k |
| Lab: users at once / GPU slots | 200 / 20 |

## Quiz (multiple choice)

### Q1. In the naive design, why does the user wait up to 30 s before seeing a single word?

- A) Postgres is slow to save the user's message.
- B) The Chat Service returns the HTTP response only after the whole answer is generated.
- C) The API gateway authenticates every token.
- D) The Chat Service is stateless, so it has to reload the chat first.

<details><summary>Answer</summary>

**B.** The call to the model is synchronous and the answer comes back as one lump, so time to
first token equals total generation time. A is wrong: one small insert takes milliseconds.
C is wrong: auth happens once per request, not per token. D is wrong: reading the chat is a
quick query and has nothing to do with generation time.
</details>

### Q2. A client drops mid-answer and reconnects to a different Chat Service instance. Why does the design use a Redis Stream and not Pub/Sub?

- A) Streams are faster than Pub/Sub at delivering each token.
- B) Pub/Sub cannot be keyed by run id.
- C) Pub/Sub keeps no history, so it needs an extra database to remember tokens.
- D) A Stream remembers its entries, so the new instance can replay from the last id the client saw. Pub/Sub drops tokens sent while nobody is listening.

<details><summary>Answer</summary>

**D.** The gap between the old instance dying and the new one subscribing is exactly when
Pub/Sub tokens vanish. A Stream is an append-only log, so the reader asks for "everything
after id X". A is wrong: speed is not the reason. B is wrong: Pub/Sub channels can be named
by run id (the source's good option does it). C is half true but misses the point: Pub/Sub
has no history at all, so the fix is a log, not another database.
</details>

### Q3. The user closes the browser tab while an answer is generating. What should the system do?

- A) Keep generating. The user can reopen the chat and reconnect, or refetch the saved message later.
- B) Cancel the run at once to free the GPU.
- C) Restart the run from scratch when the user returns.
- D) Discard the tokens, because nobody is watching.

<details><summary>Answer</summary>

**A.** A dropped connection is not a cancel. The stream and reconnect design exist so a lost
connection does not end the run, and the finished message is saved in Postgres. B is wrong:
cancel must be an explicit request (stop button). C wastes GPU. D loses the answer and
breaks the invariant.
</details>

## What surprised us

To fill in after you read it.

## What to understand

1. The chat side is cheap and stateless. The GPU side is expensive and scarce. Splitting them
   lets us scale each one on its own, and every deep dive is about the gap between them.
2. Postgres holds the finished message (the record). The Redis Stream only keeps the live
   stream gap-free across reconnects. Per-token durability is out of scope.
3. A Run is the attempt to produce an answer. The stream, the queue, the quota and the cancel
   button all hang off its id.
