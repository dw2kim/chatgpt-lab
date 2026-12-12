package lab.chat;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import lab.inference.InferenceService;

/**
 * Step 4: sending a prompt no longer waits for the answer. It saves the prompt, creates a Run,
 * and returns the run id at once. The browser then follows the tokens (SSE, see RunController).
 *
 * <p>Step 5: tokens go to Redis ({@link TokenChannel}), not to this app's memory, so any instance
 * can stream them.
 *
 * <p>Step 6: the run goes to a queue ({@link RunQueue}); a GPU worker ({@link RunWorker}) takes it
 * when a slot is free. If the queue is full, the user gets 429 at once instead of a long wait.
 */
@Service
public class RunService {

    private final ChatStore chats;
    private final RunStore runs;
    private final RunQueue queue;

    RunService(ChatStore chats, RunStore runs, RunQueue queue) {
        this.chats = chats;
        this.runs = runs;
        this.queue = queue;
    }

    /** Returns at once with the new run's id. Short transactions only, as in step 2. */
    public long start(String userId, long chatId, String content) {
        chats.findChat(chatId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "chat not found"));
        Message prompt = chats.addMessage(chatId, "user", content);
        String fullPrompt = ChatService.buildPrompt(chats.allMessages(chatId));
        long runId = runs.createRun(chatId, prompt.id(), InferenceService.countTokens(fullPrompt));

        if (!queue.offer(runId)) {
            // Full: undo the prompt and the run, so a refused prompt leaves no trace in the chat.
            runs.forget(runId);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "at capacity, try again in a few seconds");
        }
        return runId;
    }

    public Run requireRun(long runId, String userId) {
        return runs.findRun(runId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found"));
    }
}
