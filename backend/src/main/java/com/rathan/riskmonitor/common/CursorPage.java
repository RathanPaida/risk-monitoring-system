package com.rathan.riskmonitor.common;

import java.util.List;

/**
 * One page of a keyset-paginated feed. Pass {@code nextCursor} back to continue; it is null on
 * the last page.
 */
public record CursorPage<T>(List<T> items, String nextCursor, boolean hasMore) {
}
