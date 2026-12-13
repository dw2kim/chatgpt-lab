# 02: Core entities

The nouns of the system, and the fields that matter for the hard parts.

| Entity | Key fields | Notes |
| --- | --- | --- |
| User | id, tier (`free`, `plus`, `pro`) | Tier matters for fairness (step 7). No login in the lab. |
| Chat | id, user_id, title, created_at, updated_at | One conversation thread. Belongs to one user. |
| Message | id, chat_id, role (`user`, `assistant`), content, token_count, created_at | One turn. Ordered by created_at within a chat. |
| Run | id, chat_id, message_id, status, model, input_tokens, output_tokens | One attempt to produce an assistant answer. Added in step 4, when streaming needs it. |

Why a Run and not just a Message: a message is finished text. A run is the attempt, and it
has a life: queued, running, failed halfway, cancelled, retried. The run id is what the
stream, the queue, the workers and the cancel button all point at.

## Data model (first version)

Step 2 creates `V1__chat.sql`. Step 4 adds `V2__runs.sql`. Step 8 adds `V3__context.sql`.

| Table | Columns the design depends on |
| --- | --- |
| `users` | `id`, `tier` |
| `chats` | `id`, `user_id`, `title`, `created_at`, `updated_at` (sidebar sorts by this) |
| `messages` | `id`, `chat_id`, `role`, `content`, `token_count`, `created_at`; index on (`chat_id`, `id`). Within one chat, id order is write order, so we sort by id. |
| `runs` (step 4) | `id`, `chat_id`, `message_id` (the user message), `status`, `model`, `input_tokens`, `output_tokens`; step 8 adds `cached_tokens` |
| `summaries` (step 8) | `chat_id`, `through_message_id`, `content`, `input_tokens` (what the summarizer read). Derived from messages: a short version of the older ones, one row per fold. |

Our addition for the invariant: `messages.run_id` (set only on assistant messages) with a
unique index, so one run can never write two assistant messages.

**Run status values:**

| Status | Meaning |
| --- | --- |
| `queued` | Created, waiting for a GPU slot |
| `streaming` | A worker is generating tokens |
| `done` | Finished. The assistant message is saved in Postgres. |
| `cancelled` | The user pressed stop. A queued run ends with no answer; a streaming one keeps the words made so far as its answer (step 9). |
| `failed` | The worker or model failed |

Postgres holds all of this and is the record. The token stream in Redis (step 5) is
short-lived working state only.
