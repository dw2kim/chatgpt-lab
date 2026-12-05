-- Step 2: users, chats and messages. Runs come in step 4 (V2).

-- No login in the lab: a user row is created the first time an X-User-Id shows up.
CREATE TABLE users (
    id   text PRIMARY KEY,
    tier text NOT NULL DEFAULT 'free' CHECK (tier IN ('free', 'plus', 'pro'))
);

CREATE TABLE chats (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    text NOT NULL REFERENCES users (id),
    title      text,                                -- first words of the first prompt
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()   -- bumped on every message; the sidebar sorts by it
);

-- The sidebar: one user's chats, most recent activity first.
CREATE INDEX chats_by_user_recent ON chats (user_id, updated_at DESC, id DESC);

CREATE TABLE messages (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chat_id     bigint NOT NULL REFERENCES chats (id),
    role        text NOT NULL CHECK (role IN ('user', 'assistant')),
    content     text NOT NULL,
    token_count int NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- One chat's messages in order. Within a chat, id order = the order they were written.
CREATE INDEX messages_by_chat ON messages (chat_id, id);
