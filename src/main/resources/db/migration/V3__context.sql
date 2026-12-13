-- Step 8: long chats.

-- How many of the run's input tokens the model had already read, at the start of the last
-- prompt of this chat (a prefix cache). Set, with input_tokens, when a GPU worker builds the
-- prompt.
ALTER TABLE runs ADD COLUMN cached_tokens int;

-- A rolling summary of a chat's older messages, for lab.chat.context=summary. Each fold adds a
-- row; the newest row is used. Messages after through_message_id are sent word for word.
CREATE TABLE summaries (
    id                 bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chat_id            bigint NOT NULL REFERENCES chats (id),
    through_message_id bigint NOT NULL REFERENCES messages (id),
    content            text NOT NULL,
    input_tokens       int NOT NULL,   -- what the summarizer read to write it: its cost
    created_at         timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX summaries_by_chat ON summaries (chat_id, id DESC);
