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

/**
 * Step 8, "summary": when 6 messages are open, all but the newest 2 are folded into the
 * summary. Between folds the prompt only grows at the end.
 */
@SpringBootTest(properties = {"lab.chat.context=summary", "lab.chat.summary-fold-at=6",
        "lab.chat.summary-keep=2", "lab.chat.limit=none",
        "lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class SummaryContextTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient db;

    @Autowired
    StringRedisTemplate redis;

    @Test
    void olderTurnsBecomeAShortSummaryThatLosesDetails() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        List<String> prompts = List.of("my name is Daewon and my favorite number is 42",
                "second question", "third question", "fourth question", "fifth question");
        for (String q : prompts) {
            api.sendAndWait(user, chat, q);
        }

        // After turn 3, turns 1-2 were folded: the summary kept the name, not the number.
        String prompt = lastPrompt(redis, chat);
        assertThat(prompt.lines().findFirst().orElseThrow())
                .isEqualTo("summary: my name is Daewon and my ... / second question");
        assertThat(prompt).doesNotContain("favorite number").endsWith("user: fifth question");
        // Folded after turn 3 and after turn 5: one summarizer call per fold, not per turn.
        assertThat(db.sql("SELECT count(*) FROM summaries WHERE chat_id = :id")
                .param("id", chat).query(Long.class).single()).isEqualTo(2);
        // Its cost is everything it read: the 4 messages, each with its "user:" or "assistant:".
        assertThat(db.sql("""
                SELECT s.input_tokens = (SELECT sum(m.token_count) + count(*) FROM messages m
                                         WHERE m.chat_id = s.chat_id AND m.id <= s.through_message_id)
                FROM summaries s WHERE s.chat_id = :id ORDER BY s.id LIMIT 1""")
                .param("id", chat).query(Boolean.class).single()).isTrue();

        // No fold between turns 4 and 5: turn 5's prompt starts with all of turn 4's.
        List<Input> in = inputs(db, chat);
        assertThat(in.get(4).cachedTokens()).isEqualTo(in.get(3).inputTokens());
        // The fold itself changed the start once: turn 4 could reuse almost nothing.
        assertThat(in.get(3).cachedTokens()).isZero();
    }

    @Autowired
    ContextBuilder context;

    @Autowired
    ChatStore chats;

    @Test
    void aRunNeverUsesASummaryThatAlreadyHoldsItsOwnPrompt() throws Exception {
        ApiClient api = new ApiClient(mvc);
        String user = newUser();
        long chat = api.createChat(user);
        api.sendAndWait(user, chat, "first question");
        // A prompt is waiting for a GPU, and another run of this chat ended first and folded
        // everything, this prompt too.
        Message waiting = chats.addMessage(chat, "user", "please answer in French from now on");
        chats.addSummary(chat, waiting.id(), "first question / please answer in French ...", 10);

        // That summary is newer than this prompt: the run reads the chat word for word instead.
        String prompt = context.promptFor(chat, waiting.id());
        assertThat(prompt).startsWith("user: first question")
                .endsWith("user: please answer in French from now on");
    }
}
