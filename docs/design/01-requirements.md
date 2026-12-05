# 01: Requirements

Source: Hello Interview, "Design ChatGPT". The model is a black box we call. We design the
serving system around it. Scope is text in, text out.

## Functional ("users should be able to...")

**Above the line (we build these):**

1. Send a prompt in a chat and get an AI-generated response.
2. View past chats and resume one, with the chat's earlier messages carried into the prompt.

The source has only two. We keep two. Stopping a response is a small extra that falls out of
the design (deep dive 6), not a third requirement.

**Below the line (written down, not built):**

- Editing or branching existing messages.
- Image, audio or video in or out.
- Sharing chats or working on a chat with other users.
- Custom GPTs, tool / function calling, web browsing.
- Full-text search over chat history.

## Non-functional ("the system should...")

**Above the line:**

1. **Low time-to-first-token (TTFT), under about 500 ms**, with tokens flowing continuously
   after that. A blank screen feels broken, so TTFT matters more than total time.
2. **Fault tolerant streams.** If a connection drops or a server dies, the user's stream
   resumes without losing tokens.
3. **Availability over strong consistency for chat state** (about 99.9%+). CAP choice: AP.
   A chat list that is a moment stale is fine. A chat that is down is not.
4. **Scales under limited GPU capacity, with fair sharing across tiers** (free, Plus, Pro).

The source lists these four, and its whiteboard folds them into three. We keep four because
each one drives a deep dive (CLAUDE.md says top 3; this is a deliberate deviation).

**Scale (source):** about 200M daily active users, about 20k prompts per second at peak,
about 120k streams open at once, answers up to about 30 s (so about 6 s on average).

**Scale (our laptop-sized version; fake model built in step 2, ADR-0003):**

| Thing | Source | Lab |
| --- | --- | --- |
| Model | real LLM on GPUs | fake model: first token after 200 ms, then 1 token per 50 ms |
| Answer length | up to ~30 s | 20 to 200 tokens (1 to 10 s) |
| GPU capacity | tens of thousands of GPUs | 20 "GPU slots" in one fake inference service |
| Peak load | 20k prompts/s, 120k streams | 200 users at once (10x the slots) |
| TTFT target | < 500 ms | < 500 ms when under capacity |

**Below the line:** durability of every streamed token (we keep only the final message),
login / abuse prevention / content moderation, GDPR and data residency, monitoring and
CI/CD of the product, plus backups and multi-region.

## What this means for the lab

| Requirement | Shows up in |
| --- | --- |
| FR1 send a prompt | Step 2 (naive, synchronous) |
| FR2 history and context | Step 2 (full replay), step 8 (cost) |
| NFR1 low TTFT | Steps 3 and 4 |
| NFR2 fault tolerant streams | Step 5 |
| NFR4 limited GPUs, fair tiers | Steps 6 and 7 |
| NFR3 availability over consistency | Notes only (one Postgres on a laptop); stated in 05 |
