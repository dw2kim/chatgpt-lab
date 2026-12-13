package lab.chat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Step 7: send a prompt and return only the HTTP status (202 taken, 429 or 413 refused). */
final class LimitTestSupport {

    private LimitTestSupport() {
    }

    static int send(MockMvc mvc, String user, long chatId, String content) throws Exception {
        return mvc.perform(post("/chats/{id}/messages", chatId).header("X-User-Id", user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"" + content + "\"}"))
                .andReturn().getResponse().getStatus();
    }

    /** A prompt of n words. */
    static String words(int n) {
        return "word ".repeat(n).strip();
    }
}
