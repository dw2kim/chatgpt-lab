package lab.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

/** The in-memory buffer: a waiting reader wakes up on the next token or the end. */
class TokenBufferTest {

    @Test
    void aWaitingReaderGetsTheNextToken() throws Exception {
        TokenBuffer buffer = new TokenBuffer();
        buffer.open(1);
        buffer.append(1, "w001");

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<TokenBuffer.Slice> next = pool.submit(() -> buffer.await(1, 1)); // waits: nothing after 1 yet
            Thread.sleep(50);
            assertThat(next).isNotDone();

            buffer.append(1, "w002");
            assertThat(next.get().tokens()).containsExactly("w002");
        }
    }

    @Test
    void theEndWakesAReaderToo() throws Exception {
        TokenBuffer buffer = new TokenBuffer();
        buffer.open(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<TokenBuffer.Slice> next = pool.submit(() -> buffer.await(1, 0));
            Thread.sleep(50);
            buffer.end(1, "done");
            assertThat(next.get().tokens()).isEmpty();
            assertThat(next.get().endStatus()).isEqualTo("done");
        }
    }

    @Test
    void readDoesNotWait() {
        TokenBuffer buffer = new TokenBuffer();
        buffer.open(1);
        assertThat(buffer.read(1, 0).tokens()).isEmpty();
        assertThat(buffer.read(2, 0)).isNull(); // unknown run
    }
}
