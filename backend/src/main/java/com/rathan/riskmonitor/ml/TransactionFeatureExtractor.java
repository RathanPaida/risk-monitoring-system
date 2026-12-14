package com.rathan.riskmonitor.ml;

import com.rathan.riskmonitor.rules.RuleContext;
import com.rathan.riskmonitor.transaction.Customer;
import com.rathan.riskmonitor.transaction.Transaction;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * Builds the model's feature vector for one transaction. This is the online twin of
 * {@code ml/features.py}: names, order and semantics must match the training pipeline exactly,
 * which the model registry enforces by comparing feature names before activating a model.
 *
 * <p>History is read through {@link RuleContext}, so the same code serves both online scoring
 * (indexed PostgreSQL lookups) and bulk replay (in-memory sliding windows). The context must
 * describe history <em>before</em> the transaction, matching how training features were built.
 */
@Component
public class TransactionFeatureExtractor {

    public static final List<String> FEATURE_NAMES = List.of(
            "amount",
            "amount_to_30d_mean",
            "txns_last_10m",
            "hours_since_prev_txn",
            "country_differs_from_home",
            "is_new_device",
            "hour_of_day",
            "channel_ONLINE",
            "channel_POS",
            "channel_ATM"
    );

    static final Duration VELOCITY_WINDOW = Duration.ofMinutes(10);
    static final Duration MEAN_WINDOW = Duration.ofDays(30);
    static final double NO_PREVIOUS_TXN_HOURS = 720.0;

    public double[] extract(Transaction txn, RuleContext context) {
        Long accountId = txn.getAccount().getId();
        Instant time = txn.getTxnTime();
        double amount = txn.getAmount().doubleValue();

        Double trailingMean = context.getTrailingAverageAmount(accountId, time.minus(MEAN_WINDOW), time);
        double amountToMean = trailingMean != null && trailingMean > 0 ? amount / trailingMean : 1.0;

        long recentCount = context.countTransactionsInWindow(accountId, time.minus(VELOCITY_WINDOW), time);

        Optional<Transaction> previous = context.getPreviousTransaction(accountId, time);
        double hoursSincePrevious = previous
                .map(prev -> Math.max(0.0, Duration.between(prev.getTxnTime(), time).toNanos() / 3_600_000_000_000.0))
                .orElse(NO_PREVIOUS_TXN_HOURS);

        Customer customer = context.getCustomer();
        String homeCountry = customer != null ? customer.getHomeCountry() : null;
        double foreign = homeCountry == null || !homeCountry.equals(txn.getCountry()) ? 1.0 : 0.0;

        Long deviceId = txn.getDevice() != null ? txn.getDevice().getId() : null;
        double newDevice = deviceId == null || context.countPriorAccountDeviceUsage(accountId, deviceId, time) == 0 ? 1.0 : 0.0;

        String channel = txn.getChannel();
        return new double[]{
                amount,
                amountToMean,
                recentCount,
                hoursSincePrevious,
                foreign,
                newDevice,
                time.atZone(ZoneOffset.UTC).getHour(),
                "ONLINE".equals(channel) ? 1.0 : 0.0,
                "POS".equals(channel) ? 1.0 : 0.0,
                "ATM".equals(channel) ? 1.0 : 0.0
        };
    }
}
