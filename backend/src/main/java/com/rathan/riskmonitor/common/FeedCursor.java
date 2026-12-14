package com.rathan.riskmonitor.common;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * Position in a feed ordered by (createdAt DESC, id DESC), serialised as an opaque URL-safe
 * token so clients cannot depend on its structure. The id breaks ties between rows created
 * in the same microsecond, which keeps pagination free of skipped or repeated rows.
 */
public record FeedCursor(Instant createdAt, long id) {

    /** Sorts after every real row, so it serves as the cursor for the first page. */
    public static final FeedCursor START = new FeedCursor(Instant.parse("9999-12-31T23:59:59Z"), Long.MAX_VALUE);

    public String encode() {
        String raw = createdAt.getEpochSecond() + "." + createdAt.getNano() + ":" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static FeedCursor decode(String token) {
        if (token == null || token.isBlank()) {
            return START;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            int colon = raw.indexOf(':');
            int dot = raw.indexOf('.');
            if (colon < 0 || dot < 0 || dot > colon) {
                throw new IllegalArgumentException("malformed");
            }
            long seconds = Long.parseLong(raw.substring(0, dot));
            int nanos = Integer.parseInt(raw.substring(dot + 1, colon));
            long id = Long.parseLong(raw.substring(colon + 1));
            return new FeedCursor(Instant.ofEpochSecond(seconds, nanos), id);
        } catch (RuntimeException e) {
            throw new BadRequestException("Invalid cursor");
        }
    }
}
