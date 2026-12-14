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

    /**
     * Step 6: the queue refused this run. Delete it and its prompt, as if it was never sent.
     * Saving the prompt also set the chat's title (if it had none) and moved the chat to the top
     * of the list, so put both back as the remaining messages say.
     */
    @Transactional
    public void forget(long runId) {
        record Deleted(long chatId, long messageId) {}
        Deleted d = db.sql("DELETE FROM runs WHERE id = :runId RETURNING chat_id, message_id")
                .param("runId", runId).query(Deleted.class).single();
        db.sql("DELETE FROM messages WHERE id = :messageId").param("messageId", d.messageId()).update();
        db.sql("""
                UPDATE chats SET
                    title = (SELECT left(content, 40) FROM messages WHERE chat_id = :chatId ORDER BY id LIMIT 1),
                    updated_at = coalesce((SELECT max(created_at) FROM messages WHERE chat_id = :chatId), created_at)
                WHERE id = :chatId""")
                .param("chatId", d.chatId()).update();
    }

    /** Step 8: what the model really reads for this run, counted when the worker builds it. */
    public void setInput(long runId, int inputTokens, int cachedTokens) {
        db.sql("UPDATE runs SET input_tokens = :input, cached_tokens = :cached WHERE id = :runId")
                .param("runId", runId).param("input", inputTokens).param("cached", cachedTokens).update();
    }

    /**
     * The first token: we got a GPU slot. Only from {@code queued}: false means the run was
     * cancelled while it waited (step 9), and the worker must stop.
     */
    public boolean markStreaming(long runId) {
        return db.sql("""
                UPDATE runs SET status = 'streaming', updated_at = now()
                WHERE id = :runId AND status = 'queued'""")
                .param("runId", runId).update() == 1;
    }

    /** Step 9: cancel a run that has not started yet. False if it already has (or has ended). */
    public boolean cancelQueued(long runId) {
        return db.sql("""
                UPDATE runs SET status = 'cancelled', output_tokens = 0, updated_at = now()
                WHERE id = :runId AND status = 'queued'""")
                .param("runId", runId).update() == 1;
    }

    public void markFailed(long runId) {
        setStatus(runId, "failed");
    }

    /**
     * The answer and the run's end in one transaction: both happen, or neither. Status "done",
     * or "cancelled" (step 9) with the part of the answer that was made before the stop.
     */
    @Transactional
    public Message finish(long runId, long chatId, String answer, int outputTokens, String status) {
        Message message = chats.addMessage(chatId, "assistant", answer, runId);
        db.sql("""
                UPDATE runs SET status = :status, output_tokens = :output, updated_at = now()
                WHERE id = :runId""")
                .param("runId", runId).param("status", status).param("output", outputTokens).update();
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
