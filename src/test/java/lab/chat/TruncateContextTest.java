package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.ContextTestSupport.inputs;
import static lab.chat.ContextTestSupport.lastPrompt;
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

/** Step 8, "truncate": only the newest 4 messages. A fixed size, and the start moves every turn. */
@SpringBootTest(properties = {"lab.chat.context=truncate", "lab.chat.truncate-keep=4",
        "lab.chat.limit=none", "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class TruncateContextTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Autowired
    StringRedisTemplate redis;

    @Test
    void onlyTheNewestMessagesAreRead() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        for (String q : List.of("my name is Daewon", "second question", "third question", "fourth question")) {
            api.sendAndWait(user, chat, q);
        }

        // 7 messages before the 4th answer; the model read the newest 4, ending with the prompt.
        List<String> lines = lastPrompt(redis, chat).lines().toList();
        assertThat(lines).hasSize(4).last().isEqualTo("user: fourth question");
        assertThat(lastPrompt(redis, chat)).doesNotContain("Daewon"); // forgotten
        // The window slid: the first message changed, so nothing could be cached.
        Input last = inputs(db, chat).getLast();
        assertThat(last.cachedTokens()).isZero();
    }
}
