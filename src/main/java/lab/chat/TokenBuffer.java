package lab.chat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Step 4: the tokens of each running answer, kept in this app's memory so a reader can follow
 * them while they are made. Both polling and SSE read from here, so the only difference
 * between them is how tokens travel to the browser.
 *
 * <p>It lives in one process: if the app restarts, the live tokens are gone (the finished
 * message is still in Postgres). Step 5 moves this to Redis.
 */
@Component
public class TokenBuffer {

    /** Tokens after an offset, and whether the run has ended ("done" or "failed"). */
    public record Slice(List<String> tokens, String endStatus) {
        public boolean ended() {
            return endStatus != null;
        }
    }

    private static final Duration KEEP_AFTER_END = Duration.ofSeconds(60);

    private static final class Entry {
        final List<String> tokens = new ArrayList<>();
        String endStatus;      // null while running
        Instant endedAt;
    }

    private final Map<Long, Entry> runs = new ConcurrentHashMap<>();

    public void open(long runId) {
        runs.put(runId, new Entry());
    }

    public void append(long runId, String token) {
        Entry e = runs.get(runId);
        synchronized (e) {
            e.tokens.add(token);
            e.notifyAll(); // wake readers waiting for more
        }
    }

    public void end(long runId, String status) {
        Entry e = runs.get(runId);
        synchronized (e) {
            e.endStatus = status;
            e.endedAt = Instant.now();
            e.notifyAll();
        }
    }

    /** What is there now, without waiting (polling). Null if this run is not in memory. */
    public Slice read(long runId, int after) {
        Entry e = runs.get(runId);
        if (e == null) {
            return null;
        }
        synchronized (e) {
            return slice(e, after);
        }
    }

    /**
     * Waits until there is at least one token after {@code after}, or the run ended (SSE).
     * Null if this run is not in memory.
     */
    public Slice await(long runId, int after) throws InterruptedException {
        Entry e = runs.get(runId);
        if (e == null) {
            return null;
        }
        synchronized (e) {
            while (e.tokens.size() <= after && e.endStatus == null) {
                e.wait();
            }
            return slice(e, after);
        }
    }

    private static Slice slice(Entry e, int after) {
        return new Slice(List.copyOf(e.tokens.subList(after, e.tokens.size())), e.endStatus);
    }

    /** Ended runs stay 60 s for late readers; after that, the answer is read from Postgres. */
    @Scheduled(fixedRate = 10_000)
    void forgetOldRuns() {
        Instant cutoff = Instant.now().minus(KEEP_AFTER_END);
        runs.values().removeIf(e -> {
            synchronized (e) {
                return e.endedAt != null && e.endedAt.isBefore(cutoff);
            }
        });
    }
}
