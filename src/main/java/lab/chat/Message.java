package lab.chat;

import java.time.OffsetDateTime;

/** One turn. role is "user" or "assistant". runId is set on assistant messages (step 4). */
public record Message(long id, long chatId, String role, String content, int tokenCount,
                      Long runId, OffsetDateTime createdAt) {
}
