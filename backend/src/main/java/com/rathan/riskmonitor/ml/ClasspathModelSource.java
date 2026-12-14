package com.rathan.riskmonitor.ml;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/** The model baked into the application image; immutable for the life of the process. */
public class ClasspathModelSource implements ModelSource {

    private final ClassPathResource resource;

    public ClasspathModelSource(String location) {
        this.resource = new ClassPathResource(location);
    }

    @Override
    public String describe() {
        return "classpath:" + resource.getPath();
    }

    @Override
    public Optional<String> currentRevision() {
        return resource.exists() ? Optional.of("bundled") : Optional.empty();
    }

    @Override
    public InputStream open() throws IOException {
        return resource.getInputStream();
    }
}
