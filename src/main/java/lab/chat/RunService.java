package lab.chat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import lab.inference.InferenceService;

/**
 * Step 4: sending a prompt no longer waits for the answer. It saves the prompt, creates a Run,
 * starts generation in the background, and returns the run id at once. The browser then follows
 * the tokens (SSE, see RunController).
 *
 * <p>Step 5: tokens go to Redis ({@link TokenChannel}), not to this app's memory, so any instance
 * can stream them. In this lab the instance that took the prompt also generates the answer: it
 * plays the GPU worker.
 */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);

    private final ChatStore chats;
    private final RunStore runs;
    private final TokenChannel channel;
    private final InferenceService model;
    private final int maxOutputTokens;
    // One cheap virtual thread per answer being generated (or waiting for a GPU slot).
    private final ExecutorService generators = Executors.newVirtualThreadPerTaskExecutor();

    RunService(ChatStore chats, RunStore runs, TokenChannel channel, InferenceService model,
               @Value("${lab.chat.max-output-tokens}") int maxOutputTokens) {
        this.chats = chats;
        this.runs = runs;
        this.channel = channel;
        this.model = model;
        this.maxOutputTokens = maxOutputTokens;
    }

    /** Returns at once with the new run's id. Short transactions only, as in step 2. */
    public long start(String userId, long chatId, String content) {
        chats.findChat(chatId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "chat not found"));
        Message prompt = chats.addMessage(chatId, "user", content);
        String fullPrompt = ChatService.buildPrompt(chats.allMessages(chatId));
        long runId = runs.createRun(chatId, prompt.id(), InferenceService.countTokens(fullPrompt));

        generators.submit(() -> generate(runId, chatId, fullPrompt));
        return runId;
    }

    private void generate(long runId, long chatId, String prompt) {
        StringBuilder answer = new StringBuilder();
        int[] count = {0};
        try {
            model.generate(prompt, maxOutputTokens, token -> {
                if (count[0] == 0) {
                    runs.markStreaming(runId); // the first token: we got a GPU slot
                }
                count[0]++;
                answer.append(answer.isEmpty() ? "" : " ").append(token);
                channel.publish(runId, count[0], token); // token number 1, 2, 3...
            });
            // Save first, then tell readers: when they see "done", the answer is in Postgres.
            runs.finish(runId, chatId, answer.toString(), count[0]);
            channel.end(runId, count[0], "done");
        } catch (RuntimeException e) {
            log.warn("run {} failed", runId, e);
            runs.markFailed(runId);
            channel.end(runId, count[0], "failed");
        }
    }

    public Run requireRun(long runId, String userId) {
        return runs.findRun(runId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found"));
    }
}
