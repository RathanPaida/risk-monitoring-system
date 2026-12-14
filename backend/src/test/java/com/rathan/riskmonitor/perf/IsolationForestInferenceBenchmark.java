package com.rathan.riskmonitor.perf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.rathan.riskmonitor.ml.IsolationForestModel;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Micro-benchmark of native Isolation Forest scoring (excluded from the default test run).
 * Run with: mvn -f backend/pom.xml test -Dtest=IsolationForestInferenceBenchmark -Djacoco.skip=true
 */
class IsolationForestInferenceBenchmark {

    private static final int WARMUP = 200_000;
    private static final int LATENCY_SAMPLES = 200_000;
    private static final int THROUGHPUT_OPS_PER_THREAD = 500_000;

    @Test
    void benchmarkInference() throws Exception {
        IsolationForestModel model;
        try (InputStream in = new ClassPathResource("ml/isolation_forest.json.gz").getInputStream()) {
            model = IsolationForestModel.load(in);
        }
        double[][] vectors;
        try (InputStream in = new ClassPathResource("ml/parity_samples.json").getInputStream()) {
            JsonNode samples = new ObjectMapper().readTree(in).get("samples");
            vectors = new double[samples.size()][];
            for (int i = 0; i < vectors.length; i++) {
                JsonNode f = samples.get(i).get("features");
                vectors[i] = new double[f.size()];
                for (int j = 0; j < f.size(); j++) {
                    vectors[i][j] = f.get(j).asDouble();
                }
            }
        }

        double sink = 0;
        for (int i = 0; i < WARMUP; i++) {
            sink += model.decisionFunction(vectors[i % vectors.length]);
        }

        long[] latencies = new long[LATENCY_SAMPLES];
        for (int i = 0; i < LATENCY_SAMPLES; i++) {
            long start = System.nanoTime();
            sink += model.decisionFunction(vectors[i % vectors.length]);
            latencies[i] = System.nanoTime() - start;
        }
        Arrays.sort(latencies);

        int threads = Runtime.getRuntime().availableProcessors();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long wallStart = System.nanoTime();
        List<Future<Double>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int offset = t;
            futures.add(pool.submit(() -> {
                double local = 0;
                for (int i = 0; i < THROUGHPUT_OPS_PER_THREAD; i++) {
                    local += model.decisionFunction(vectors[(i + offset) % vectors.length]);
                }
                return local;
            }));
        }
        for (Future<Double> f : futures) {
            sink += f.get();
        }
        double wallSeconds = (System.nanoTime() - wallStart) / 1e9;
        pool.shutdown();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("model_version", model.getVersion());
        result.put("trees", model.getTreeCount());
        result.put("jvm", System.getProperty("java.version"));
        result.put("cpu_threads", threads);
        result.put("single_thread_p50_us", latencies[LATENCY_SAMPLES / 2] / 1000.0);
        result.put("single_thread_p99_us", latencies[(int) (LATENCY_SAMPLES * 0.99)] / 1000.0);
        result.put("single_thread_mean_us", Arrays.stream(latencies).average().orElse(0) / 1000.0);
        result.put("multi_thread_predictions_per_sec", Math.round(threads * (double) THROUGHPUT_OPS_PER_THREAD / wallSeconds));
        result.put("checksum", sink);

        File out = new File("../benchmarks/ml_inference_benchmark.json");
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out, result);
        System.out.println("ML inference benchmark: " + result);
    }
}
