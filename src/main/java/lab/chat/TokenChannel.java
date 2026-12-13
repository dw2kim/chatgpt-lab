package lab.chat;

import java.util.List;

/**
 * Step 5: how a run's tokens travel from the generator to whoever streams them. It lives in
 * Redis, keyed by run id, so any app instance can serve the reader, and the reader can come back
 * later (a reconnect, or another instance after a restart).
 *
 * <p>Two versions, picked with {@code lab.chat.token-channel} (docs/design/05-deep-dives.md
 * section 2):
 * <ul>
 * <li>{@code stream} (default): a Redis Stream. Remembers the tokens, so a reader can start from
 *     any token number. {@link RedisStreamChannel}.
 * <li>{@code pubsub}: Redis Pub/Sub. Fire and forget: a token sent while nobody listens is lost
 *     for good. {@link PubSubChannel}. Here to break the invariant on purpose.
 * </ul>
 */
public interface TokenChannel {

    /** Token number {@code seq} (1, 2, 3...), or the end of the run when {@code end} is set. */
    record Event(int seq, String token, String end) {
        boolean isEnd() {
            return end != null;
        }
    }

    /** The generator: token number {@code seq} of this run. */
    void publish(long runId, int seq, String token);

    /** The generator: the run ended ("done", "failed" or, step 9, "cancelled") after {@code lastSeq} tokens. */
    void end(long runId, int lastSeq, String status);

    /** A reader that wants the tokens after token number {@code after}. Close it when done. */
    Reader reader(long runId, int after);

    interface Reader extends AutoCloseable {
        /** The next events, in order. Waits up to about a second; empty if nothing came. */
        List<Event> next() throws InterruptedException;

        @Override
        void close();
    }
}
