package lab.chat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * Step 6, options "queue" and "bounded": one Redis list, {@code runs:queue}, of run ids.
 *
 * <ul>
 * <li>The Chat Service pushes a run id on the right (RPUSH).
 * <li>Each instance starts one worker per GPU slot. A worker waits on the left (BLPOP) and takes
 *     the next run the moment it is free. Workers <b>pull</b> when they have room, so a run
 *     goes to whichever instance has an idle slot, not to the one that took the request.
 * <li>"bounded": at most {@code lab.chat.queue-max} runs may wait. The check and the push are
 *     one Lua script, so 200 requests at once cannot all see "19 waiting" and all push.
 * </ul>
 *
 * <p>Not built (ADR-0006): if an instance dies between BLPOP and the end of the run, that run is
 * lost. A reliable queue would move it to a "processing" list (BLMOVE) or use a Stream consumer
 * group, and hand it to another worker when nobody finishes it.
 */
@Component
@ConditionalOnExpression("'${lab.chat.queue}' == 'queue' or '${lab.chat.queue}' == 'bounded'")
class RedisRunQueue implements RunQueue {

    private static final Logger log = LoggerFactory.getLogger(RedisRunQueue.class);
    static final String KEY = "runs:queue";

    // Check and push in one step: Redis runs a script with nothing else in between.
    private static final RedisScript<Long> OFFER = RedisScript.of("""
            if redis.call('LLEN', KEYS[1]) >= tonumber(ARGV[2]) then
              return 0
            end
            redis.call('RPUSH', KEYS[1], ARGV[1])
            return 1""", Long.class);

    private final StringRedisTemplate redis;
    private final RunWorker worker;
    private final int workers;
    private final long max;
    private final AtomicBoolean running = new AtomicBoolean(true);

    RedisRunQueue(StringRedisTemplate redis, RunWorker worker,
                  @Value("${lab.chat.queue}") String mode,
                  @Value("${lab.chat.queue-max}") int queueMax,
                  @Value("${lab.inference.slots}") int slots) {
        this.redis = redis;
        this.worker = worker;
        this.workers = slots;
        this.max = mode.equals("bounded") ? queueMax : Long.MAX_VALUE;
    }

    @Override
    public boolean offer(long runId) {
        Long ok = redis.execute(OFFER, List.of(KEY), String.valueOf(runId), String.valueOf(max));
        return ok != null && ok == 1;
    }

    @Override
    public void remove(long runId) {
        redis.opsForList().remove(KEY, 1, String.valueOf(runId)); // LREM
    }

    /** One worker per GPU slot, so a worker that took a run always finds a free slot. */
    @PostConstruct
    void startWorkers() {
        for (int i = 0; i < workers; i++) {
            Thread.ofVirtual().name("gpu-worker-" + i).start(this::work);
        }
    }

    private void work() {
        while (running.get()) {
            try {
                String runId = redis.opsForList().leftPop(KEY, Duration.ofSeconds(1)); // BLPOP
                if (runId != null) {
                    worker.run(Long.parseLong(runId));
                }
            } catch (RuntimeException e) {
                if (running.get()) { // e.g. Redis is down: wait a moment, then try again
                    log.warn("worker: {}", e.getMessage());
                    sleep(1000);
                }
            }
        }
    }

    @PreDestroy
    void stopWorkers() {
        running.set(false);
    }

    /** Every 2 s, while runs are waiting: how long the line is. */
    @Scheduled(fixedRate = 2000)
    void report() {
        Long waiting = redis.opsForList().size(KEY);
        if (waiting != null && waiting > 0) {
            log.info("queue: {} runs waiting{}", waiting, max == Long.MAX_VALUE ? "" : " (max " + max + ")");
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
