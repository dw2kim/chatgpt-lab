package lab.inference;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.stereotype.Service;

/**
 * Step 8: plays a small, cheap model that summarizes old turns. Like {@link FakeModel}, it has
 * the shape of the real thing, not the brains: it keeps the first {@link #WORDS} words of each
 * user message and drops the answers. So it is short, and it loses details on purpose.
 */
@Service
public class FakeSummarizer {

    public static final int WORDS = 6;

    /**
     * @param previous the summary so far, or null
     * @param messages the messages to fold in, each "role: content", oldest first
     */
    public String summarize(String previous, List<String> messages) {
        List<String> parts = new ArrayList<>();
        if (previous != null) {
            parts.add(previous);
        }
        for (String m : messages) {
            if (!m.startsWith("user: ")) {
                continue; // answers are dropped
            }
            String[] words = m.substring("user: ".length()).strip().split("\\s+");
            String kept = String.join(" ", Arrays.copyOf(words, Math.min(WORDS, words.length)));
            parts.add(words.length > WORDS ? kept + " ..." : kept);
        }
        return String.join(" / ", parts);
    }
}
