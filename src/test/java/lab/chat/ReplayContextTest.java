package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.ContextTestSupport.inputs;
import static lab.chat.ContextTestSupport.lastPrompt;
import static lab.chat.LimitTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;
import lab.chat.ContextTestSupport.Input;

/** Step 8, "replay": the model reads every message, every turn, until the window is full. */
@SpringBootTest(properties = {"lab.chat.context=replay", "lab.inference.context-window=600",
        "lab.chat.limit=none", "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class ReplayContextTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Autowired
    StringRedisTemplate redis;

    @Test
    void everyTurnReadsTheWholeChatAndThePreviousPromptIsAPrefix() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        for (String q : List.of("first question", "second question", "third question")) {
            api.sendAndWait(user, chat, q);
        }

        // 3 prompts and 2 answers: every message so far.
        assertThat(lastPrompt(redis, chat).lines()).hasSize(5).first().isEqualTo("user: first question");
        // Each prompt starts with the whole previous one: all of it could come from a cache.
        List<Input> in = inputs(db, chat);
        assertThat(in.get(1).cachedTokens()).isEqualTo(in.get(0).inputTokens());
        assertThat(in.get(2).cachedTokens()).isEqualTo(in.get(1).inputTokens());
        assertThat(in.get(2).inputTokens()).isGreaterThan(in.get(1).inputTokens());
    }

    @Test
    void pastTheContextWindowTheChatIsRefused() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        int status = 0;
        for (int turn = 1; turn <= 30 && status != 413; turn++) {
            status = send(mvc, user, chat, "question " + turn);
            if (status == 202) {
                api.stream(user, runOfLastPrompt(chat)); // wait for the answer
            }
        }
        assertThat(status).isEqualTo(413);
        // Nothing past the window was ever sent to the model, and the refused prompt was not saved.
        assertThat(inputs(db, chat)).allSatisfy(i -> assertThat(i.inputTokens()).isLessThanOrEqualTo(600));
        assertThat(db.sql("SELECT count(*) FROM messages WHERE chat_id = :id AND role = 'user'")
                .param("id", chat).query(Long.class).single())
                .isEqualTo(inputs(db, chat).size());
    }

    private long runOfLastPrompt(long chat) {
        return db.sql("SELECT max(id) FROM runs WHERE chat_id = :id").param("id", chat).query(Long.class).single();
    }
}
