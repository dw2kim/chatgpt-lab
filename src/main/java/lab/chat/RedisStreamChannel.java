package lab.chat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Step 5, the great option: one Redis Stream per run, key {@code run:<id>:tokens}.
 *
 * <p>Each token is one entry, and its entry id is the token number: token 7 is entry
 * {@code 7-0}. So "give me what comes after token 7" is simply {@code XREAD ... 7-0}, and the
 * SSE event id the browser sends back on reconnect ({@code Last-Event-ID: 7}) maps straight onto
 * it. Redis also refuses an id that is not larger than the last one, so a token can never be
 * stored twice.
 *
 * <pre>
 * XADD run:42:tokens MAXLEN ~ 1000 7-0 t w007      the generator, per token
 * XADD run:42:tokens MAXLEN ~ 1000 63-0 end done   the generator, at the end
 * XREAD COUNT 100 BLOCK 1000 STREAMS run:42:tokens 7-0    a reader, from token 8 on
 * </pre>
 *
 * The stream is not the record: the answer is saved in Postgres. The stream lives 10 minutes
 * while the run is going and 60 s after it ends; later readers get the answer from Postgres.
 */
@Component
@ConditionalOnProperty(name = "lab.chat.token-channel", havingValue = "stream", matchIfMissing = true)
class RedisStreamChannel implements TokenChannel {

    static final long MAX_LEN = 1000;                                   // answers are 200 tokens at most
    static final Duration WHILE_RUNNING = Duration.ofMinutes(10);
    static final Duration AFTER_END = Duration.ofSeconds(60);
    static final Duration WAIT = Duration.ofSeconds(1);

    private final StringRedisTemplate redis;

    RedisStreamChannel(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static String key(long runId) {
        return "run:" + runId + ":tokens";
    }

    @Override
    public void publish(long runId, int seq, String token) {
        add(runId, seq, Map.of("t", token));
        if (seq == 1) {
            redis.expire(key(runId), WHILE_RUNNING); // in case the generator dies: Redis cleans up
        }
    }

    @Override
    public void end(long runId, int lastSeq, String status) {
        add(runId, lastSeq + 1, Map.of("end", status));
        redis.expire(key(runId), AFTER_END);
    }

    private void add(long runId, int seq, Map<String, String> fields) {
        redis.opsForStream().add(
                StreamRecords.newRecord().in(key(runId)).withId(RecordId.of(seq, 0)).ofMap(fields),
                XAddOptions.maxlen(MAX_LEN).approximateTrimming(true));
    }

    @Override
    public Reader reader(long runId, int after) {
        return new Reader() {
            String lastId = after + "-0";

            @Override
            public List<Event> next() {
                List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                        StreamReadOptions.empty().count(100).block(WAIT),
                        StreamOffset.create(key(runId), ReadOffset.from(lastId)));
                List<Event> events = new ArrayList<>();
                if (records == null) {
                    return events;
                }
                for (MapRecord<String, Object, Object> r : records) {
                    lastId = r.getId().getValue();
                    int seq = (int) (long) r.getId().getTimestamp();
                    events.add(new Event(seq, (String) r.getValue().get("t"), (String) r.getValue().get("end")));
                }
                return events;
            }

            @Override
            public void close() {
                // nothing to release: XREAD keeps no state in Redis
            }
        };
    }
}
