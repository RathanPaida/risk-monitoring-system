package com.rathan.riskmonitor.ml;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * A location models can be loaded from. Implementations report a revision tag (for example an
 * S3 ETag) so the registry only downloads and parses a model when it actually changed.
 */
public interface ModelSource {

    /** Human-readable location, e.g. {@code s3://bucket/models/isolation_forest.json.gz}. */
    String describe();

    /** Current revision of the stored model, or empty if no model exists at this source. */
    Optional<String> currentRevision() throws IOException;

    InputStream open() throws IOException;
}
