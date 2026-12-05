package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.ApiClient.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;

import lab.TestcontainersConfig;

/** Step 4: a prompt starts a Run; its tokens arrive by SSE or polling. Real Postgres. */
@SpringBootTest(properties = {"lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class RunApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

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
    void pollingGivesTheSameTokens() throws Exception {
        String user = newUser();
        long runId = api.send(user, api.createChat(user), "hello there");

        List<String> polled = new ArrayList<>();
        String state = "running";
        int after = 0;
        while (state.equals("running")) {
            String json = mvc.perform(get("/runs/{id}/tokens", runId).param("after", String.valueOf(after))
                            .header("X-User-Id", user))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            List<String> tokens = JsonPath.read(json, "$.tokens");
            polled.addAll(tokens);
            after = JsonPath.read(json, "$.next");
            state = JsonPath.read(json, "$.status");
        }

        assertThat(state).isEqualTo("done");
        assertThat(polled).isEqualTo(tokensOf(api.stream(user, runId)));
    }

    @Test
    void anotherUsersRunIsNotFound() throws Exception {
        String user = newUser();
        long runId = api.send(user, api.createChat(user), "hello there");

        mvc.perform(get("/runs/{id}/stream", runId).header("X-User-Id", newUser()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/runs/{id}/tokens", runId).header("X-User-Id", newUser()))
                .andExpect(status().isNotFound());
    }
}
