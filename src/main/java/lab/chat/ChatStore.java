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

    /** The whole chat, oldest first: the context for the next prompt (no limit yet). */
    public List<Message> allMessages(long chatId) {
        return db.sql("""
                SELECT id, chat_id, role, content, token_count, run_id, created_at FROM messages
                WHERE chat_id = :chatId ORDER BY id""")
                .param("chatId", chatId).query(Message.class).list();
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
