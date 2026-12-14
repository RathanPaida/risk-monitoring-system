package com.rathan.riskmonitor.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rathan.riskmonitor.rules.FastReplayContext;
import com.rathan.riskmonitor.rules.RuleContext;
import com.rathan.riskmonitor.transaction.Account;
import com.rathan.riskmonitor.transaction.Customer;
import com.rathan.riskmonitor.transaction.Device;
import com.rathan.riskmonitor.transaction.Transaction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TransactionFeatureExtractorTest {

    private final TransactionFeatureExtractor extractor = new TransactionFeatureExtractor();

    private static Transaction txn(long accountId, Customer customer, long deviceId, double amount,
                                   String country, String channel, Instant time) {
        Account account = new Account();
        account.setId(accountId);
        account.setCustomer(customer);
        Device device = new Device();
        device.setId(deviceId);
        Transaction t = new Transaction();
        t.setAccount(account);
        t.setDevice(device);
        t.setAmount(BigDecimal.valueOf(amount));
        t.setCountry(country);
        t.setChannel(channel);
        t.setTxnTime(time);
        return t;
    }

    @Test
    @DisplayName("Matches the Python training features on real account histories (no training/serving skew)")
    void matchesTrainingPipelineFeatures() throws IOException {
        JsonNode fixture;
        try (InputStream in = new ClassPathResource("ml/feature_parity.json").getInputStream()) {
            fixture = new ObjectMapper().readTree(in);
        }
        List<String> names = new ArrayList<>();
        fixture.get("feature_names").forEach(n -> names.add(n.asText()));
        assertThat(names).isEqualTo(TransactionFeatureExtractor.FEATURE_NAMES);

        Map<Long, Customer> customers = new LinkedHashMap<>();
        for (JsonNode row : fixture.get("transactions")) {
            customers.computeIfAbsent(row.get("customer_id").asLong(), id -> {
                Customer c = new Customer();
                c.setId(id);
                c.setHomeCountry(row.get("home_country").asText());
                return c;
            });
        }
        FastReplayContext context = new FastReplayContext(new ArrayList<>(customers.values()));

        int checked = 0;
        for (JsonNode row : fixture.get("transactions")) {
            Transaction t = txn(row.get("account_id").asLong(), customers.get(row.get("customer_id").asLong()),
                    row.get("device_id").asLong(), row.get("amount").asDouble(), row.get("country").asText(),
                    row.get("channel").asText(), Instant.parse(row.get("txn_time").asText()));
            t.setId(row.get("id").asLong());

            context.prepareForTransaction(t);
            double[] actual = extractor.extract(t, context);
            context.updateAfterTransaction(t);

            JsonNode expected = row.get("expected_features");
            for (int f = 0; f < actual.length; f++) {
                assertThat(actual[f])
                        .as("txn %d feature %s", t.getId(), names.get(f))
                        .isCloseTo(expected.get(f).asDouble(), within(1e-9));
            }
            checked++;
        }
        assertThat(checked).isGreaterThan(400);
    }

    @Test
    @DisplayName("Uses training defaults for an account with no history")
    void firstTransactionDefaults() {
        Customer customer = new Customer();
        customer.setId(1L);
        customer.setHomeCountry("US");
        RuleContext context = mock(RuleContext.class);
        when(context.getCustomer()).thenReturn(customer);
        when(context.getTrailingAverageAmount(anyLong(), any(), any())).thenReturn(null);
        when(context.getPreviousTransaction(anyLong(), any())).thenReturn(Optional.empty());

        double[] f = extractor.extract(txn(5L, customer, 9L, 250.0, "GB", "ATM",
                Instant.parse("2026-09-01T23:15:00Z")), context);

        assertThat(f).containsExactly(250.0, 1.0, 0.0, 720.0, 1.0, 1.0, 23.0, 0.0, 0.0, 1.0);
    }

    @Test
    @DisplayName("Derives ratios, velocity and recency from account history")
    void historyDerivedFeatures() {
        Customer customer = new Customer();
        customer.setId(1L);
        customer.setHomeCountry("US");
        Instant now = Instant.parse("2026-09-01T10:00:00Z");
        RuleContext context = mock(RuleContext.class);
        when(context.getCustomer()).thenReturn(customer);
        when(context.getTrailingAverageAmount(eq(5L), any(), any())).thenReturn(40.0);
        when(context.countTransactionsInWindow(eq(5L), any(), any())).thenReturn(3L);
        when(context.getPreviousTransaction(eq(5L), any()))
                .thenReturn(Optional.of(txn(5L, customer, 9L, 10.0, "US", "POS", now.minusSeconds(5400))));
        when(context.countPriorAccountDeviceUsage(5L, 9L, now)).thenReturn(4L);

        double[] f = extractor.extract(txn(5L, customer, 9L, 400.0, "US", "ONLINE", now), context);

        assertThat(f).containsExactly(400.0, 10.0, 3.0, 1.5, 0.0, 0.0, 10.0, 1.0, 0.0, 0.0);
    }
}
