package lab.chat;

import java.time.Duration;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Step 9: "stop this run", from the cancel request to the GPU worker, which may be on another
 * instance. A Redis key per run; the worker looks at it every few tokens. Short-lived, like all
 * Redis state here: the record of the cancel is the run's status in Postgres.
 */
@Component
class CancelSignal {

    /** The worker looks once per this many tokens: at 50 ms a token, within 250 ms. */
    static final int CHECK_EVERY = 5;

    private final StringRedisTemplate redis;

    CancelSignal(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void request(long runId) {
        redis.opsForValue().set(key(runId), "1", Duration.ofMinutes(10));
    }

    boolean requested(long runId) {
        return Boolean.TRUE.equals(redis.hasKey(key(runId)));
    }

    private static String key(long runId) {
        return "run:" + runId + ":cancel";
    }
}
