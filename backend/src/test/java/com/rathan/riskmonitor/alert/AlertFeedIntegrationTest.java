package com.rathan.riskmonitor.alert;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Walks the keyset feed page by page against PostgreSQL. Fixture alerts are dated 2099 so they
 * are always the newest rows, and several share a timestamp to exercise the id tie-breaker.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AlertFeedIntegrationTest {

    private static final long FIXTURE = 9201L;
    private static final Instant BASE = Instant.parse("2099-01-01T00:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private record Row(long id, Instant createdAt, String status, String severity, boolean assignedToManager) {
    }

    private final List<Row> fixtures = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("INSERT INTO customers (id, name, home_country, created_at) VALUES (?, 'Feed Cust', 'US', NOW()) ON CONFLICT DO NOTHING", FIXTURE);
        jdbcTemplate.update("INSERT INTO accounts (id, customer_id, account_type, opened_at, status) VALUES (?, ?, 'CHECKING', NOW(), 'ACTIVE') ON CONFLICT DO NOTHING", FIXTURE, FIXTURE);
        jdbcTemplate.update("INSERT INTO merchants (id, name, category, country) VALUES (?, 'Feed Merch', 'RETAIL', 'US') ON CONFLICT DO NOTHING", FIXTURE);
        jdbcTemplate.update("INSERT INTO devices (id, customer_id, device_hash, first_seen_at) VALUES (?, ?, 'feedhash', NOW()) ON CONFLICT DO NOTHING", FIXTURE, FIXTURE);
        jdbcTemplate.update("INSERT INTO transactions (id, account_id, merchant_id, device_id, amount, currency, country, txn_time, channel, created_at) " +
                "VALUES (?, ?, ?, ?, 10.00, 'USD', 'US', NOW(), 'POS', NOW()) ON CONFLICT DO NOTHING", FIXTURE, FIXTURE, FIXTURE, FIXTURE);
        Long managerId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE username = 'manager1'", Long.class);

        for (int i = 0; i < 23; i++) {
            // Groups of three alerts share a timestamp
            Instant createdAt = BASE.plusSeconds(i / 3);
            boolean assigned = i % 4 == 0;
            String status = assigned ? "IN_REVIEW" : "OPEN";
            String severity = i % 2 == 0 ? "HIGH" : "MEDIUM";
            Long id = jdbcTemplate.queryForObject(
                    "INSERT INTO alerts (txn_id, rule_name, severity, status, assigned_to, reason, created_at, updated_at) " +
                            "VALUES (?, 'FeedRule', ?, ?, ?, 'fixture', ?, ?) RETURNING id",
                    Long.class, FIXTURE, severity, status, assigned ? managerId : null,
                    Timestamp.from(createdAt), Timestamp.from(createdAt));
            fixtures.add(new Row(id, createdAt, status, severity, assigned));
        }
    }

    private static final Comparator<Row> FEED_ORDER =
            Comparator.comparing(Row::createdAt).thenComparingLong(Row::id).reversed();

    /** Follows nextCursor until every 2099 fixture has been seen; returns ids in feed order. */
    private List<Long> walkFeed(String user, String password, String query, int limit) throws Exception {
        List<Long> seen = new ArrayList<>();
        String cursor = null;
        for (int pages = 0; pages < 50; pages++) {
            MockHttpServletRequestBuilder request = get("/api/alerts/feed?limit=" + limit + query)
                    .with(httpBasic(user, password));
            if (cursor != null) {
                request = request.param("cursor", cursor);
            }
            JsonNode body = objectMapper.readTree(mockMvc.perform(request)
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());

            JsonNode items = body.get("items");
            assertThat(items.size()).isLessThanOrEqualTo(limit);
            for (JsonNode item : items) {
                if (Instant.parse(item.get("createdAt").asText()).isBefore(BASE)) {
                    return seen;
                }
                seen.add(item.get("id").asLong());
            }
            if (!body.get("hasMore").asBoolean()) {
                assertThat(body.get("nextCursor").isNull()).isTrue();
                return seen;
            }
            cursor = body.get("nextCursor").asText();
        }
        throw new AssertionError("feed did not terminate");
    }

    @Test
    @DisplayName("Managers page through every alert exactly once in (createdAt, id) order")
    void managerFeedIsCompleteAndOrdered() throws Exception {
        List<Long> expected = fixtures.stream().sorted(FEED_ORDER).map(Row::id).toList();

        List<Long> seen = walkFeed("manager1", "Manager123!", "", 5);

        assertThat(seen).containsExactlyElementsOf(expected);
        assertThat(new HashSet<>(seen)).hasSize(seen.size());
    }

    @Test
    @DisplayName("Analysts only see open unassigned alerts, and filters apply across pages")
    void analystFeedHonoursVisibilityAndFilters() throws Exception {
        List<Long> expected = fixtures.stream()
                .filter(r -> !r.assignedToManager() && r.severity().equals("MEDIUM"))
                .sorted(FEED_ORDER).map(Row::id).toList();

        List<Long> seen = walkFeed("analyst1", "Analyst123!", "&severity=MEDIUM", 3);

        assertThat(seen).containsExactlyElementsOf(expected);
        Set<Long> hidden = new HashSet<>();
        fixtures.stream().filter(Row::assignedToManager).forEach(r -> hidden.add(r.id()));
        assertThat(seen).doesNotContainAnyElementsOf(hidden);
    }

    @Test
    @DisplayName("Rejects out-of-range limits and tampered cursors")
    void validatesParameters() throws Exception {
        mockMvc.perform(get("/api/alerts/feed?limit=0").with(httpBasic("manager1", "Manager123!")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/alerts/feed?limit=500").with(httpBasic("manager1", "Manager123!")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/alerts/feed?cursor=not-a-cursor").with(httpBasic("manager1", "Manager123!")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/alerts?size=100000").with(httpBasic("manager1", "Manager123!")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Feed requires authentication")
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/alerts/feed")).andExpect(status().isUnauthorized());
    }
}
