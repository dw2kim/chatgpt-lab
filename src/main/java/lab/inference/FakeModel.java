package lab.inference;

import java.util.concurrent.Semaphore;
import java.util.stream.IntStream;

import org.springframework.beans.factory.annotation.Autowired;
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
 *   <li>Tokens are numbered words: w001 w002 w003 ... A gap or a repeat is easy to spot.
 *       With {@code words=text} (the live demo, ADR-0011) they are words of {@link #TEXT}
 *       instead, starting at a place picked from the prompt; the SSE id still numbers them.</li>
 *   <li>Step 8: a prompt longer than {@code contextWindow} tokens fails, as with a real model.</li>
 * </ul>
 */
@Service
public class FakeModel implements InferenceService {

    /** What the demo's answers say ({@code words=text}). One token = one word, no spaces. */
    static final String[] TEXT = """
            This is a sample answer from a pretend model. There is no real model here, only
            something that behaves like one: the first word comes after a short wait, then
            the next words follow one by one, the way a real assistant types. Streaming lets
            you read the answer while it is still being written. Each word is saved, then
            sent to you in order, and if your connection drops, the page picks up where it
            left off, with nothing missing and nothing shown twice. Behind the page, a few
            pretend GPU slots are shared by everyone. When they are all busy, new prompts
            wait in a short queue, and when the queue is full, the app says so at once
            instead of making you wait forever. Each user also has a budget of tokens, so
            one heavy user cannot crowd out the others. Long chats are kept cheap: older
            turns are folded into a short summary, and only the newest messages are sent
            again word for word. You can press stop at any time. The pretend model stops
            too, frees its slot for the next person, and keeps the words you already saw.
            The answer you are reading is picked from your prompt, so the same prompt
            always gets the same answer, of the same length. That makes every run easy to
            check: what you saw must match, word for word, what the database kept. The
            point of this lab is not what the model says, but how every word gets to the
            right person, in order, even when connections drop and the GPUs are full.
            """.strip().split("\\s+");

    /** Where each sentence of {@link #TEXT} starts: an answer starts at one of these. */
    private static final int[] SENTENCES = IntStream.range(0, TEXT.length)
            .filter(i -> i == 0 || TEXT[i - 1].endsWith(".")).toArray();

    private final Semaphore slots;
    private final int totalSlots;
    private final long firstTokenMs;
    private final long perTokenMs;
    private final int inputTokensPerMs;
    private final int contextWindow;
    private final boolean text;

    @Autowired
    public FakeModel(@Value("${lab.inference.slots}") int slots,
                     @Value("${lab.inference.first-token-ms}") long firstTokenMs,
                     @Value("${lab.inference.per-token-ms}") long perTokenMs,
                     @Value("${lab.inference.input-tokens-per-ms}") int inputTokensPerMs,
                     @Value("${lab.inference.context-window}") int contextWindow,
                     @Value("${lab.inference.words}") String words) {
        if (!words.equals("numbered") && !words.equals("text")) {
            throw new IllegalArgumentException("lab.inference.words must be numbered or text, not " + words);
        }
        this.text = words.equals("text");
        this.slots = new Semaphore(slots, true); // fair: callers get a slot in arrival order
        this.totalSlots = slots;
        this.firstTokenMs = firstTokenMs;
        this.perTokenMs = perTokenMs;
        this.inputTokensPerMs = inputTokensPerMs;
        this.contextWindow = contextWindow;
    }

    /** Numbered words (w001 w002 ...), as in the steps. */
    public FakeModel(int slots, long firstTokenMs, long perTokenMs, int inputTokensPerMs, int contextWindow) {
        this(slots, firstTokenMs, perTokenMs, inputTokensPerMs, contextWindow, "numbered");
    }

    @Override
    public void generate(String prompt, int maxTokens, TokenSink sink) {
        int input = InferenceService.countTokens(prompt);
        if (input > contextWindow) {
            throw new IllegalArgumentException(
                    "prompt has %d tokens, the context window is %d".formatted(input, contextWindow));
        }
        int length = Math.min(answerLength(prompt), maxTokens);
        int start = SENTENCES[Math.floorMod(prompt.hashCode(), SENTENCES.length)];
        slots.acquireUninterruptibly(); // option B: wait as long as it takes
        try {
            sleep(firstTokenMs + input / inputTokensPerMs);
            for (int i = 1; i <= length; i++) {
                if (i > 1) {
                    sleep(perTokenMs);
                }
                sink.onToken(text ? TEXT[(start + i - 1) % TEXT.length] : "w%03d".formatted(i));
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
