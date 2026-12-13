package lab.inference;

import java.util.concurrent.Semaphore;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Plays the GPU workers. It has the timing and the scarcity of a real model, not the text.
 *
 * <ul>
 *   <li>Only {@code slots} answers are generated at once (the "GPUs").</li>
 *   <li>When every slot is busy, a caller <b>waits, with no limit</b> (ADR-0003, option B).
 *       Nothing decides who to admit: that is the naive design's flaw.</li>
 *   <li>First token after {@code firstTokenMs}, plus 1 ms per {@code inputTokensPerMs} input
 *       tokens (a longer prompt takes longer to read), then one token every {@code perTokenMs}.</li>
 *   <li>Answer length is 20 to 200 tokens, picked from the prompt, so a run repeats exactly.</li>
 *   <li>Tokens are numbered words: w001 w002 w003 ... A gap or a repeat is easy to spot.</li>
 *   <li>Step 8: a prompt longer than {@code contextWindow} tokens fails, as with a real model.</li>
 * </ul>
 */
@Service
public class FakeModel implements InferenceService {

    private final Semaphore slots;
    private final int totalSlots;
    private final long firstTokenMs;
    private final long perTokenMs;
    private final int inputTokensPerMs;
    private final int contextWindow;

    public FakeModel(@Value("${lab.inference.slots}") int slots,
                     @Value("${lab.inference.first-token-ms}") long firstTokenMs,
                     @Value("${lab.inference.per-token-ms}") long perTokenMs,
                     @Value("${lab.inference.input-tokens-per-ms}") int inputTokensPerMs,
                     @Value("${lab.inference.context-window}") int contextWindow) {
        this.slots = new Semaphore(slots, true); // fair: callers get a slot in arrival order
        this.totalSlots = slots;
        this.firstTokenMs = firstTokenMs;
        this.perTokenMs = perTokenMs;
        this.inputTokensPerMs = inputTokensPerMs;
        this.contextWindow = contextWindow;
    }

    @Override
    public void generate(String prompt, int maxTokens, TokenSink sink) {
        int input = InferenceService.countTokens(prompt);
        if (input > contextWindow) {
            throw new IllegalArgumentException(
                    "prompt has %d tokens, the context window is %d".formatted(input, contextWindow));
        }
        int length = Math.min(answerLength(prompt), maxTokens);
        slots.acquireUninterruptibly(); // option B: wait as long as it takes
        try {
            sleep(firstTokenMs + input / inputTokensPerMs);
            for (int i = 1; i <= length; i++) {
                if (i > 1) {
                    sleep(perTokenMs);
                }
                sink.onToken("w%03d".formatted(i));
            }
        } finally {
            slots.release();
        }
    }

    /** Slots generating right now. */
    public int busy() {
        return totalSlots - slots.availablePermits();
    }

    /** Callers waiting for a free slot (an estimate, good enough to watch). */
    public int waiting() {
        return slots.getQueueLength();
    }

    @Override
    public int contextWindow() {
        return contextWindow;
    }

    public int totalSlots() {
        return totalSlots;
    }

    /** 20..200, the same for the same prompt. */
    static int answerLength(String prompt) {
        return 20 + Math.floorMod(prompt.hashCode(), 181);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while generating", e);
        }
    }
}
