package lab.chat;

import static lab.chat.ApiClient.newUser;
import static lab.chat.LimitTestSupport.send;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;

/**
 * Step 7: the limiter takes tokens before the prompt is saved. If anything after that fails
 * (here: the queue throws, as if Redis were down), nothing runs, so the tokens come back.
 */
@SpringBootTest(properties = {"lab.chat.limit=budget",
        "lab.chat.limits.budget.free.capacity=1000", "lab.chat.limits.budget.free.per-second=0.001"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class RefundOnErrorTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    StringRedisTemplate redis;

    @MockitoBean
    RunQueue queue;

    @Test
    void aFailedSendCostsNothing() throws Exception {
        when(queue.offer(anyLong())).thenThrow(new IllegalStateException("redis down"));
        String user = newUser();
        long chat = new ApiClient(mvc).createChat(user);

        assertThatThrownBy(() -> send(mvc, user, chat, "hi")).hasRootCauseMessage("redis down");

        double left = Double.parseDouble((String) redis.opsForHash().get("limit:budget:" + user, "tokens"));
        assertThat(left).isBetween(999.0, 1000.0); // taken 202, given back 202
    }
}
