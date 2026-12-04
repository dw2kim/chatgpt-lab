package lab.chat;

import java.time.OffsetDateTime;

/** One turn. role is "user" or "assistant". */
public record Message(long id, long chatId, String role, String content, int tokenCount,
                      OffsetDateTime createdAt) {
}
