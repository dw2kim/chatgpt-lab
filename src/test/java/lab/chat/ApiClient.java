package lab.chat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;

/** Small helpers the API tests share: create a chat, send a prompt, read a run's SSE stream. */
final class ApiClient {

    private final MockMvc mvc;

    ApiClient(MockMvc mvc) {
        this.mvc = mvc;
    }

    static String newUser() {
        return "user-" + UUID.randomUUID();
    }

    long createChat(String user) throws Exception {
        String json = mvc.perform(post("/chats").header("X-User-Id", user))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.chatId")).longValue();
    }

    /** POST the prompt: 202 and a run id, right away. */
    long send(String user, long chatId, String content) throws Exception {
        String json = mvc.perform(post("/chats/{id}/messages", chatId).header("X-User-Id", user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"" + content + "\"}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(json, "$.runId")).longValue();
    }

    /** The raw SSE body. Returns when the run has ended. */
    String stream(String user, long runId) throws Exception {
        return mvc.perform(get("/runs/{id}/stream", runId).header("X-User-Id", user))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** Step 5: one connection that resumes after {@code lastEventId} and ends after about {@code dropAfterMs}. */
    String stream(String user, long runId, int lastEventId, long dropAfterMs) throws Exception {
        return mvc.perform(get("/runs/{id}/stream", runId).header("X-User-Id", user)
                        .header("Last-Event-ID", lastEventId).param("dropAfterMs", String.valueOf(dropAfterMs)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** The id of the last token event in an SSE body, or {@code otherwise} if it has none. */
    static int lastIdOf(String sse, int otherwise) {
        int last = otherwise;
        for (String event : sse.split("\n\n")) {
            if (event.startsWith("id: ")) {
                last = Integer.parseInt(event.substring(4, event.indexOf('\n')));
            }
        }
        return last;
    }

    /** The tokens in an SSE body: every "data: x" line that is not the end event's. */
    static List<String> tokensOf(String sse) {
        List<String> tokens = new ArrayList<>();
        for (String event : sse.split("\n\n")) {
            if (event.startsWith("id: ")) {
                tokens.add(event.substring(event.indexOf("data: ") + 6));
            }
        }
        return tokens;
    }

    /** Send and wait for the whole answer. Returns the answer's text. */
    String sendAndWait(String user, long chatId, String content) throws Exception {
        return String.join(" ", tokensOf(stream(user, send(user, chatId, content))));
    }
}
