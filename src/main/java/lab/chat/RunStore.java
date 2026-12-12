package lab.chat;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** All SQL for runs. Each method is one short transaction at most. */
@Repository
public class RunStore {

    private final JdbcClient db;
    private final ChatStore chats;

    RunStore(JdbcClient db, ChatStore chats) {
        this.db = db;
        this.chats = chats;
    }

    public long createRun(long chatId, long messageId, int inputTokens) {
        return db.sql("""
                INSERT INTO runs (chat_id, message_id, input_tokens) VALUES (:chatId, :messageId, :input)
                RETURNING id""")
                .param("chatId", chatId).param("messageId", messageId).param("input", inputTokens)
                .query(Long.class).single();
    }

    /** The run, only if its chat belongs to this user. */
    public Optional<Run> findRun(long runId, String userId) {
        return db.sql("""
                SELECT r.id, r.chat_id, r.message_id, r.status, r.model, r.input_tokens,
                       r.output_tokens, r.created_at
                FROM runs r JOIN chats c ON c.id = r.chat_id
                WHERE r.id = :runId AND c.user_id = :userId""")
                .param("runId", runId).param("userId", userId)
                .query(Run.class).optional();
    }

    /** Step 6: the run by id alone, for a GPU worker (it has no user to check). */
    public Optional<Run> findRun(long runId) {
        return db.sql("""
                SELECT id, chat_id, message_id, status, model, input_tokens, output_tokens, created_at
                FROM runs WHERE id = :runId""")
                .param("runId", runId).query(Run.class).optional();
    }

    /** Step 6: the queue refused this run. Delete it and its prompt, as if it was never sent. */
    @Transactional
    public void forget(long runId) {
        long messageId = db.sql("DELETE FROM runs WHERE id = :runId RETURNING message_id")
                .param("runId", runId).query(Long.class).single();
        db.sql("DELETE FROM messages WHERE id = :messageId").param("messageId", messageId).update();
    }

    public void markStreaming(long runId) {
        setStatus(runId, "streaming");
    }

    public void markFailed(long runId) {
        setStatus(runId, "failed");
    }

    /** The answer and the run's end in one transaction: both happen, or neither. */
    @Transactional
    public Message finish(long runId, long chatId, String answer, int outputTokens) {
        Message message = chats.addMessage(chatId, "assistant", answer, runId);
        db.sql("""
                UPDATE runs SET status = 'done', output_tokens = :output, updated_at = now()
                WHERE id = :runId""")
                .param("runId", runId).param("output", outputTokens).update();
        return message;
    }

    /** The saved answer of a finished run (for readers that come after the tokens are gone). */
    public Optional<Message> answerOf(long runId) {
        return db.sql("""
                SELECT id, chat_id, role, content, token_count, run_id, created_at
                FROM messages WHERE run_id = :runId""")
                .param("runId", runId).query(Message.class).optional();
    }

    private void setStatus(long runId, String status) {
        db.sql("UPDATE runs SET status = :status, updated_at = now() WHERE id = :runId")
                .param("runId", runId).param("status", status).update();
    }
}
