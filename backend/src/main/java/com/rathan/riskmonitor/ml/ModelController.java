package com.rathan.riskmonitor.ml;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/ml")
@Tag(name = "Machine Learning", description = "Online anomaly model serving")
public class ModelController {

    /** Identifies the replica answering, e.g. "1@ip-10-40-3-21", so rollouts can be verified per task. */
    private static final String REPLICA = ManagementFactory.getRuntimeMXBean().getName();

    private final ModelRegistry modelRegistry;
    private final MlProperties properties;

    public ModelController(ModelRegistry modelRegistry, MlProperties properties) {
        this.modelRegistry = modelRegistry;
        this.properties = properties;
    }

    public record ModelInfo(String replica, boolean enabled, boolean loaded, String version, String source, String revision,
                            Instant activatedAt, Integer trees, Integer maxSamples, List<String> features,
                            double decisionThreshold, double highSeverityDecision) {
    }

    @GetMapping("/model")
    @PreAuthorize("hasAnyRole('ANALYST', 'MANAGER')")
    @Operation(summary = "Model version served by this replica",
            description = "Useful to confirm every replica converged on a newly published model.")
    public ResponseEntity<ModelInfo> currentModel() {
        ModelInfo info = modelRegistry.current()
                .map(active -> new ModelInfo(REPLICA, properties.isEnabled(), true, active.model().getVersion(), active.source(),
                        active.revision(), active.activatedAt(), active.model().getTreeCount(),
                        active.model().getMaxSamples(), active.model().getFeatureNames(),
                        properties.getDecisionThreshold(), properties.getHighSeverityDecision()))
                .orElseGet(() -> new ModelInfo(REPLICA, properties.isEnabled(), false, null, null, null, null, null, null,
                        TransactionFeatureExtractor.FEATURE_NAMES, properties.getDecisionThreshold(),
                        properties.getHighSeverityDecision()));
        return ResponseEntity.ok(info);
    }
}
