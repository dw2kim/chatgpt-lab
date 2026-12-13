package lab.chat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import lab.chat.ChatStore.Summary;
import lab.inference.FakeSummarizer;
import lab.inference.InferenceService;

/**
 * Step 8: what the model reads for each turn (docs/design/05-deep-dives.md section 5). Picked
 * with {@code lab.chat.context}:
 * <ul>
 * <li>{@code replay}: every message, every turn (steps 2-7). Costs more each turn; fails once
 *     the chat is longer than the model's context window.
 * <li>{@code truncate}: only the newest {@code truncate-keep} messages. A fixed cost, but the
 *     model forgets everything older.
 * <li>{@code summary} (default): "summary: ..." for older messages, then the newer ones word for
 *     word. Older messages are folded into the summary in batches (when {@code summary-fold-at}
 *     are open, all but the newest {@code summary-keep}), so between folds the prompt only
 *     grows at the end, and its start stays the same: a prefix cache can reuse it.
 * </ul>
 */
@Component
class ContextBuilder {

    private final ChatStore chats;
    private final FakeSummarizer summarizer;
    private final StringRedisTemplate redis;
    private final String mode;
    private final int truncateKeep;
    private final int foldAt;
    private final int summaryKeep;

    ContextBuilder(ChatStore chats, FakeSummarizer summarizer, StringRedisTemplate redis,
                   @Value("${lab.chat.context}") String mode,
                   @Value("${lab.chat.truncate-keep}") int truncateKeep,
                   @Value("${lab.chat.summary-fold-at}") int foldAt,
                   @Value("${lab.chat.summary-keep}") int summaryKeep) {
        this.chats = chats;
        this.summarizer = summarizer;
        this.redis = redis;
        this.mode = mode;
        this.truncateKeep = truncateKeep;
        this.foldAt = foldAt;
        this.summaryKeep = summaryKeep;
        if (!List.of("replay", "truncate", "summary").contains(mode)) {
            throw new IllegalStateException("lab.chat.context=" + mode);
        }
    }

    /** The prompt for the run that answers message {@code messageId} (its last line). */
    String promptFor(long chatId, long messageId) {
        return build(chatId, messageId, null);
    }

    /** Before the prompt is saved: what the model would read if it were sent now. */
    String promptWith(long chatId, String newPrompt) {
        return build(chatId, Long.MAX_VALUE, "user: " + newPrompt);
    }

    private String build(long chatId, long uptoId, String extra) {
        List<String> lines = new ArrayList<>();
        List<Message> messages = switch (mode) {
            case "truncate" -> chats.lastMessages(chatId, uptoId, truncateKeep - (extra == null ? 0 : 1));
            case "summary" -> {
                // The newest summary that ends before this run's prompt. A later fold (another
                // run of this chat ended first) may already hold this prompt: then that summary
                // is not for us, or our own question would be cut to 6 words.
                Summary s = chats.latestSummary(chatId, uptoId).orElse(null);
                if (s != null) {
                    lines.add("summary: " + s.content());
                }
                yield chats.messagesBetween(chatId, s == null ? 0 : s.throughMessageId(), uptoId);
            }
            default -> chats.messagesBetween(chatId, 0, uptoId); // replay
        };
        messages.forEach(m -> lines.add(m.role() + ": " + m.content()));
        if (extra != null) {
            lines.add(extra);
        }
        return String.join("\n", lines);
    }

    /**
     * After a run: if enough messages are open (not yet in the summary), fold all but the newest
     * few into it. One summarizer call per fold, not per turn, so the prompt's start changes
     * rarely.
     */
    void foldIfLong(long chatId) {
        if (!mode.equals("summary")) {
            return;
        }
        Summary s = chats.latestSummary(chatId, Long.MAX_VALUE).orElse(null);
        List<Message> open = chats.messagesBetween(chatId, s == null ? 0 : s.throughMessageId(), Long.MAX_VALUE);
        if (open.size() < foldAt) {
            return;
        }
        List<Message> fold = open.subList(0, open.size() - summaryKeep);
        String previous = s == null ? null : s.content();
        List<String> lines = fold.stream().map(m -> m.role() + ": " + m.content()).toList();
        String summary = summarizer.summarize(previous, lines);
        // Its cost: everything it read, the "user:" / "assistant:" labels included.
        int read = (previous == null ? 0 : InferenceService.countTokens(previous))
                + lines.stream().mapToInt(InferenceService::countTokens).sum();
        chats.addSummary(chatId, fold.getLast().id(), summary, read);
    }

    /**
     * The prefix-cache principle, without a real inference server: how many tokens at the start
     * of this prompt, in whole messages, are the same as in the last prompt sent for this chat?
     * A server that kept the model's state for that prefix would not have to read them again.
     * (Whole messages, because the fake answers all start "w001 w002": word by word, two
     * different answers would look alike.) Like that cache, the last prompt is short-lived
     * (Redis, 10 minutes).
     */
    int cachedTokens(long chatId, String prompt) {
        String key = "context:last:" + chatId;
        String last = redis.opsForValue().get(key);
        redis.opsForValue().set(key, prompt, Duration.ofMinutes(10));
        if (last == null) {
            return 0;
        }
        String[] a = last.split("\n");
        String[] b = prompt.split("\n");
        int same = 0;
        for (int i = 0; i < a.length && i < b.length && a[i].equals(b[i]); i++) {
            same += InferenceService.countTokens(b[i]);
        }
        return same;
    }
}
