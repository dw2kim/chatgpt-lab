package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.ApiClient.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;

/** Step 4: a prompt starts a Run; its tokens arrive by SSE. Real Postgres and Redis. */
@SpringBootTest(properties = {"lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class RunApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Autowired
    TokenChannel channel;

    ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient(mvc);
    }

    @Test
    void sseSendsEveryTokenInOrderThenDone() throws Exception {
        String user = newUser();
        long runId = api.send(user, api.createChat(user), "hello there");

        String sse = api.stream(user, runId);

        List<String> tokens = tokensOf(sse);
        assertThat(tokens).isNotEmpty();
        for (int i = 0; i < tokens.size(); i++) {
            assertThat(tokens.get(i)).isEqualTo("w%03d".formatted(i + 1)); // no gap, no repeat
        }
        assertThat(sse).startsWith("id: 1\ndata: w001\n\n").endsWith("event: done\ndata: \n\n");
    }

    @Test
    void aRunSavesExactlyOneAnswerAndEndsDone() throws Exception {
        String user = newUser();
        long chatId = api.createChat(user);
        long runId = api.send(user, chatId, "hello there");
        List<String> streamed = tokensOf(api.stream(user, runId));

        List<String> answers = db.sql("SELECT content FROM messages WHERE run_id = :runId")
                .param("runId", runId).query(String.class).list();
        assertThat(answers).containsExactly(String.join(" ", streamed));

        Run run = db.sql("SELECT id, chat_id, message_id, status, model, input_tokens, output_tokens, created_at FROM runs WHERE id = :id")
                .param("id", runId).query(Run.class).single();
        assertThat(run.status()).isEqualTo("done");
        assertThat(run.outputTokens()).isEqualTo(streamed.size());
        assertThat(run.inputTokens()).isEqualTo(3); // "user: hello there"
    }

    @Test
    void theDatabaseRefusesASecondAnswerForTheSameRun() throws Exception {
        String user = newUser();
        long chatId = api.createChat(user);
        long runId = api.send(user, chatId, "hello there");
        api.stream(user, runId);

        assertThatThrownBy(() -> db.sql("""
                INSERT INTO messages (chat_id, role, content, token_count, run_id)
                VALUES (:chatId, 'assistant', 'again', 1, :runId)""")
                .param("chatId", chatId).param("runId", runId).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aReconnectAfterTheEndGetsTheRestFromPostgres() throws Exception {
        String user = newUser();
        long runId = api.send(user, api.createChat(user), "hello there");
        List<String> all = tokensOf(api.stream(user, runId));

        String rest = api.stream(user, runId, 10, 60_000);

        assertThat(tokensOf(rest)).isEqualTo(all.subList(10, all.size()));
        assertThat(rest).startsWith("id: 11\n").endsWith("event: done\ndata: \n\n");
    }

    @Test
    void theStreamStoresEachTokenNumberOnce() {
        long runId = 1_000_000 + System.nanoTime() % 1_000_000; // a run nobody else uses
        channel.publish(runId, 1, "w001");

        // Redis refuses an entry id that is not larger than the last one: no repeats, ever.
        assertThatThrownBy(() -> channel.publish(runId, 1, "w001"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void anotherUsersRunIsNotFound() throws Exception {
        String user = newUser();
        long runId = api.send(user, api.createChat(user), "hello there");

        mvc.perform(get("/runs/{id}/stream", runId).header("X-User-Id", newUser()))
                .andExpect(status().isNotFound());
    }
}
