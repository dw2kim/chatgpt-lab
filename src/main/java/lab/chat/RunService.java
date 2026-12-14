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
 *
 * <p>Step 7: before anything is saved, the {@link RateLimiter} checks this user's limit. Over it:
 * 429 "over your limit", and nothing is written. Bigger than the whole bucket: 413, since waiting
 * would never help.
 *
 * <p>Step 8: what the model reads depends on {@link ContextBuilder}. Longer than the model's
 * context window: 413.
 */
@Service
public class RunService {

    private final ChatStore chats;
    private final RunStore runs;
    private final RunQueue queue;
    private final RateLimiter limiter;
    private final ContextBuilder context;
    private final InferenceService model;
    private final CancelSignal cancels;
    private final TokenChannel channel;

    RunService(ChatStore chats, RunStore runs, RunQueue queue, RateLimiter limiter,
               ContextBuilder context, InferenceService model, CancelSignal cancels, TokenChannel channel) {
        this.chats = chats;
        this.runs = runs;
        this.queue = queue;
        this.limiter = limiter;
        this.context = context;
        this.model = model;
        this.cancels = cancels;
        this.channel = channel;
    }

    /** Returns at once with the new run's id. Short transactions only, as in step 2. */
    public long start(String userId, long chatId, String content) {
        chats.findChat(chatId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "chat not found"));
        // Count what the model will read (step 8: lab.chat.context), before saving anything.
        int inputTokens = InferenceService.countTokens(context.promptWith(chatId, content));
        if (inputTokens > model.contextWindow()) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
                    "chat too long for the model (%d tokens, the limit is %d): start a new chat"
                            .formatted(inputTokens, model.contextWindow()));
        }
        if (!limiter.couldEverAdmit(userId, inputTokens)) {
            // Waiting would not help: this costs more than the whole bucket (step 8: long chats).
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
                    "too long for your budget: start a new chat or shorten the prompt");
        }
        if (!limiter.admit(userId, inputTokens)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "over your limit, try again later");
        }

        try {
            Message prompt = chats.addMessage(chatId, "user", content);
            long runId = runs.createRun(chatId, prompt.id(), inputTokens);
            if (!queue.offer(runId)) {
                // Full: undo the prompt and the run, so a refused prompt leaves no trace in the chat.
                runs.forget(runId);
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "at capacity, try again in a few seconds");
            }
            return runId;
        } catch (RuntimeException e) {
            // Queue full, or Postgres/Redis failed: nothing will run, so give back what the
            // limiter took. The user did not get to use it.
            try {
                limiter.refuse(userId, inputTokens);
            } catch (RuntimeException refundFailed) {
                e.addSuppressed(refundFailed);
            }
            throw e;
        }
    }

    /**
     * Step 9: the user pressed stop. Closing the tab is not a cancel (a dropped stream can come
     * back, step 5); this request is. Returns "cancelled" (it had not started: ended here) or
     * "cancelling" (a GPU worker has it: it stops within a few tokens and ends the stream).
     */
    public String cancel(String userId, long runId) {
        Run run = requireRun(runId, userId);
        if (runs.cancelQueued(runId)) {
            // Never reached a GPU: take it out of the line (so it frees its place for the next
            // prompt), end it for anyone streaming it, and give back the whole charge.
            queue.remove(runId);
            channel.end(runId, 0, "cancelled");
            limiter.refuse(userId, run.inputTokens());
            return "cancelled";
        }
        String status = requireRun(runId, userId).status();
        if (status.equals("streaming")) {
            cancels.request(runId);
            return "cancelling";
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "run already " + status);
    }

    public Run requireRun(long runId, String userId) {
        return runs.findRun(runId, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "run not found"));
    }
}
