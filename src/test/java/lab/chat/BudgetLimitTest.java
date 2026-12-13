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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

import lab.TestcontainersConfig;

/**
 * Step 7, "budget": a bucket of tokens per user, sized by tier. Free: 1,000 tokens; pro: 5,000.
 * Refills almost never, so the numbers below are exact. A prompt reserves its input + 200.
 */
@SpringBootTest(properties = {"lab.chat.limit=budget",
        "lab.chat.limits.budget.free.capacity=1000", "lab.chat.limits.budget.free.per-second=0.001",
        "lab.chat.limits.budget.pro.capacity=5000", "lab.chat.limits.budget.pro.per-second=0.001",
        "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class BudgetLimitTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Autowired
    StringRedisTemplate redis;

    @Test
    void aPromptCostsItsTokensNotOneRequest() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);

        // 900 words + "user:" = 901 input tokens, + 200 reserved = 1,101 > 1,000, the whole
        // bucket: no wait would help, so 413, and nothing was saved.
        assertThat(send(mvc, user, chat, words(900))).isEqualTo(413);
        assertThat(db.sql("SELECT count(*) FROM messages WHERE chat_id = :id")
                .param("id", chat).query(Long.class).single()).isZero();

        // A short prompt costs little: many fit where one huge one did not.
        for (int i = 0; i < 4; i++) {
            assertThat(send(mvc, user, api.createChat(user), "hi")).isEqualTo(202);
        }
    }

    @Test
    void aSecondBigPromptWaitsForTheRefill() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        // 501 + 200 = 701 each. The first fits; after it at most 299 + 200 (refund) are left.
        assertThat(send(mvc, user, api.createChat(user), words(500))).isEqualTo(202);
        assertThat(send(mvc, user, api.createChat(user), words(500))).isEqualTo(429);
    }

    @Test
    void unusedOutputIsGivenBack() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        String answer = api.sendAndWait(user, chat, "explain the universe"); // 4 input tokens
        int output = answer.split(" ").length;
        // Paid: 4 input + the output actually made. The rest of the 200 reserved comes back,
        // just after "done" (wait up to 5 s for it).
        double paid = 4 + output;
        double left = 0;
        for (int i = 0; i < 50 && left < 1000 - paid; i++) {
            left = Double.parseDouble((String) redis.opsForHash().get("limit:budget:" + user, "tokens"));
            Thread.sleep(100);
        }
        assertThat(left).isBetween(1000 - paid, 1000 - paid + 1);
    }

    @Test
    void aProUserHasABiggerBudget() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        db.sql("UPDATE users SET tier = 'pro' WHERE id = :id").param("id", user).update();

        assertThat(send(mvc, user, chat, words(900))).isEqualTo(202); // refused for free, above
    }
}
