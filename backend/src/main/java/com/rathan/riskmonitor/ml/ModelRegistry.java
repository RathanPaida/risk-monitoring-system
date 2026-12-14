package com.rathan.riskmonitor.ml;

import com.rathan.riskmonitor.aws.config.AwsProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.InputStream;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the model currently used for scoring and hot-swaps it when a new version is published.
 *
 * <p>Every replica polls the S3 model key (one HEAD request) and, when the ETag changes, downloads,
 * validates and atomically activates the new model. In-flight requests keep the instance they
 * already read, so a rollout needs no locks and no restart. A model that fails validation is
 * rejected and the previous one keeps serving; rolling back is re-publishing the old file.
 * If S3 is unreachable at startup the model bundled in the image is used instead.
 */
@Component
public class ModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ModelRegistry.class);

    private final MlProperties properties;
    private final ModelSource remoteSource;
    private final ModelSource bundledSource;
    private final AtomicReference<ActiveModel> active = new AtomicReference<>();

    public record ActiveModel(IsolationForestModel model, String source, String revision, Instant activatedAt) {
    }

    @Autowired
    public ModelRegistry(MlProperties properties, AwsProperties awsProperties, S3Client s3Client) {
        this(properties,
                awsProperties.getS3().isEnabled() && !properties.getModel().getS3Key().isBlank()
                        ? new S3ModelSource(s3Client, awsProperties.getS3().getBucketName(), properties.getModel().getS3Key())
                        : null,
                new ClasspathModelSource(properties.getModel().getClasspathLocation()));
    }

    ModelRegistry(MlProperties properties, ModelSource remoteSource, ModelSource bundledSource) {
        this.properties = properties;
        this.remoteSource = remoteSource;
        this.bundledSource = bundledSource;
    }

    @PostConstruct
    public void initialize() {
        if (!properties.isEnabled()) {
            log.info("ML scoring disabled by configuration");
            return;
        }
        refresh();
        if (active.get() == null) {
            log.error("No valid anomaly model could be loaded; ML scoring is inactive until one is published");
        }
    }

    /** Polls for a new model version; safe to call concurrently with scoring. */
    @Scheduled(initialDelayString = "${ml.model.refresh-interval-ms:60000}",
            fixedDelayString = "${ml.model.refresh-interval-ms:60000}")
    public void refresh() {
        if (!properties.isEnabled()) {
            return;
        }
        if (remoteSource != null && tryActivate(remoteSource)) {
            return;
        }
        if (active.get() == null) {
            tryActivate(bundledSource);
        }
    }

    /** @return true if the source holds a model that is now (or already was) active. */
    private boolean tryActivate(ModelSource source) {
        try {
            Optional<String> revision = source.currentRevision();
            if (revision.isEmpty()) {
                log.debug("No model published at {}", source.describe());
                return false;
            }
            ActiveModel current = active.get();
            if (current != null && current.source().equals(source.describe()) && current.revision().equals(revision.get())) {
                return true;
            }

            IsolationForestModel model;
            try (InputStream in = source.open()) {
                model = IsolationForestModel.load(in);
            }
            validate(model);

            active.set(new ActiveModel(model, source.describe(), revision.get(), Instant.now()));
            log.info("Activated anomaly model {} from {} (revision {}, previous {})",
                    model.getVersion(), source.describe(), revision.get(),
                    current != null ? current.model().getVersion() : "none");
            return true;
        } catch (Exception e) {
            log.warn("Could not load anomaly model from {}; keeping {}: {}", source.describe(),
                    active.get() != null ? active.get().model().getVersion() : "no model", e.getMessage());
            return false;
        }
    }

    private void validate(IsolationForestModel model) {
        if (!model.getFeatureNames().equals(TransactionFeatureExtractor.FEATURE_NAMES)) {
            throw new IsolationForestModel.InvalidModelException("Feature mismatch: model expects " + model.getFeatureNames()
                    + " but the service computes " + TransactionFeatureExtractor.FEATURE_NAMES);
        }
        double[] canary = {50.0, 1.0, 0, 24.0, 0, 0, 12, 0, 1, 0};
        double score = model.scoreSamples(canary);
        if (!Double.isFinite(score) || score > 0.0 || score < -1.0) {
            throw new IsolationForestModel.InvalidModelException("Canary score out of range: " + score);
        }
    }

    public Optional<ActiveModel> current() {
        return Optional.ofNullable(active.get());
    }
}
