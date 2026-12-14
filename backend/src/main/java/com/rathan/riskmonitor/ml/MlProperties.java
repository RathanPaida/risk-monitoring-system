package com.rathan.riskmonitor.ml;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "ml")
public class MlProperties {

    /** Score every transaction with the Isolation Forest and raise alerts for anomalies. */
    private boolean enabled = true;

    /** Alert when decision_function falls below this value (0 = the model's trained contamination). */
    private double decisionThreshold = 0.0;

    /** Decisions below this value are raised as HIGH severity instead of MEDIUM. */
    private double highSeverityDecision = -0.04;

    private Model model = new Model();

    public static class Model {
        /** Model bundled in the application image; used at startup and when S3 is unavailable. */
        private String classpathLocation = "ml/isolation_forest.json.gz";

        /** S3 key watched for new model versions (in the ingestion bucket). */
        private String s3Key = "models/isolation_forest.json.gz";

        /** How often each replica checks S3 for a newer model. */
        private long refreshIntervalMs = 60000;

        public String getClasspathLocation() {
            return classpathLocation;
        }

        public void setClasspathLocation(String classpathLocation) {
            this.classpathLocation = classpathLocation;
        }

        public String getS3Key() {
            return s3Key;
        }

        public void setS3Key(String s3Key) {
            this.s3Key = s3Key;
        }

        public long getRefreshIntervalMs() {
            return refreshIntervalMs;
        }

        public void setRefreshIntervalMs(long refreshIntervalMs) {
            this.refreshIntervalMs = refreshIntervalMs;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public double getDecisionThreshold() {
        return decisionThreshold;
    }

    public void setDecisionThreshold(double decisionThreshold) {
        this.decisionThreshold = decisionThreshold;
    }

    public double getHighSeverityDecision() {
        return highSeverityDecision;
    }

    public void setHighSeverityDecision(double highSeverityDecision) {
        this.highSeverityDecision = highSeverityDecision;
    }

    public Model getModel() {
        return model;
    }

    public void setModel(Model model) {
        this.model = model;
    }
}
