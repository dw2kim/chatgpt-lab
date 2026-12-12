package lab.chat;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The API from docs/design/03-api.md, step 2 version. The caller is named by X-User-Id (no
 * login in the lab); it never comes from the body.
 */
@RestController
class ChatController {

    private final ChatService chats;
    private final ChatStore store;
    private final RunService runs;

    ChatController(ChatService chats, ChatStore store, RunService runs) {
        this.chats = chats;
        this.store = store;
        this.runs = runs;
    }

    record SendRequest(String content) {
    }

    @PostMapping("/chats")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> createChat(@RequestHeader("X-User-Id") String userId) {
        return Map.of("chatId", store.createChat(userId));
    }

    /**
     * Step 4: returns { runId } at once (202 Accepted: the answer is on its way). Follow it with
     * GET /runs/{runId}/stream (SSE).
     * Step 6: 429 when the GPU queue is full ("bounded"); the prompt is not saved.
     */
    @PostMapping("/chats/{chatId}/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Long> send(@RequestHeader("X-User-Id") String userId, @PathVariable long chatId,
                           @RequestBody SendRequest body) {
        if (body.content() == null || body.content().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "content is empty");
        }
        return Map.of("runId", runs.start(userId, chatId, body.content()));
    }

    @GetMapping("/chats")
    Page<Chat> listChats(@RequestHeader("X-User-Id") String userId,
                         @RequestParam(required = false) String cursor,
                         @RequestParam(defaultValue = "20") int limit) {
        return store.listChats(userId, cursor, clamp(limit));
    }

    @GetMapping("/chats/{chatId}/messages")
    Page<Message> listMessages(@RequestHeader("X-User-Id") String userId, @PathVariable long chatId,
                               @RequestParam(required = false) Long cursor,
                               @RequestParam(defaultValue = "50") int limit) {
        chats.requireChat(chatId, userId);
        return store.listMessages(chatId, cursor, clamp(limit));
    }

    private static int clamp(int limit) {
        return Math.max(1, Math.min(limit, 100));
    }
}
