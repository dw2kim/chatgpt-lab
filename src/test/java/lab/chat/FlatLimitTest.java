package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.LimitTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;

/** Step 7, "flat": one bucket for everyone (2 requests, refills almost never). */
@SpringBootTest(properties = {"lab.chat.limit=flat", "lab.chat.limits.flat.capacity=2",
        "lab.chat.limits.flat.per-second=0.001", "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class FlatLimitTest {

    @Autowired
    MockMvc mvc;

    @Test
    void oneHeavyUserUsesUpTheLimitForEveryone() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String heavy = newUser();
        String light = newUser();
        long heavyChat = api.createChat(heavy);
        long lightChat = api.createChat(light);

        assertThat(send(mvc, heavy, heavyChat, "one")).isEqualTo(202);
        assertThat(send(mvc, heavy, heavyChat, "two")).isEqualTo(202);
        // The light user sent nothing before, and is refused for the heavy user's traffic.
        assertThat(send(mvc, light, lightChat, "hello")).isEqualTo(429);
    }
}
