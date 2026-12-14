package lab.chat;

/**
 * Step 6: how a new run reaches a GPU slot. The Chat Service offers the run; a worker with a
 * free slot generates it ({@link RunWorker}).
 *
 * <p>Three versions, picked with {@code lab.chat.queue} (docs/design/05-deep-dives.md section 3):
 * <ul>
 * <li>{@code none}: no queue. Each run waits for a free slot in this app's memory, with no limit
 *     (steps 2-5). {@link NoQueue}.
 * <li>{@code queue}: a list in Redis. Every instance's workers pull from it when they have a free
 *     slot. Still no limit. {@link RedisRunQueue}.
 * <li>{@code bounded} (default): the same list, but at most {@code lab.chat.queue-max} runs may
 *     wait. The next one is refused, and the user gets 429 "at capacity". {@link RedisRunQueue}.
 * </ul>
 */
public interface RunQueue {

    /** Hand a run to the GPU workers. False: the queue is full, so the caller answers 429. */
    boolean offer(long runId);

    /** Step 9: a cancelled run leaves the line at once, so it stops taking a place in it. */
    default void remove(long runId) {
    }
}
