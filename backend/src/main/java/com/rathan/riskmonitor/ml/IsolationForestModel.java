package com.rathan.riskmonitor.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * Immutable, thread-safe Isolation Forest scorer for models exported by {@code ml/export_model.py}
 * ("isolation-forest/v1"). Produces the same {@code score_samples} / {@code decision_function}
 * values as scikit-learn, so a model trained offline in Python is served natively by every
 * replica of the JVM service with no Python sidecar on the request path.
 *
 * <p>Each tree is stored as parallel primitive arrays (structure-of-arrays) rather than node
 * objects, which keeps a whole tree in a few contiguous cache lines. Scoring a sample walks one
 * root-to-leaf path per tree: O(T * h) time with T trees of height h (h &lt;= log2(max_samples),
 * i.e. 100 * 8 comparisons for the default model) and O(1) extra space.
 */
public final class IsolationForestModel {

    public static final String FORMAT = "isolation-forest/v1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String version;
    private final List<String> featureNames;
    private final double offset;
    private final double denominator;
    private final int maxSamples;
    private final Tree[] trees;

    private record Tree(int[] feature, double[] threshold, int[] left, int[] right, double[] leafValue) {
    }

    private IsolationForestModel(String version, List<String> featureNames, double offset,
                                 double denominator, int maxSamples, Tree[] trees) {
        this.version = version;
        this.featureNames = Collections.unmodifiableList(new ArrayList<>(featureNames));
        this.offset = offset;
        this.denominator = denominator;
        this.maxSamples = maxSamples;
        this.trees = trees;
    }

    /**
     * Mean path length c(n) of an unsuccessful binary-search-tree lookup over n points,
     * used to normalise isolation depth (Liu, Ting &amp; Zhou, 2008).
     */
    static double averagePathLength(double n) {
        if (n <= 1.0) {
            return 0.0;
        }
        if (n <= 2.0) {
            return 1.0;
        }
        return 2.0 * (Math.log(n - 1.0) + 0.5772156649015329) - 2.0 * (n - 1.0) / n;
    }

    /** Equivalent to sklearn {@code IsolationForest.score_samples}: lower means more anomalous. */
    public double scoreSamples(double[] features) {
        if (features.length != featureNames.size()) {
            throw new IllegalArgumentException("Expected " + featureNames.size() + " features but got " + features.length);
        }
        double depthSum = 0.0;
        for (Tree tree : trees) {
            int node = 0;
            int[] left = tree.left;
            while (left[node] != -1) {
                // sklearn evaluates splits on float32 inputs against float64 thresholds
                double value = (float) features[tree.feature[node]];
                node = value <= tree.threshold[node] ? left[node] : tree.right[node];
            }
            depthSum += tree.leafValue[node];
        }
        if (denominator == 0.0) {
            return -1.0;
        }
        return -Math.pow(2.0, -(depthSum / denominator));
    }

    /** Equivalent to sklearn {@code decision_function}: negative values are outliers. */
    public double decisionFunction(double[] features) {
        return scoreSamples(features) - offset;
    }

    public boolean isAnomaly(double[] features) {
        return decisionFunction(features) < 0.0;
    }

    public String getVersion() {
        return version;
    }

    public List<String> getFeatureNames() {
        return featureNames;
    }

    public double getOffset() {
        return offset;
    }

    public int getTreeCount() {
        return trees.length;
    }

    public int getMaxSamples() {
        return maxSamples;
    }

    /** Parses a model document, transparently handling gzip-compressed input. */
    public static IsolationForestModel load(InputStream in) throws IOException {
        BufferedInputStream buffered = new BufferedInputStream(in);
        buffered.mark(2);
        int b1 = buffered.read();
        int b2 = buffered.read();
        buffered.reset();
        InputStream source = (b1 == 0x1f && b2 == 0x8b) ? new GZIPInputStream(buffered) : buffered;
        return fromJson(MAPPER.readTree(source));
    }

    static IsolationForestModel fromJson(JsonNode root) {
        String format = text(root, "format");
        if (!FORMAT.equals(format)) {
            throw new InvalidModelException("Unsupported model format '" + format + "', expected " + FORMAT);
        }

        List<String> featureNames = new ArrayList<>();
        for (JsonNode name : array(root, "feature_names")) {
            featureNames.add(name.asText());
        }
        if (featureNames.isEmpty()) {
            throw new InvalidModelException("Model declares no features");
        }

        JsonNode treesNode = array(root, "trees");
        int declaredTrees = root.path("n_estimators").asInt(-1);
        if (declaredTrees != treesNode.size() || treesNode.isEmpty()) {
            throw new InvalidModelException("n_estimators=" + declaredTrees + " but " + treesNode.size() + " trees present");
        }

        Tree[] trees = new Tree[treesNode.size()];
        for (int t = 0; t < trees.length; t++) {
            trees[t] = parseTree(treesNode.get(t), featureNames.size(), t);
        }

        int maxSamples = root.path("max_samples").asInt(0);
        if (maxSamples <= 0) {
            throw new InvalidModelException("max_samples must be positive");
        }
        double offset = number(root, "offset");
        // Prefer the exporter's value so the normaliser is identical to the one used in training
        JsonNode storedPathLength = root.get("average_path_length_max_samples");
        double pathLength = storedPathLength != null && storedPathLength.isNumber()
                ? storedPathLength.asDouble()
                : averagePathLength(maxSamples);
        double denominator = trees.length * pathLength;
        String version = root.path("model_version").asText("unversioned");

        return new IsolationForestModel(version, featureNames, offset, denominator, maxSamples, trees);
    }

    private static Tree parseTree(JsonNode node, int featureCount, int index) {
        int[] feature = ints(node, "feature");
        double[] threshold = doubles(node, "threshold");
        int[] left = ints(node, "left");
        int[] right = ints(node, "right");
        double[] leafValue = doubles(node, "leaf_value");

        int n = feature.length;
        if (n == 0 || threshold.length != n || left.length != n || right.length != n || leafValue.length != n) {
            throw new InvalidModelException("Tree " + index + " has inconsistent array lengths");
        }
        for (int i = 0; i < n; i++) {
            boolean leaf = left[i] == -1;
            if (leaf != (right[i] == -1)) {
                throw new InvalidModelException("Tree " + index + " node " + i + " has exactly one child");
            }
            if (!leaf) {
                // Children always follow their parent, which also guarantees traversal terminates
                if (left[i] <= i || right[i] <= i || left[i] >= n || right[i] >= n) {
                    throw new InvalidModelException("Tree " + index + " node " + i + " has out-of-order children");
                }
                if (feature[i] < 0 || feature[i] >= featureCount) {
                    throw new InvalidModelException("Tree " + index + " node " + i + " splits on unknown feature " + feature[i]);
                }
            } else if (!Double.isFinite(leafValue[i])) {
                throw new InvalidModelException("Tree " + index + " leaf " + i + " has a non-finite value");
            }
        }
        return new Tree(feature, threshold, left, right, leafValue);
    }

    private static String text(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null || !value.isTextual()) {
            throw new InvalidModelException("Missing text field '" + field + "'");
        }
        return value.asText();
    }

    private static double number(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null || !value.isNumber()) {
            throw new InvalidModelException("Missing numeric field '" + field + "'");
        }
        return value.asDouble();
    }

    private static JsonNode array(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null || !value.isArray()) {
            throw new InvalidModelException("Missing array field '" + field + "'");
        }
        return value;
    }

    private static int[] ints(JsonNode root, String field) {
        JsonNode arr = array(root, field);
        int[] out = new int[arr.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = arr.get(i).asInt();
        }
        return out;
    }

    private static double[] doubles(JsonNode root, String field) {
        JsonNode arr = array(root, field);
        double[] out = new double[arr.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = arr.get(i).asDouble();
        }
        return out;
    }

    /** Raised when a model document is malformed; the registry keeps serving the previous model. */
    public static class InvalidModelException extends RuntimeException {
        public InvalidModelException(String message) {
            super(message);
        }
    }
}
