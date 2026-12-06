package lab.chat;

import static lab.chat.ApiClient.lastIdOf;
import static lab.chat.ApiClient.newUser;
import static lab.chat.ApiClient.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;

/**
 * Step 5: drop the connection again and again; with the Redis Stream the user still sees every
 * token exactly once, in order, even though tokens kept coming while they were away.
 */
@SpringBootTest(properties = {"lab.chat.token-channel=stream",
        "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=10"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class ReconnectStreamTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Test
    void dropsAndReconnectsLoseNothing() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long runId = api.send(user, api.createChat(user), "explain the universe"); // 197 tokens, ~2 s

        List<String> shown = new ArrayList<>();
        int lastId = 0;
        int connections = 0;
        while (true) {
            connections++;
            String sse = api.stream(user, runId, lastId, 150); // dropped after ~150 ms
            shown.addAll(tokensOf(sse));
            lastId = lastIdOf(sse, lastId);
            if (sse.contains("event: ")) {
                break;
            }
            Thread.sleep(150); // away for a moment; the model keeps going
        }

        List<String> saved = Arrays.asList(db.sql("SELECT content FROM messages WHERE run_id = :id")
                .param("id", runId).query(String.class).single().split(" "));
        assertThat(connections).isGreaterThan(2); // it really did drop, several times
        assertThat(shown).isEqualTo(saved); // the invariant: no gap, no repeat
    }
}
