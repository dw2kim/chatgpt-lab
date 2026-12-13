package lab.inference;

/**
 * The model, as the Chat Service sees it: a black box that takes a prompt and streams tokens
 * back. In this lab it is played by {@link FakeModel} (see ADR-0003).
 */
public interface InferenceService {

    /** Blocks until the answer is complete. Calls {@code sink.onToken} once per token, in order. */
    void generate(String prompt, int maxTokens, TokenSink sink);

    /** Step 8: the most input tokens the model can read at once. A longer prompt fails. */
    int contextWindow();

    @FunctionalInterface
    interface TokenSink {
        void onToken(String token);
    }

    /** 1 word = 1 token. Real tokenizers differ; the lab only needs a consistent count. */
    static int countTokens(String text) {
        String trimmed = text.strip();
        return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
    }
}
