package lab.chat;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import lab.inference.InferenceService;

/**
 * Plays the GPU worker: generates one run's answer, sends each token to the {@link TokenChannel},
 * and saves the answer in Postgres. Steps 4-5 did this inside RunService; step 6 moved it here so
 * the queue ({@link RunQueue}) decides <b>when</b> it runs.
 *
 * <p>It needs only the run id: the prompt is rebuilt from Postgres (the chat up to the run's
 * user message), so a queue entry is tiny, and any instance can pick it up.
 */
@Component
class RunWorker {

    private static final Logger log = LoggerFactory.getLogger(RunWorker.class);

    private final ChatStore chats;
    private final RunStore runs;
    private final TokenChannel channel;
    private final InferenceService model;
    private final RateLimiter limiter;
    private final int maxOutputTokens;

    RunWorker(ChatStore chats, RunStore runs, TokenChannel channel, InferenceService model,
              RateLimiter limiter, @Value("${lab.chat.max-output-tokens}") int maxOutputTokens) {
        this.chats = chats;
        this.runs = runs;
        this.channel = channel;
        this.model = model;
        this.limiter = limiter;
        this.maxOutputTokens = maxOutputTokens;
    }

    /**
     * Every failure after this point marks the run {@code failed}: the run id is already off the
     * queue, so nobody else will ever take it. (If Postgres is down, even that fails; then the run
     * stays stuck, like a worker crash. ADR-0007.)
     */
    void run(long runId) {
        StringBuilder answer = new StringBuilder();
        int[] count = {0};
        String userId = null;
        try {
            Run run = runs.findRun(runId).orElse(null);
            if (run == null || !run.status().equals("queued")) {
                return; // gone, or already taken: nothing to do
            }
            userId = chats.ownerOf(run.chatId());
            List<Message> history = chats.allMessages(run.chatId()).stream()
                    .filter(m -> m.id() <= run.messageId()).toList();
            String prompt = ChatService.buildPrompt(history);

            model.generate(prompt, maxOutputTokens, token -> {
                if (count[0] == 0) {
                    runs.markStreaming(runId); // the first token: we got a GPU slot
                }
                count[0]++;
                answer.append(answer.isEmpty() ? "" : " ").append(token);
                channel.publish(runId, count[0], token); // token number 1, 2, 3...
            });
            // Save first, then tell readers: when they see "done", the answer is in Postgres.
            runs.finish(runId, run.chatId(), answer.toString(), count[0]);
            channel.end(runId, count[0], "done");
        } catch (RuntimeException e) {
            log.warn("run {} failed", runId, e);
            try {
                runs.markFailed(runId);
                channel.end(runId, count[0], "failed");
            } catch (RuntimeException again) {
                log.error("run {} could not be marked failed; it stays stuck", runId, again);
            }
        }
        // Step 7: done or failed, the user pays only for the tokens made; give back the rest.
        if (userId != null) {
            try {
                limiter.finished(userId, count[0]);
            } catch (RuntimeException e) {
                log.warn("run {}: could not give back unused tokens", runId, e);
            }
        }
    }
}
