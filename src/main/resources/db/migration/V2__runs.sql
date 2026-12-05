-- Step 4: a Run is one attempt to produce an assistant answer. The stream, and later the
-- queue, the quota and the cancel button, all point at its id.
CREATE TABLE runs (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chat_id       bigint NOT NULL REFERENCES chats (id),
    message_id    bigint NOT NULL REFERENCES messages (id),   -- the user prompt this run answers
    status        text NOT NULL DEFAULT 'queued'
                  CHECK (status IN ('queued', 'streaming', 'done', 'cancelled', 'failed')),
    model         text NOT NULL DEFAULT 'fake-1',
    input_tokens  int NOT NULL,
    output_tokens int,                                        -- set when the run ends
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);

-- The answer a run produced. Set only on assistant messages.
ALTER TABLE messages ADD COLUMN run_id bigint REFERENCES runs (id);

-- The invariant, part 1: a run writes at most one assistant message. A second insert for the
-- same run fails. (NULLs do not clash, so user messages are fine.)
CREATE UNIQUE INDEX one_answer_per_run ON messages (run_id);
