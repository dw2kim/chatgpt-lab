package lab.chat;

import java.time.OffsetDateTime;

public record Chat(long id, String title, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
}
