package com.rathan.riskmonitor.ml;

import com.rathan.riskmonitor.alert.AlertSeverity;
import com.rathan.riskmonitor.rules.RuleContext;
import com.rathan.riskmonitor.rules.RuleHit;
import com.rathan.riskmonitor.transaction.Account;
import com.rathan.riskmonitor.transaction.Customer;
import com.rathan.riskmonitor.transaction.Device;
import com.rathan.riskmonitor.transaction.Transaction;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IsolationForestRuleTest {

    private MlProperties properties;
    private ModelRegistry registry;
    private SimpleMeterRegistry meters;
    private IsolationForestRule rule;
    private Customer customer;

    @BeforeEach
    void setUp() {
        properties = new MlProperties();
        registry = new ModelRegistry(properties, null, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        registry.initialize();
        meters = new SimpleMeterRegistry();
        rule = new IsolationForestRule(registry, new TransactionFeatureExtractor(), properties, meters);

        customer = new Customer();
        customer.setId(1L);
        customer.setHomeCountry("US");
    }

    private Transaction txn(double amount, String country, String channel, Instant time) {
        Account account = new Account();
        account.setId(10L);
        account.setCustomer(customer);
        Device device = new Device();
        device.setId(20L);
        Transaction t = new Transaction();
        t.setAccount(account);
        t.setDevice(device);
        t.setAmount(BigDecimal.valueOf(amount));
        t.setCountry(country);
        t.setChannel(channel);
        t.setTxnTime(time);
        return t;
    }

    /** History for an established customer: same device, typical spend, quiet recent activity. */
    private RuleContext establishedHistory(double trailingMean, long recentCount, Instant previousTime) {
        RuleContext ctx = mock(RuleContext.class);
        when(ctx.getCustomer()).thenReturn(customer);
        when(ctx.getTrailingAverageAmount(anyLong(), any(), any())).thenReturn(trailingMean);
        when(ctx.countTransactionsInWindow(anyLong(), any(), any())).thenReturn(recentCount);
        when(ctx.getPreviousTransaction(anyLong(), any()))
                .thenReturn(Optional.of(txn(trailingMean, "US", "POS", previousTime)));
        when(ctx.countPriorAccountDeviceUsage(anyLong(), anyLong(), any())).thenReturn(12L);
        return ctx;
    }

    @Test
    @DisplayName("Ordinary purchase from an established customer is not flagged")
    void ordinaryTransactionPasses() {
        Instant now = Instant.parse("2026-09-01T14:00:00Z");
        Optional<RuleHit> hit = rule.evaluate(txn(45.0, "US", "POS", now), establishedHistory(50.0, 0, now.minusSeconds(86_400)));
        assertThat(hit).isEmpty();
        assertThat(meters.get("riskmonitor.ml.inference").timer().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Large foreign burst on a new device at night is flagged HIGH with an explanation")
    void anomalousTransactionFlagged() {
        Instant now = Instant.parse("2026-09-01T03:00:00Z");
        RuleContext ctx = establishedHistory(40.0, 9, now.minusSeconds(30));
        when(ctx.countPriorAccountDeviceUsage(anyLong(), anyLong(), any())).thenReturn(0L);

        Optional<RuleHit> hit = rule.evaluate(txn(4_800.0, "NG", "ONLINE", now), ctx);

        assertThat(hit).isPresent();
        assertThat(hit.get().getRuleName()).isEqualTo(IsolationForestRule.NAME);
        assertThat(hit.get().getSeverity()).isEqualTo(AlertSeverity.HIGH);
        assertThat(hit.get().getReason())
                .contains("iforest-")
                .contains("foreign country=yes")
                .contains("new device=yes")
                .contains("txns in last 10m=9");
        assertThat(meters.get("riskmonitor.ml.anomalies").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("A lenient threshold downgrades borderline anomalies to MEDIUM")
    void severityFollowsDecisionMargin() {
        properties.setHighSeverityDecision(-1.0);
        Instant now = Instant.parse("2026-09-01T03:00:00Z");
        RuleContext ctx = establishedHistory(40.0, 9, now.minusSeconds(30));
        when(ctx.countPriorAccountDeviceUsage(anyLong(), anyLong(), any())).thenReturn(0L);

        Optional<RuleHit> hit = rule.evaluate(txn(4_800.0, "NG", "ONLINE", now), ctx);
        assertThat(hit).map(RuleHit::getSeverity).contains(AlertSeverity.MEDIUM);
    }

    @Test
    @DisplayName("Does nothing when ML is disabled or no model is loaded")
    void inactiveWithoutModel() {
        Instant now = Instant.parse("2026-09-01T03:00:00Z");
        RuleContext ctx = establishedHistory(40.0, 9, now.minusSeconds(30));
        Transaction suspicious = txn(4_800.0, "NG", "ONLINE", now);

        properties.setEnabled(false);
        assertThat(rule.evaluate(suspicious, ctx)).isEmpty();

        properties.setEnabled(true);
        ModelRegistry empty = new ModelRegistry(properties, null, new ClasspathModelSource("ml/missing.json.gz"));
        empty.initialize();
        IsolationForestRule noModel = new IsolationForestRule(empty, new TransactionFeatureExtractor(), properties, new SimpleMeterRegistry());
        assertThat(noModel.evaluate(suspicious, ctx)).isEmpty();
        assertThat(noModel.getName()).isEqualTo("IsolationForestRule");
    }
}
