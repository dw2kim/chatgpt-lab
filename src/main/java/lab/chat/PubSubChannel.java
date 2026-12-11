package lab.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Step 5, the good option (and the one we break on purpose): Redis Pub/Sub, channel
 * {@code run:<id>:tokens}.
 *
 * <pre>
 * PUBLISH run:42:tokens "7 w007"       the generator, per token
 * PUBLISH run:42:tokens "end done"     the generator, at the end
 * SUBSCRIBE run:42:tokens              a reader
 * </pre>
 *
 * It works across instances: the generator does not know who listens. But Redis forwards a
 * message to whoever is subscribed at that moment and then forgets it. A reader that comes
 * late, or reconnects after a drop, misses every token sent in between. It cannot ask for
 * "everything after token 7": there is nothing to ask.
 */
@Component
@ConditionalOnProperty(name = "lab.chat.token-channel", havingValue = "pubsub")
class PubSubChannel implements TokenChannel {

    private final StringRedisTemplate redis;
    private final RedisConnectionFactory connections;

    PubSubChannel(StringRedisTemplate redis, RedisConnectionFactory connections) {
        this.redis = redis;
        this.connections = connections;
    }

    static String channel(long runId) {
        return "run:" + runId + ":tokens";
    }

    @Override
    public void publish(long runId, int seq, String token) {
        redis.convertAndSend(channel(runId), seq + " " + token);
    }

    @Override
    public void end(long runId, int lastSeq, String status) {
        redis.convertAndSend(channel(runId), "end " + status);
    }

    /** {@code after} is ignored: Pub/Sub remembers nothing, so we can only start from "now". */
    @Override
    public Reader reader(long runId, int after) {
        BlockingQueue<Event> inbox = new LinkedBlockingQueue<>();
        // One subscription connection per reader, closed with the reader. Simple; at scale you
        // would share one per instance.
        RedisConnection subscription = connections.getConnection();
        subscription.subscribe((message, pattern) -> {
            String[] parts = new String(message.getBody()).split(" ", 2);
            inbox.add(parts[0].equals("end")
                    ? new Event(0, null, parts[1])
                    : new Event(Integer.parseInt(parts[0]), parts[1], null));
        }, channel(runId).getBytes());

        return new Reader() {
            @Override
            public List<Event> next() throws InterruptedException {
                List<Event> events = new ArrayList<>();
                Event first = inbox.poll(1, TimeUnit.SECONDS);
                if (first != null) {
                    events.add(first);
                    inbox.drainTo(events);
                }
                return events;
            }

            @Override
            public void close() {
                subscription.close(); // unsubscribes
            }
        };
    }
}
