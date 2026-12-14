package com.rathan.riskmonitor.ml;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.InputStream;
import java.util.Optional;

/**
 * Model published to S3 by {@code ml/upload_to_s3.py}. Revision checks are a single HEAD request,
 * so every replica can poll cheaply and converge on a new model without a redeploy.
 */
public class S3ModelSource implements ModelSource {

    private final S3Client s3Client;
    private final String bucket;
    private final String key;

    public S3ModelSource(S3Client s3Client, String bucket, String key) {
        this.s3Client = s3Client;
        this.bucket = bucket;
        this.key = key;
    }

    @Override
    public String describe() {
        return "s3://" + bucket + "/" + key;
    }

    @Override
    public Optional<String> currentRevision() {
        try {
            HeadObjectResponse head = s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return Optional.ofNullable(head.eTag());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public InputStream open() {
        return s3Client.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build());
    }
}
