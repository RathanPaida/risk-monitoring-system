package com.rathan.riskmonitor.aws;

import com.rathan.riskmonitor.aws.config.AwsProperties;
import com.rathan.riskmonitor.aws.dynamodb.DynamoDbDeduplicationService;
import com.rathan.riskmonitor.aws.s3.S3IngestionService;
import com.rathan.riskmonitor.transaction.TransactionService;
import com.rathan.riskmonitor.transaction.dto.BulkTransactionResponse;
import com.rathan.riskmonitor.transaction.dto.TransactionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class S3IngestionServiceTest {

    @Mock
    private S3Client s3Client;

    @Mock
    private DynamoDbDeduplicationService deduplicationService;

    @Mock
    private TransactionService transactionService;

    private AwsProperties properties;
    private S3IngestionService ingestionService;

    @BeforeEach
    void setUp() {
        properties = new AwsProperties();
        properties.getS3().setEnabled(true);
        properties.getS3().setBucketName("test-bucket");
        properties.getS3().setIncomingPrefix("incoming/");
        properties.getS3().setProcessedPrefix("processed/");
        properties.getS3().setFailedPrefix("failed/");
        properties.getS3().setWorkerThreads(2);

        ingestionService = new S3IngestionService(s3Client, deduplicationService, transactionService, properties);
    }

    @AfterEach
    void tearDown() {
        ingestionService.shutdown();
    }

    @Test
    void testInitBucketIfNotExists_WhenBucketMissing_CreatesBucket() {
        when(s3Client.headBucket(any(HeadBucketRequest.class)))
                .thenThrow(NoSuchBucketException.builder().message("Bucket missing").build());
        when(s3Client.createBucket(any(CreateBucketRequest.class)))
                .thenReturn(CreateBucketResponse.builder().build());

        ingestionService.initBucketIfNotExists("test-bucket");

        verify(s3Client).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    void testPollAndIngest_SubmitsAvailableBatches() throws Exception {
        S3Object obj1 = S3Object.builder().key("incoming/").size(0L).build(); // Directory marker, should skip
        S3Object obj2 = S3Object.builder().key("incoming/batch1.csv").eTag("\"etag123\"").size(250L).build();

        ListObjectsV2Response listResp = ListObjectsV2Response.builder()
                .contents(List.of(obj1, obj2))
                .build();

        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(listResp);
        when(deduplicationService.acquireLease(eq("incoming/batch1.csv:etag123"), any())).thenReturn(true);

        String csvData = "id,account_id,merchant_id,device_id,amount,currency,country,txn_time,channel\n" +
                "1001,10,20,30,150.00,USD,US,2026-11-06T10:00:00Z,ONLINE\n";

        ResponseInputStream<GetObjectResponse> s3Stream = new ResponseInputStream<>(
                GetObjectResponse.builder().build(),
                AbortableInputStream.create(new ByteArrayInputStream(csvData.getBytes(StandardCharsets.UTF_8)))
        );

        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(s3Stream);
        when(transactionService.ingestBatchIdempotent(any())).thenReturn(new BulkTransactionResponse(1, 0));

        ingestionService.pollAndIngest();

        // Allow worker pool to finish task
        Thread.sleep(300);

        verify(deduplicationService).acquireLease(eq("incoming/batch1.csv:etag123"), any());
        verify(transactionService).ingestBatchIdempotent(any());
        verify(deduplicationService).markDone(eq("incoming/batch1.csv:etag123"), eq(1), eq(0));
        verify(s3Client).copyObject(argThat((CopyObjectRequest req) ->
                req.destinationKey().equals("processed/batch1.csv")
        ));
        verify(s3Client).deleteObject(argThat((DeleteObjectRequest req) ->
                req.key().equals("incoming/batch1.csv")
        ));
    }

    @Test
    void testPollAndIngest_WhenLeaseNotAcquired_SkipsBatch() {
        S3Object obj = S3Object.builder().key("incoming/locked.csv").eTag("etag456").size(100L).build();
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenReturn(ListObjectsV2Response.builder().contents(List.of(obj)).build());
        when(deduplicationService.acquireLease(eq("incoming/locked.csv:etag456"), any())).thenReturn(false);

        ingestionService.pollAndIngest();

        verify(s3Client, never()).getObject(any(GetObjectRequest.class));
    }

    @Test
    void testProcessBatch_JsonFormat() throws Exception {
        String jsonData = "[\n" +
                "  {\"id\": 2001, \"accountId\": 1, \"merchantId\": 2, \"deviceId\": 3, \"amount\": 250.00, \"currency\": \"USD\", \"country\": \"US\", \"txnTime\": \"2026-11-06T10:00:00Z\", \"channel\": \"POS\"}\n" +
                "]";

        ResponseInputStream<GetObjectResponse> s3Stream = new ResponseInputStream<>(
                GetObjectResponse.builder().build(),
                AbortableInputStream.create(new ByteArrayInputStream(jsonData.getBytes(StandardCharsets.UTF_8)))
        );

        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(s3Stream);
        when(transactionService.ingestBatchIdempotent(any())).thenReturn(new BulkTransactionResponse(1, 1));

        ingestionService.processBatch("incoming/data.json", "incoming/data.json:etag-json");

        verify(deduplicationService).markDone("incoming/data.json:etag-json", 1, 1);
        verify(s3Client).copyObject(argThat((CopyObjectRequest req) ->
                req.destinationKey().equals("processed/data.json")
        ));
    }

    @Test
    void testProcessBatch_FailureHandling_MovesToFailed() {
        when(s3Client.getObject(any(GetObjectRequest.class)))
                .thenThrow(new RuntimeException("S3 read error"));

        ingestionService.processBatch("incoming/corrupt.csv", "incoming/corrupt.csv:etag-err");

        verify(deduplicationService).markFailed(eq("incoming/corrupt.csv:etag-err"), eq("S3 read error"));
        verify(s3Client).copyObject(argThat((CopyObjectRequest req) ->
                req.destinationKey().equals("failed/corrupt.csv")
        ));
        verify(s3Client).deleteObject(argThat((DeleteObjectRequest req) ->
                req.key().equals("incoming/corrupt.csv")
        ));
    }

    @Test
    void testParseBatchStream_NdJson() throws Exception {
        String ndJson = "{\"id\": 3001, \"accountId\": 1, \"merchantId\": 2, \"deviceId\": 3, \"amount\": 99.00, \"currency\": \"USD\", \"country\": \"US\", \"txnTime\": \"2026-11-06T10:00:00Z\", \"channel\": \"ATM\"}\n" +
                "{\"id\": 3002, \"accountId\": 1, \"merchantId\": 2, \"deviceId\": 3, \"amount\": 199.00, \"currency\": \"USD\", \"country\": \"US\", \"txnTime\": \"2026-11-06T10:05:00Z\", \"channel\": \"ATM\"}\n";

        ByteArrayInputStream is = new ByteArrayInputStream(ndJson.getBytes(StandardCharsets.UTF_8));
        List<TransactionRequest> list = ingestionService.parseBatchStream(is, "data.json");

        assertThat(list).hasSize(2);
        assertThat(list.get(0).getId()).isEqualTo(3001L);
        assertThat(list.get(1).getId()).isEqualTo(3002L);
    }

    @Test
    void testPollAndIngest_FollowsContinuationTokensAcrossPages() {
        S3Object first = S3Object.builder().key("incoming/a.csv").eTag("e1").size(10L).build();
        S3Object second = S3Object.builder().key("incoming/b.csv").eTag("e2").size(10L).build();
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
            ListObjectsV2Request req = inv.getArgument(0);
            return req.continuationToken() == null
                    ? ListObjectsV2Response.builder().contents(List.of(first)).isTruncated(true).nextContinuationToken("page-2").build()
                    : ListObjectsV2Response.builder().contents(List.of(second)).isTruncated(false).build();
        });
        // Leases are held elsewhere: we only verify both pages were visited
        when(deduplicationService.acquireLease(any(), any())).thenReturn(false);

        ingestionService.pollAndIngest();

        verify(deduplicationService).acquireLease(eq("incoming/a.csv:e1"), any());
        verify(deduplicationService).acquireLease(eq("incoming/b.csv:e2"), any());
        verify(s3Client, times(2)).listObjectsV2(any(ListObjectsV2Request.class));
    }

    @Test
    void testPollAndIngest_StopsClaimingWhenWorkerQueueIsFull() throws Exception {
        // One worker thread with a queue of two: block the worker, fill the queue, then poll
        properties.getS3().setWorkerThreads(1);
        S3IngestionService saturated = new S3IngestionService(s3Client, deduplicationService, transactionService, properties);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try {
            for (int i = 0; i < 3; i++) {
                saturated.getWorkerPool().submit(() -> {
                    release.await();
                    return null;
                });
            }
            S3Object obj = S3Object.builder().key("incoming/later.csv").eTag("e9").size(10L).build();
            when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
                    .thenReturn(ListObjectsV2Response.builder().contents(List.of(obj)).build());

            saturated.pollAndIngest();

            // The batch is left for another replica instead of being claimed and left to expire
            verify(deduplicationService, never()).acquireLease(any(), any());
        } finally {
            release.countDown();
            saturated.shutdown();
        }
    }

    @Test
    void testInit_WithExternallyManagedResources_DoesNotCreateAnything() {
        properties.setAutoCreateResources(false);

        ingestionService.init();

        verify(s3Client, never()).headBucket(any(HeadBucketRequest.class));
        verify(deduplicationService, never()).initTableIfNotExists();
    }
}
