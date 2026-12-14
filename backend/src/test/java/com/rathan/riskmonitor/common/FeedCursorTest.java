package com.rathan.riskmonitor.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeedCursorTest {

    @Test
    @DisplayName("Round-trips timestamps with sub-second precision and ids")
    void roundTrip() {
        FeedCursor cursor = new FeedCursor(Instant.parse("2026-11-03T10:15:30.123456Z"), 4_219L);
        String token = cursor.encode();

        assertThat(token).doesNotContain("=", "+", "/");
        assertThat(FeedCursor.decode(token)).isEqualTo(cursor);
    }

    @Test
    @DisplayName("A missing cursor starts at the newest row")
    void blankMeansStart() {
        assertThat(FeedCursor.decode(null)).isEqualTo(FeedCursor.START);
        assertThat(FeedCursor.decode(" ")).isEqualTo(FeedCursor.START);
        assertThat(FeedCursor.START.createdAt()).isAfter(Instant.parse("9000-01-01T00:00:00Z"));
    }

    @Test
    @DisplayName("Rejects tampered or malformed cursors as a client error")
    void rejectsGarbage() {
        String noSeparator = Base64.getUrlEncoder().encodeToString("12345".getBytes(StandardCharsets.UTF_8));
        String badNumber = Base64.getUrlEncoder().encodeToString("12.x:7".getBytes(StandardCharsets.UTF_8));

        for (String token : new String[]{"%%%", noSeparator, badNumber}) {
            assertThatThrownBy(() -> FeedCursor.decode(token))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessage("Invalid cursor");
        }
    }
}
