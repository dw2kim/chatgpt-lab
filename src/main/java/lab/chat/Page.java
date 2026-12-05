package lab.chat;

import java.util.List;

/** One page of a list. nextCursor is null on the last page. */
public record Page<T>(List<T> items, String nextCursor) {
}
