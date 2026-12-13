package lab.chat;

import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Step 8: what the model read, from the run rows and the last prompt kept in Redis. */
final class ContextTestSupport {

    private ContextTestSupport() {
    }

    record Input(int inputTokens, int cachedTokens) {
    }

    /** One row per run of this chat, oldest first. */
    static List<Input> inputs(JdbcClient db, long chatId) {
        return db.sql("SELECT input_tokens, cached_tokens FROM runs WHERE chat_id = :id ORDER BY id")
                .param("id", chatId).query(Input.class).list();
    }

    /** The last prompt the model read for this chat. */
    static String lastPrompt(StringRedisTemplate redis, long chatId) {
        return redis.opsForValue().get("context:last:" + chatId);
    }
}
