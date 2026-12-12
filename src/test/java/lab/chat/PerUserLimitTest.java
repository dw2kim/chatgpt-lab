package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.LimitTestSupport.send;
import static lab.chat.LimitTestSupport.words;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;

/** Step 7, "per-user": one bucket per user (2 requests each, refills almost never). */
@SpringBootTest(properties = {"lab.chat.limit=per-user", "lab.chat.limits.per-user.capacity=2",
        "lab.chat.limits.per-user.per-second=0.001", "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class PerUserLimitTest {

    @Autowired
    MockMvc mvc;

    @Test
    void eachUserHasTheirOwnLimitCountedInRequests() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String heavy = newUser();
        String light = newUser();
        long heavyChat = api.createChat(heavy);
        long lightChat = api.createChat(light);

        // Requests, not cost: two huge prompts pass as easily as two short ones would.
        assertThat(send(mvc, heavy, heavyChat, words(5000))).isEqualTo(202);
        assertThat(send(mvc, heavy, api.createChat(heavy), words(5000))).isEqualTo(202);
        assertThat(send(mvc, heavy, heavyChat, "three")).isEqualTo(429);
        // The light user is not touched by the heavy one.
        assertThat(send(mvc, light, lightChat, "hello")).isEqualTo(202);
    }
}
