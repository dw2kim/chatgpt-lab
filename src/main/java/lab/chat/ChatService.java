package lab.chat;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Chat rules shared by the endpoints. Sending a prompt moved to RunService in step 4 (it no
 * longer waits for the answer). Building the prompt moved to ContextBuilder in step 8.
 */
@Service
public class ChatService {

    private final ChatStore store;

    ChatService(ChatStore store) {
        this.store = store;
    }

    public Chat requireChat(long chatId, String userId) {
        return store.findChat(chatId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "chat not found"));
    }
}
