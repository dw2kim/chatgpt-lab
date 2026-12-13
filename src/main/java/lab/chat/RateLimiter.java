package lab.chat;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Step 7: who may send a prompt right now? One token bucket in Redis, used three ways, picked
 * with {@code lab.chat.limit} (docs/design/05-deep-dives.md section 4):
 * <ul>
 * <li>{@code none}: everyone may send; only the GPU queue says no (step 6).
 * <li>{@code flat}: one bucket for everyone, 1 per request. A heavy user empties it for all.
 * <li>{@code per-user}: one bucket per user, 1 per request. Fair in requests, not in cost: a
 *     30-word question and a 10,000-word one cost the same.
 * <li>{@code budget} (default): one bucket per user, in <b>tokens</b>. A prompt costs its input
 *     tokens plus the most output it may get (max-output-tokens), reserved up front; the unused
 *     part is given back when the run ends. Paid tiers get a bigger, faster bucket.
 * </ul>
 *
 * <p>A bucket holds up to {@code capacity} and refills {@code perSecond} every second. Redis
 * runs the whole check in one script, so instances share one count and two requests can never
 * both take the last token.
 */
@Component
class RateLimiter {

    /** Sizes, from application.properties ({@code lab.chat.limits.*}). */
    @ConfigurationProperties("lab.chat.limits")
    record Sizes(Bucket flat, Bucket perUser, Map<String, Bucket> budget) {
    }

    record Bucket(long capacity, double perSecond) {
    }

    // KEYS[1] = the bucket; ARGV = capacity, refill per second, cost (negative: give back).
    // The bucket is filled lazily: on each call, add what has dripped in since the last one.
    private static final RedisScript<Long> TAKE = RedisScript.of("""
            local capacity = tonumber(ARGV[1])
            local per_second = tonumber(ARGV[2])
            local cost = tonumber(ARGV[3])
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local b = redis.call('HMGET', KEYS[1], 'tokens', 'at')
            local tokens = tonumber(b[1]) or capacity
            local at = tonumber(b[2]) or now
            tokens = math.min(capacity, tokens + (now - at) / 1000 * per_second)
            local ok = 0
            if tokens >= cost then
              tokens = math.min(capacity, tokens - cost)
              ok = 1
            end
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'at', now)
            redis.call('PEXPIRE', KEYS[1], math.ceil(capacity / per_second * 1000) + 1000)
            return ok""", Long.class);

    private final StringRedisTemplate redis;
    private final ChatStore chats;
    private final String mode;
    private final Sizes sizes;
    private final int maxOutputTokens;

    RateLimiter(StringRedisTemplate redis, ChatStore chats, Sizes sizes,
                @Value("${lab.chat.limit}") String mode,
                @Value("${lab.chat.max-output-tokens}") int maxOutputTokens) {
        this.redis = redis;
        this.chats = chats;
        this.sizes = sizes;
        this.mode = mode;
        this.maxOutputTokens = maxOutputTokens;
    }

    /** Budget only: could this prompt pass with a full bucket? If not, no wait will ever help. */
    boolean couldEverAdmit(String userId, int inputTokens) {
        return !mode.equals("budget") || inputTokens + maxOutputTokens <= budgetOf(userId).capacity();
    }

    /** Before the prompt is saved: may this user send one with this many input tokens? */
    boolean admit(String userId, int inputTokens) {
        return switch (mode) {
            case "none" -> true;
            case "flat" -> take("limit:flat", sizes.flat(), 1);
            case "per-user" -> take("limit:user:" + userId, sizes.perUser(), 1);
            case "budget" -> take("limit:budget:" + userId, budgetOf(userId), inputTokens + maxOutputTokens);
            default -> throw new IllegalStateException("lab.chat.limit=" + mode);
        };
    }

    /** The prompt will not run after all (queue full, or an error): give back what {@link #admit} took. */
    void refuse(String userId, int inputTokens) {
        switch (mode) {
            case "flat" -> take("limit:flat", sizes.flat(), -1);
            case "per-user" -> take("limit:user:" + userId, sizes.perUser(), -1);
            case "budget" -> take("limit:budget:" + userId, budgetOf(userId), -(inputTokens + maxOutputTokens));
            default -> { }
        }
    }

    /** The run ended after {@code outputTokens}: give back the output we reserved but did not use. */
    void finished(String userId, int outputTokens) {
        if (mode.equals("budget")) {
            take("limit:budget:" + userId, budgetOf(userId), -(maxOutputTokens - outputTokens));
        }
    }

    private Bucket budgetOf(String userId) {
        return sizes.budget().get(chats.tierOf(userId));
    }

    private boolean take(String key, Bucket b, long cost) {
        Long ok = redis.execute(TAKE, List.of(key),
                String.valueOf(b.capacity()), String.valueOf(b.perSecond()), String.valueOf(cost));
        return ok != null && ok == 1;
    }
}
