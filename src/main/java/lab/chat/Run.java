package lab.chat;

import java.time.OffsetDateTime;

/** One attempt to produce an answer. status: queued, streaming, done, cancelled, failed. */
public record Run(long id, long chatId, long messageId, String status, String model,
                  int inputTokens, Integer outputTokens, OffsetDateTime createdAt) {
}
