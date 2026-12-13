# ADR-0009: Send a rolling summary plus the newest messages, folded in batches

- **Status:** accepted
- **Date:** 2026-12-13
- **Step:** 08

## Context

Until step 7 the model read the whole chat every turn. That costs more every turn and stops
working once the chat is longer than the model's context window. We want the assistant to
still seem to remember (FR2: resume a chat with context) at a cost that does not grow with
the chat (`docs/design/05-deep-dives.md` section 5). Inference servers can also cache the
model's state for a prompt's start (a prefix cache), so what changes at the start matters as
much as the length.

## Options

| Option | What the model reads | Pros | Cons |
| --- | --- | --- | --- |
| Replay | every message | Remembers everything; the prompt only grows at the end, so a warm prefix cache reuses almost all of it | Grows every turn; fails past the window; a cold cache pays for the whole history |
| Truncate | the newest 12 messages | Flat cost, one bounded query | Forgets everything older; the start changes every turn, so nothing can be cached |
| Rolling summary, folded in batches | "summary: ..." + the newer messages word for word; when 16 are open, all but the newest 4 are folded in | Roughly flat cost; keeps a short version of old turns; the start changes only once per fold | A summarizer call per fold; the summary loses details; a little more code and a table |

## Decision

Rolling summary (`lab.chat.context=summary`), folded when 16 messages are open, keeping the
newest 4. The fold runs on the GPU worker right after the answer is saved, before "done", so
the next turn always sees it.

Measured in step 8 (`docs/steps/step-08-long-chats.md`): one chat, 50 turns, a 4,096-token
window:

| Option | Turns answered | Input, total | Cached | Not cached | Summarizer read | Turn 1 on the last turn |
| --- | --- | --- | --- | --- | --- | --- |
| Replay | 32 (then 413) | 61,946 | 93% | 4,043 | 0 | Both facts |
| Truncate | 50 | 34,258 | 3% | 33,366 | 0 | Neither |
| Summary | 50 | 36,633 | 75% | 8,990 | 7,523 | The name, not the number |

Replay is cheapest only while the chat fits and the cache is warm. Truncate is cheap per turn
but reads almost everything cold and forgets. The summary is the only one that both finished
the chat and kept most of each prompt reusable.

## Consequences

- A chat never hits the window because it is long; only a single huge prompt can (413).
- Details are lost in the summary (the fake one keeps 6 words of each prompt). A real
  summarizer is better, but it is still a lossy copy.
- Our fake summary grows about 8 tokens a turn. A real one should be rewritten shorter now and
  then; that rewrite changes the start, so it should be rare.
- At real scale the summarizer is a separate, cheaper model run in the background, and cached
  tokens are priced lower. Both would change the numbers, not the shape.
