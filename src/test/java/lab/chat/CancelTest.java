package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.ApiClient.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import lab.TestcontainersConfig;

/**
 * Step 9: stop a run. One GPU slot, 20 ms per token, prompts picked for long answers (150+
 * tokens, 3+ s), so there is time to press stop.
 */
@SpringBootTest(properties = {"lab.inference.slots=1", "lab.inference.first-token-ms=0",
        "lab.inference.per-token-ms=20", "lab.chat.limit=none",
        "lab.chat.summary-fold-at=2", "lab.chat.summary-keep=1"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class CancelTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Autowired
    StringRedisTemplate redis;

    @Test
    void aStreamingRunStopsAndKeepsWhatWasShown() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long run = api.send(user, api.createChat(user), longPrompt(0));
        waitFor(run, "streaming");
        Thread.sleep(200); // the user reads a few words, then presses stop

        assertThat(cancel(user, run).getResponse().getContentAsString()).contains("\"status\":\"cancelling\"");
        String sse = api.stream(user, run);

        // The stream ends with "cancelled", early, and what was shown is exactly what was saved.
        assertThat(sse).endsWith("event: cancelled\ndata: \n\n");
        List<String> shown = tokensOf(sse);
        assertThat(shown.size()).isBetween(1, 149);
        assertThat(answerOf(run)).isEqualTo(String.join(" ", shown));
        assertThat(db.sql("SELECT output_tokens FROM runs WHERE id = :id").param("id", run)
                .query(Integer.class).single()).isEqualTo(shown.size());

        // Ended runs cannot be stopped again; someone else's run looks like no run.
        assertThat(cancel(user, run).getResponse().getStatus()).isEqualTo(409);
        assertThat(cancel(newUser(), run).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void aWaitingRunIsCancelledAtOnceAndTheSlotGoesToTheNextOne() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long a = api.send(user, api.createChat(user), longPrompt(0));
        waitFor(a, "streaming"); // a has the only slot
        long b = api.send(user, api.createChat(user), longPrompt(1));
        long c = api.send(user, api.createChat(user), "hi");

        // b never reached the GPU: cancelled right here, no answer, its stream ends at once.
        assertThat(cancel(user, b).getResponse().getContentAsString()).contains("\"status\":\"cancelled\"");
        assertThat(api.stream(user, b)).isEqualTo("event: cancelled\ndata: \n\n");
        assertThat(db.sql("SELECT count(*) FROM messages WHERE run_id = :id").param("id", b)
                .query(Long.class).single()).isZero();
        // ...and it left the queue, so it no longer takes a place a new prompt could use.
        assertThat(redis.opsForList().range(RedisRunQueue.KEY, 0, -1))
                .doesNotContain(String.valueOf(b)).contains(String.valueOf(c));

        // Stopping a frees the slot; c runs next and finishes.
        cancel(user, a);
        assertThat(api.stream(user, c)).endsWith("event: done\ndata: \n\n");
        assertThat(status(a)).isEqualTo("cancelled");
        assertThat(status(b)).isEqualTo("cancelled");
        assertThat(status(c)).isEqualTo("done");
    }

    @Test
    void aStoppedAnswerStillFoldsTheChat() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        long run = api.send(user, chat, longPrompt(0));
        waitFor(run, "streaming");
        Thread.sleep(200);

        // Fold at 2 open messages: the prompt plus the stopped answer must start a summary,
        // or a chat where the user keeps pressing stop grows until it hits 413.
        cancel(user, run);
        assertThat(api.stream(user, run)).endsWith("event: cancelled\ndata: \n\n");
        assertThat(db.sql("SELECT count(*) FROM summaries WHERE chat_id = :id").param("id", chat)
                .query(Long.class).single()).isEqualTo(1);
    }

    private MvcResult cancel(String user, long run) throws Exception {
        return mvc.perform(post("/runs/{id}/cancel", run).header("X-User-Id", user)).andReturn();
    }

    private String status(long run) {
        return db.sql("SELECT status FROM runs WHERE id = :id").param("id", run).query(String.class).single();
    }

    private String answerOf(long run) {
        return db.sql("SELECT content FROM messages WHERE run_id = :id").param("id", run)
                .query(String.class).single();
    }

    private void waitFor(long run, String wanted) throws InterruptedException {
        for (int i = 0; i < 100 && !status(run).equals(wanted); i++) {
            Thread.sleep(50);
        }
        assertThat(status(run)).isEqualTo(wanted);
    }

    /** A first prompt whose answer is 150+ tokens (the fake model: 20 + hash mod 181). */
    private static String longPrompt(int nth) {
        int found = 0;
        for (int i = 0; ; i++) {
            String p = "tell me a long story " + i;
            if (20 + Math.floorMod(("user: " + p).hashCode(), 181) >= 150 && found++ == nth) {
                return p;
            }
        }
    }
}
