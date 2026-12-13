package lab.chat;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import lab.inference.InferenceService;

/** All SQL for chats and messages. Each method is one short transaction at most. */
@Repository
public class ChatStore {

    private final JdbcClient db;

    ChatStore(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    public long createChat(String userId) {
        // No login: the first request from a new X-User-Id creates the user (tier free).
        db.sql("INSERT INTO users (id) VALUES (:userId) ON CONFLICT (id) DO NOTHING")
                .param("userId", userId).update();
        return db.sql("INSERT INTO chats (user_id) VALUES (:userId) RETURNING id")
                .param("userId", userId).query(Long.class).single();
    }

    /** The chat, only if this user owns it. Someone else's chat looks the same as no chat. */
    public Optional<Chat> findChat(long chatId, String userId) {
        return db.sql("""
                SELECT id, title, created_at, updated_at FROM chats
                WHERE id = :chatId AND user_id = :userId""")
                .param("chatId", chatId).param("userId", userId)
                .query(Chat.class).optional();
    }

    /** Step 7: the user's tier (free, plus, pro). A user we have never seen is free. */
    public String tierOf(String userId) {
        return db.sql("SELECT tier FROM users WHERE id = :userId")
                .param("userId", userId).query(String.class).optional().orElse("free");
    }

    /** Step 7: who owns this chat (a GPU worker knows only the run). */
    public String ownerOf(long chatId) {
        return db.sql("SELECT user_id FROM chats WHERE id = :chatId")
                .param("chatId", chatId).query(String.class).single();
    }

    /** Saves one message and bumps the chat's updated_at, so it moves to the top of the list. */
    @Transactional
    public Message addMessage(long chatId, String role, String content) {
        return addMessage(chatId, role, content, null);
    }

    /** runId: the run that produced this answer (assistant messages), else null. */
    @Transactional
    public Message addMessage(long chatId, String role, String content, Long runId) {
        db.sql("""
                UPDATE chats SET updated_at = now(), title = coalesce(title, left(:content, 40))
                WHERE id = :chatId""")
                .param("chatId", chatId).param("content", content).update();
        return db.sql("""
                INSERT INTO messages (chat_id, role, content, token_count, run_id)
                VALUES (:chatId, :role, :content, :tokens, :runId)
                RETURNING id, chat_id, role, content, token_count, run_id, created_at""")
                .param("chatId", chatId).param("role", role).param("content", content)
                .param("tokens", InferenceService.countTokens(content)).param("runId", runId)
                .query(Message.class).single();
    }

    /** Step 8: the chat's messages after {@code afterId} up to {@code uptoId}, oldest first. */
    public List<Message> messagesBetween(long chatId, long afterId, long uptoId) {
        return db.sql("""
                SELECT id, chat_id, role, content, token_count, run_id, created_at FROM messages
                WHERE chat_id = :chatId AND id > :afterId AND id <= :uptoId ORDER BY id""")
                .param("chatId", chatId).param("afterId", afterId).param("uptoId", uptoId)
                .query(Message.class).list();
    }

    /**
     * Step 8: the newest {@code n} messages up to {@code uptoId}, oldest first. Bounded: newest
     * first with a LIMIT (the index reads only n rows), then put back in order.
     */
    public List<Message> lastMessages(long chatId, long uptoId, int n) {
        return db.sql("""
                SELECT * FROM (
                    SELECT id, chat_id, role, content, token_count, run_id, created_at FROM messages
                    WHERE chat_id = :chatId AND id <= :uptoId ORDER BY id DESC LIMIT :n
                ) newest ORDER BY id""")
                .param("chatId", chatId).param("uptoId", uptoId).param("n", n)
                .query(Message.class).list();
    }

    /** Step 8: the chat's newest summary: older messages, folded. */
    record Summary(long throughMessageId, String content) {
    }

    /** The newest summary that ends before message {@code beforeId}. */
    public Optional<Summary> latestSummary(long chatId, long beforeId) {
        return db.sql("""
                SELECT through_message_id, content FROM summaries
                WHERE chat_id = :chatId AND through_message_id < :beforeId
                ORDER BY id DESC LIMIT 1""")
                .param("chatId", chatId).param("beforeId", beforeId).query(Summary.class).optional();
    }

    public void addSummary(long chatId, long throughMessageId, String content, int inputTokens) {
        db.sql("""
                INSERT INTO summaries (chat_id, through_message_id, content, input_tokens)
                VALUES (:chatId, :through, :content, :input)""")
                .param("chatId", chatId).param("through", throughMessageId)
                .param("content", content).param("input", inputTokens).update();
    }

    /**
     * The sidebar: most recent activity first. Keyset pagination: the cursor is the
     * (updated_at, id) of the last chat on the previous page, so page 50 is as fast as page 1.
     */
    public Page<Chat> listChats(String userId, String cursor, int limit) {
        OffsetDateTime afterTime = OffsetDateTime.parse("9999-12-31T00:00:00Z");
        long afterId = Long.MAX_VALUE;
        if (cursor != null) {
            String[] parts = cursor.split("_");
            afterTime = OffsetDateTime.parse(parts[0]);
            afterId = Long.parseLong(parts[1]);
        }
        List<Chat> chats = db.sql("""
                SELECT id, title, created_at, updated_at FROM chats
                WHERE user_id = :userId AND (updated_at, id) < (:afterTime, :afterId)
                ORDER BY updated_at DESC, id DESC
                LIMIT :limit""")
                .param("userId", userId).param("afterTime", afterTime).param("afterId", afterId)
                .param("limit", limit).query(Chat.class).list();
        Chat last = chats.size() == limit ? chats.getLast() : null;
        return new Page<>(chats, last == null ? null : last.updatedAt() + "_" + last.id());
    }

    /** One chat's messages, oldest first. The cursor is the id of the last message seen. */
    public Page<Message> listMessages(long chatId, Long cursor, int limit) {
        List<Message> messages = db.sql("""
                SELECT id, chat_id, role, content, token_count, run_id, created_at FROM messages
                WHERE chat_id = :chatId AND id > :afterId
                ORDER BY id
                LIMIT :limit""")
                .param("chatId", chatId).param("afterId", cursor == null ? 0L : cursor)
                .param("limit", limit).query(Message.class).list();
        Message last = messages.size() == limit ? messages.getLast() : null;
        return new Page<>(messages, last == null ? null : String.valueOf(last.id()));
    }
}
