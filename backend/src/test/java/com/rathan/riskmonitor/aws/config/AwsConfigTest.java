package com.rathan.riskmonitor.aws.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.retry.RetryMode;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class AwsConfigTest {

    @Test
    @DisplayName("Uses the SDK default chain (ECS task role) when no keys or endpoint are configured")
    void productionUsesDefaultChain() {
        AwsProperties props = new AwsProperties();
        assertThat(AwsConfig.credentialsProvider(props)).isInstanceOf(DefaultCredentialsProvider.class);
    }

    @Test
    @DisplayName("Explicit keys take precedence")
    void explicitKeys() {
        AwsProperties props = new AwsProperties();
        props.setAccessKeyId("AKIAEXAMPLE");
        props.setSecretAccessKey("secret");
        AwsCredentials creds = AwsConfig.credentialsProvider(props).resolveCredentials();
        assertThat(creds.accessKeyId()).isEqualTo("AKIAEXAMPLE");
    }

    @Test
    @DisplayName("LocalStack endpoints get dummy credentials")
    void localStackFallback() {
        AwsProperties props = new AwsProperties();
        props.setEndpoint("http://localhost:4566");
        assertThat(AwsConfig.credentialsProvider(props)).isInstanceOf(StaticCredentialsProvider.class);
        assertThat(AwsConfig.credentialsProvider(props).resolveCredentials().accessKeyId()).isEqualTo("test");
    }

    @Test
    @DisplayName("Clients retry with backoff and bound every call")
    void retryAndTimeouts() {
        var config = AwsConfig.overrideConfiguration();
        assertThat(config.retryMode()).contains(RetryMode.STANDARD);
        assertThat(config.apiCallAttemptTimeout()).contains(Duration.ofSeconds(10));
        assertThat(config.apiCallTimeout()).contains(Duration.ofSeconds(30));
    }
}
