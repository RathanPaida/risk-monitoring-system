package com.rathan.riskmonitor.ml;

import com.rathan.riskmonitor.alert.AlertSeverity;
import com.rathan.riskmonitor.rules.Rule;
import com.rathan.riskmonitor.rules.RuleContext;
import com.rathan.riskmonitor.rules.RuleHit;
import com.rathan.riskmonitor.transaction.Transaction;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;

/**
 * Unsupervised detector that plugs into the rule engine like any deterministic rule, so it runs
 * in both the online ingestion path and bulk replay. It catches combinations of signals that no
 * single threshold rule fires on, and explains each alert with the model version, its decision
 * score and the feature values behind it.
 */
@Component
public class IsolationForestRule implements Rule {

    public static final String NAME = "IsolationForestRule";

    private final ModelRegistry modelRegistry;
    private final TransactionFeatureExtractor featureExtractor;
    private final MlProperties properties;
    private final Timer inferenceTimer;
    private final Counter anomalyCounter;

    public IsolationForestRule(ModelRegistry modelRegistry, TransactionFeatureExtractor featureExtractor,
                               MlProperties properties, MeterRegistry meterRegistry) {
        this.modelRegistry = modelRegistry;
        this.featureExtractor = featureExtractor;
        this.properties = properties;
        this.inferenceTimer = Timer.builder("riskmonitor.ml.inference")
                .description("Feature extraction plus Isolation Forest scoring per transaction")
                .register(meterRegistry);
        this.anomalyCounter = Counter.builder("riskmonitor.ml.anomalies")
                .description("Transactions flagged by the Isolation Forest")
                .register(meterRegistry);
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public Optional<RuleHit> evaluate(Transaction transaction, RuleContext context) {
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        Optional<ModelRegistry.ActiveModel> active = modelRegistry.current();
        if (active.isEmpty()) {
            return Optional.empty();
        }
        IsolationForestModel model = active.get().model();

        Timer.Sample sample = Timer.start();
        double[] features = featureExtractor.extract(transaction, context);
        double decision = model.decisionFunction(features);
        sample.stop(inferenceTimer);

        if (decision >= properties.getDecisionThreshold()) {
            return Optional.empty();
        }
        anomalyCounter.increment();

        AlertSeverity severity = decision < properties.getHighSeverityDecision() ? AlertSeverity.HIGH : AlertSeverity.MEDIUM;
        String reason = String.format(Locale.ROOT,
                "Isolation Forest anomaly (model %s, decision %.4f): amount=%.2f, amount/30d-mean=%.2f, "
                        + "txns in last 10m=%d, hours since previous=%.2f, foreign country=%s, new device=%s, hour=%d UTC",
                model.getVersion(), decision, features[0], features[1], (long) features[2], features[3],
                features[4] > 0 ? "yes" : "no", features[5] > 0 ? "yes" : "no", (int) features[6]);
        return Optional.of(new RuleHit(NAME, severity, reason));
    }
}
