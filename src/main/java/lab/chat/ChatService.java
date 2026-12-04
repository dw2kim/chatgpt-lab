package lab.chat;

import java.util.List;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import lab.inference.InferenceService;

/**
 * The naive Chat Service (docs/design/04-high-level-design.md): synchronous. The caller waits
 * for the whole answer before it sees a single word.
 */
@Service
public class ChatService {

    private final ChatStore store;
    private final InferenceService model;
    private final int maxOutputTokens;

    ChatService(ChatStore store, InferenceService model,
                @Value("${lab.chat.max-output-tokens}") int maxOutputTokens) {
        this.store = store;
        this.model = model;
        this.maxOutputTokens = maxOutputTokens;
    }

    /**
     * Not @Transactional on purpose: generation takes seconds, and a transaction must never
     * stay open that long. Two short ones instead: save the prompt, then save the answer.
     */
    public Message send(String userId, long chatId, String content) {
        requireChat(chatId, userId);
        store.addMessage(chatId, "user", content);

        // Context carry-over: the whole chat so far (it ends with the new prompt).
        String prompt = buildPrompt(store.allMessages(chatId));

        StringBuilder answer = new StringBuilder();
        model.generate(prompt, maxOutputTokens, token -> {
            if (!answer.isEmpty()) {
                answer.append(' ');
            }
            answer.append(token);
        });
        return store.addMessage(chatId, "assistant", answer.toString());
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
