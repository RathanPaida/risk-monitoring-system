package com.rathan.riskmonitor.ml;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ModelRegistryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static byte[] modelV1;
    private static byte[] modelV2;
    private static byte[] wrongFeatures;

    /** In-memory stand-in for S3: the revision plays the role of the ETag. */
    static final class FakeSource implements ModelSource {
        String revision;
        byte[] content;
        boolean failing;
        final AtomicInteger downloads = new AtomicInteger();

        FakeSource(String revision, byte[] content) {
            this.revision = revision;
            this.content = content;
        }

        @Override
        public String describe() {
            return "fake://models";
        }

        @Override
        public Optional<String> currentRevision() throws IOException {
            if (failing) {
                throw new IOException("endpoint unreachable");
            }
            return Optional.ofNullable(revision);
        }

        @Override
        public InputStream open() {
            downloads.incrementAndGet();
            return new ByteArrayInputStream(content);
        }
    }

    @BeforeAll
    static void loadDocuments() throws IOException {
        ObjectNode doc;
        try (InputStream in = new GZIPInputStream(new ClassPathResource("ml/isolation_forest.json.gz").getInputStream())) {
            doc = (ObjectNode) MAPPER.readTree(in);
        }
        modelV1 = MAPPER.writeValueAsBytes(doc.deepCopy().put("model_version", "iforest-v1"));
        modelV2 = MAPPER.writeValueAsBytes(doc.deepCopy().put("model_version", "iforest-v2"));
        ObjectNode renamed = doc.deepCopy().put("model_version", "iforest-bad");
        renamed.withArray("feature_names").set(0, MAPPER.getNodeFactory().textNode("amount_usd"));
        wrongFeatures = MAPPER.writeValueAsBytes(renamed);
    }

    private static MlProperties enabled() {
        MlProperties props = new MlProperties();
        props.setEnabled(true);
        return props;
    }

    private static String activeVersion(ModelRegistry registry) {
        return registry.current().map(a -> a.model().getVersion()).orElse(null);
    }

    @Test
    @DisplayName("Activates the remote model at startup")
    void loadsRemoteModelAtStartup() {
        FakeSource remote = new FakeSource("etag-1", modelV1);
        ModelRegistry registry = new ModelRegistry(enabled(), remote, new ClasspathModelSource("ml/isolation_forest.json.gz"));

        registry.initialize();

        assertThat(activeVersion(registry)).isEqualTo("iforest-v1");
        assertThat(registry.current().get().source()).isEqualTo("fake://models");
        assertThat(registry.current().get().revision()).isEqualTo("etag-1");
    }

    @Test
    @DisplayName("Hot-swaps to a newly published version and skips downloads when unchanged")
    void hotSwapsOnNewRevision() {
        FakeSource remote = new FakeSource("etag-1", modelV1);
        ModelRegistry registry = new ModelRegistry(enabled(), remote, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        registry.initialize();

        registry.refresh();
        registry.refresh();
        assertThat(remote.downloads.get()).isEqualTo(1);

        remote.revision = "etag-2";
        remote.content = modelV2;
        registry.refresh();

        assertThat(activeVersion(registry)).isEqualTo("iforest-v2");
        assertThat(remote.downloads.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("Keeps serving the previous model when a published model is invalid")
    void rejectsInvalidModel() {
        FakeSource remote = new FakeSource("etag-1", modelV1);
        ModelRegistry registry = new ModelRegistry(enabled(), remote, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        registry.initialize();

        remote.revision = "etag-bad";
        remote.content = wrongFeatures;
        registry.refresh();
        assertThat(activeVersion(registry)).isEqualTo("iforest-v1");

        remote.revision = "etag-corrupt";
        remote.content = "{not json".getBytes();
        registry.refresh();
        assertThat(activeVersion(registry)).isEqualTo("iforest-v1");
    }

    @Test
    @DisplayName("Falls back to the bundled model when the remote store is unreachable or empty")
    void fallsBackToBundledModel() {
        FakeSource unreachable = new FakeSource("etag-1", modelV1);
        unreachable.failing = true;
        ModelRegistry registry = new ModelRegistry(enabled(), unreachable, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        registry.initialize();
        assertThat(registry.current()).isPresent();
        assertThat(registry.current().get().source()).isEqualTo("classpath:ml/isolation_forest.json.gz");

        // Once the remote store recovers, the published model takes over
        unreachable.failing = false;
        registry.refresh();
        assertThat(activeVersion(registry)).isEqualTo("iforest-v1");

        FakeSource empty = new FakeSource(null, null);
        ModelRegistry emptyRegistry = new ModelRegistry(enabled(), empty, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        emptyRegistry.initialize();
        assertThat(emptyRegistry.current().get().revision()).isEqualTo("bundled");
    }

    @Test
    @DisplayName("Works without a remote store")
    void bundledOnly() {
        ModelRegistry registry = new ModelRegistry(enabled(), null, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        registry.initialize();
        assertThat(registry.current()).isPresent();
    }

    @Test
    @DisplayName("Loads nothing when ML is disabled or no model exists anywhere")
    void disabledOrMissing() {
        MlProperties disabled = new MlProperties();
        disabled.setEnabled(false);
        ModelRegistry off = new ModelRegistry(disabled, null, new ClasspathModelSource("ml/isolation_forest.json.gz"));
        off.initialize();
        off.refresh();
        assertThat(off.current()).isEmpty();

        ModelRegistry missing = new ModelRegistry(enabled(), null, new ClasspathModelSource("ml/does-not-exist.json.gz"));
        missing.initialize();
        assertThat(missing.current()).isEmpty();
    }
}
