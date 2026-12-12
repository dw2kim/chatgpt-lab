package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.ApiClient.tokensOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;

import lab.TestcontainersConfig;

/**
 * Step 6: 2 GPU slots and room for 2 runs in the queue. Send 8 prompts quickly (each answer
 * takes over a second, so none ends while we send). At most 2 + 2 are taken; the rest get 429,
 * and a refused prompt leaves no message and no run behind.
 */
@SpringBootTest(properties = {"lab.chat.queue=bounded", "lab.chat.queue-max=2",
        "lab.inference.slots=2", "lab.inference.first-token-ms=1000", "lab.inference.per-token-ms=5"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class BoundedQueueTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Test
    void aFullQueueSays429AndForgetsThePrompt() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        List<Long> taken = new ArrayList<>();
        List<Long> refusedChats = new ArrayList<>();

        for (int i = 0; i < 8; i++) {
            long chatId = api.createChat(user);
            MvcResult res = mvc.perform(post("/chats/{id}/messages", chatId).header("X-User-Id", user)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"prompt " + i + "\"}"))
                    .andReturn();
            int status = res.getResponse().getStatus();
            if (status == 202) {
                taken.add(((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.runId")).longValue());
            } else {
                assertThat(status).isEqualTo(429);
                refusedChats.add(chatId);
            }
        }

        // The bound: 2 generating + 2 waiting. (Fewer if a worker had not yet picked up its run.)
        assertThat(taken).hasSizeBetween(2, 4);
        assertThat(refusedChats).hasSize(8 - taken.size());

        // Every taken run still gives exactly one whole answer.
        for (long runId : taken) {
            String sse = api.stream(user, runId);
            assertThat(sse).contains("event: done");
            String saved = db.sql("SELECT content FROM messages WHERE run_id = :id")
                    .param("id", runId).query(String.class).single();
            assertThat(String.join(" ", tokensOf(sse))).isEqualTo(saved);
        }
        // A refused prompt left nothing behind.
        for (long chatId : refusedChats) {
            assertThat(db.sql("SELECT count(*) FROM messages WHERE chat_id = :id")
                    .param("id", chatId).query(Long.class).single()).isZero();
            assertThat(db.sql("SELECT count(*) FROM runs WHERE chat_id = :id")
                    .param("id", chatId).query(Long.class).single()).isZero();
            // Not even in the chat's title, and the chat did not move up the list.
            assertThat(db.sql("SELECT title IS NULL AND updated_at = created_at FROM chats WHERE id = :id")
                    .param("id", chatId).query(Boolean.class).single()).isTrue();
        }
    }
}
