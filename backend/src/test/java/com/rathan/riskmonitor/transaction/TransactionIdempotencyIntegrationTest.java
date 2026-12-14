package com.rathan.riskmonitor.transaction;

import com.rathan.riskmonitor.common.ConflictException;
import com.rathan.riskmonitor.transaction.dto.BulkTransactionResponse;
import com.rathan.riskmonitor.transaction.dto.TransactionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises the exactly-once ingestion path against a real PostgreSQL instance, where a
 * failed statement would poison the whole transaction if duplicates were handled by catching
 * constraint violations.
 */
@SpringBootTest
@Transactional
class TransactionIdempotencyIntegrationTest {

    private static final long FIXTURE_ID = 9101L;
    private static final long TXN_ID_A = 8_800_001L;
    private static final long TXN_ID_B = 8_800_002L;

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("INSERT INTO customers (id, name, home_country, created_at) VALUES (?, 'Idem Cust', 'US', NOW()) ON CONFLICT DO NOTHING", FIXTURE_ID);
        jdbcTemplate.update("INSERT INTO accounts (id, customer_id, account_type, opened_at, status) VALUES (?, ?, 'CHECKING', NOW(), 'ACTIVE') ON CONFLICT DO NOTHING", FIXTURE_ID, FIXTURE_ID);
        jdbcTemplate.update("INSERT INTO merchants (id, name, category, country) VALUES (?, 'Idem Merch', 'RETAIL', 'US') ON CONFLICT DO NOTHING", FIXTURE_ID);
        jdbcTemplate.update("INSERT INTO devices (id, customer_id, device_hash, first_seen_at) VALUES (?, ?, 'idemhash', NOW()) ON CONFLICT DO NOTHING", FIXTURE_ID, FIXTURE_ID);
    }

    private TransactionRequest request(Long id, Instant time) {
        return new TransactionRequest(id, FIXTURE_ID, FIXTURE_ID, FIXTURE_ID,
                new BigDecimal("42.50"), "USD", "US", time, "POS");
    }

    @Test
    @DisplayName("Batch ingestion preserves caller ids and skips replays without aborting the transaction")
    void batchIngestionIsIdempotent() {
        Instant base = Instant.now().minus(1, ChronoUnit.DAYS);
        List<TransactionRequest> batch = List.of(request(TXN_ID_A, base), request(TXN_ID_B, base.plusSeconds(60)));

        BulkTransactionResponse first = transactionService.ingestBatchIdempotent(batch);
        assertThat(first.getIngestedCount()).isEqualTo(2);
        assertThat(first.getDuplicatesSkipped()).isZero();
        assertThat(transactionRepository.existsById(TXN_ID_A)).isTrue();
        assertThat(transactionRepository.existsById(TXN_ID_B)).isTrue();

        // Redelivery of the same batch (e.g. a worker crashed before marking the lease DONE)
        BulkTransactionResponse replay = transactionService.ingestBatchIdempotent(batch);
        assertThat(replay.getIngestedCount()).isZero();
        assertThat(replay.getDuplicatesSkipped()).isEqualTo(2);

        // The transaction is still usable after the duplicates were skipped
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM transactions WHERE id IN (?, ?)", Long.class, TXN_ID_A, TXN_ID_B);
        assertThat(count).isEqualTo(2L);
    }

    @Test
    @DisplayName("Single ingestion with an existing client id returns a conflict")
    void singleIngestionWithDuplicateIdConflicts() {
        transactionService.ingestTransaction(request(TXN_ID_A, Instant.now().minus(2, ChronoUnit.HOURS)));

        assertThatThrownBy(() -> transactionService.ingestTransaction(request(TXN_ID_A, Instant.now())))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining(String.valueOf(TXN_ID_A));
    }

    @Test
    @DisplayName("Ingestion without a client id uses the database sequence")
    void ingestionWithoutIdUsesSequence() {
        var response = transactionService.ingestTransaction(request(null, Instant.now().minus(1, ChronoUnit.HOURS)));
        assertThat(response.getId()).isNotNull();
        assertThat(transactionRepository.existsById(response.getId())).isTrue();
    }
}
