package lab.chat;

import java.util.List;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Chat rules shared by the endpoints. Sending a prompt moved to RunService in step 4 (it no
 * longer waits for the answer).
 */
@Service
public class ChatService {

    private final ChatStore store;

    ChatService(ChatStore store) {
        this.store = store;
    }

    /** "user: ...\nassistant: ...\nuser: ...". The model sees every turn, every time. */
    static String buildPrompt(List<Message> history) {
        return history.stream()
                .map(m -> m.role() + ": " + m.content())
                .collect(Collectors.joining("\n"));
    }

    public Chat requireChat(long chatId, String userId) {
        return store.findChat(chatId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "chat not found"));
    }
}
