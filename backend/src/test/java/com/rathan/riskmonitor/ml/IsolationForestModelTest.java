package com.rathan.riskmonitor.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class IsolationForestModelTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static IsolationForestModel model;
    private static JsonNode parity;

    @BeforeAll
    static void loadModel() throws IOException {
        try (InputStream in = new ClassPathResource("ml/isolation_forest.json.gz").getInputStream()) {
            model = IsolationForestModel.load(in);
        }
        try (InputStream in = new ClassPathResource("ml/parity_samples.json").getInputStream()) {
            parity = MAPPER.readTree(in);
        }
    }

    private static ObjectNode bundledDocument() throws IOException {
        try (InputStream in = new GZIPInputStream(new ClassPathResource("ml/isolation_forest.json.gz").getInputStream())) {
            return (ObjectNode) MAPPER.readTree(in);
        }
    }

    private static double[] toArray(JsonNode node) {
        double[] out = new double[node.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = node.get(i).asDouble();
        }
        return out;
    }

    @Test
    @DisplayName("Scores match scikit-learn exactly on vectors from the real dataset")
    void matchesScikitLearnScores() {
        assertThat(parity.get("model_version").asText()).isEqualTo(model.getVersion());
        assertThat(parity.get("samples").size()).isGreaterThan(200);

        int anomalies = 0;
        for (JsonNode sample : parity.get("samples")) {
            double[] features = toArray(sample.get("features"));
            assertThat(model.scoreSamples(features)).isCloseTo(sample.get("score_samples").asDouble(), within(1e-12));
            assertThat(model.decisionFunction(features)).isCloseTo(sample.get("decision_function").asDouble(), within(1e-12));
            boolean expectedAnomaly = sample.get("predict").asInt() == -1;
            assertThat(model.isAnomaly(features)).isEqualTo(expectedAnomaly);
            anomalies += expectedAnomaly ? 1 : 0;
        }
        // The fixture deliberately includes both classes
        assertThat(anomalies).isPositive().isLessThan(parity.get("samples").size());
    }

    @Test
    @DisplayName("Exposes metadata of the bundled model")
    void exposesMetadata() {
        assertThat(model.getTreeCount()).isEqualTo(100);
        assertThat(model.getMaxSamples()).isEqualTo(256);
        assertThat(model.getFeatureNames()).isEqualTo(TransactionFeatureExtractor.FEATURE_NAMES);
        assertThat(model.getOffset()).isNegative();
        assertThat(model.getVersion()).startsWith("iforest-");
    }

    @Test
    @DisplayName("Average path length follows the Isolation Forest normaliser")
    void averagePathLength() {
        assertThat(IsolationForestModel.averagePathLength(1)).isZero();
        assertThat(IsolationForestModel.averagePathLength(2)).isEqualTo(1.0);
        // c(256) = 2(H(255)) - 2*255/256 with H(i) ~ ln(i) + gamma
        assertThat(IsolationForestModel.averagePathLength(256)).isCloseTo(10.2448, within(1e-4));
    }

    @Test
    @DisplayName("Loads both gzip-compressed and plain JSON documents")
    void loadsPlainJson() throws IOException {
        byte[] plain = MAPPER.writeValueAsBytes(bundledDocument());
        IsolationForestModel fromPlain = IsolationForestModel.load(new ByteArrayInputStream(plain));
        double[] features = toArray(parity.get("samples").get(0).get("features"));
        assertThat(fromPlain.scoreSamples(features)).isEqualTo(model.scoreSamples(features));
    }

    @Test
    @DisplayName("Rejects a feature vector of the wrong width")
    void rejectsWrongWidth() {
        assertThatThrownBy(() -> model.scoreSamples(new double[3]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Rejects documents with an unknown format")
    void rejectsUnknownFormat() throws IOException {
        ObjectNode doc = bundledDocument();
        doc.put("format", "isolation-forest/v0");
        assertThatThrownBy(() -> IsolationForestModel.fromJson(doc))
                .isInstanceOf(IsolationForestModel.InvalidModelException.class)
                .hasMessageContaining("Unsupported model format");
    }

    @Test
    @DisplayName("Rejects a tree count that disagrees with n_estimators")
    void rejectsTreeCountMismatch() throws IOException {
        ObjectNode doc = bundledDocument();
        doc.put("n_estimators", 99);
        assertThatThrownBy(() -> IsolationForestModel.fromJson(doc))
                .isInstanceOf(IsolationForestModel.InvalidModelException.class);
    }

    @Test
    @DisplayName("Rejects cyclic or out-of-order child pointers so scoring always terminates")
    void rejectsOutOfOrderChildren() throws IOException {
        ObjectNode doc = bundledDocument();
        ArrayNode left = (ArrayNode) doc.get("trees").get(0).get("left");
        left.set(0, MAPPER.getNodeFactory().numberNode(0));
        assertThatThrownBy(() -> IsolationForestModel.fromJson(doc))
                .isInstanceOf(IsolationForestModel.InvalidModelException.class)
                .hasMessageContaining("out-of-order");
    }

    @Test
    @DisplayName("Rejects splits on features the model does not declare")
    void rejectsUnknownFeatureIndex() throws IOException {
        ObjectNode doc = bundledDocument();
        ArrayNode feature = (ArrayNode) doc.get("trees").get(0).get("feature");
        feature.set(0, MAPPER.getNodeFactory().numberNode(42));
        assertThatThrownBy(() -> IsolationForestModel.fromJson(doc))
                .isInstanceOf(IsolationForestModel.InvalidModelException.class)
                .hasMessageContaining("unknown feature");
    }

    @Test
    @DisplayName("Rejects trees whose arrays have inconsistent lengths")
    void rejectsInconsistentArrays() throws IOException {
        ObjectNode doc = bundledDocument();
        ((ArrayNode) doc.get("trees").get(0).get("threshold")).remove(0);
        assertThatThrownBy(() -> IsolationForestModel.fromJson(doc))
                .isInstanceOf(IsolationForestModel.InvalidModelException.class)
                .hasMessageContaining("inconsistent");
    }

    @Test
    @DisplayName("Rejects documents missing required fields")
    void rejectsMissingFields() {
        assertThatThrownBy(() -> IsolationForestModel.load(
                new ByteArrayInputStream("{\"format\":\"isolation-forest/v1\"}".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(IsolationForestModel.InvalidModelException.class)
                .hasMessageContaining("feature_names");
    }
}
