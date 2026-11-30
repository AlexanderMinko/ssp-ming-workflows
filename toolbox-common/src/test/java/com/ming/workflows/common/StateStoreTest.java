package com.ming.workflows.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

class StateStoreTest {

    private static final String BUCKET = "eks-dev-load-reports-123";
    private static final String KEY = "reports/load-run-state/load-run-ab.env";

    private final S3Client s3 = mock(S3Client.class);
    private final StateStore store = new StateStore(s3, BUCKET, KEY);

    private void stored(String content) {
        when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenReturn(
                ResponseBytes.fromByteArray(GetObjectResponse.builder().build(),
                        content.getBytes(StandardCharsets.UTF_8)));
    }

    private String writtenBody() throws Exception {
        ArgumentCaptor<PutObjectRequest> requestCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> bodyCaptor = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3).putObject(requestCaptor.capture(), bodyCaptor.capture());
        PutObjectRequest request = requestCaptor.getValue();
        assertEquals(BUCKET, request.bucket());
        assertEquals(KEY, request.key());
        assertEquals("text/plain", request.contentType());
        try (var stream = bodyCaptor.getValue().contentStreamProvider().newStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void readsTheFileOnceThenServesAndUpdatesTheCopy() throws Exception {
        stored("instanceId=i-1\nbaseUrl=http://d.elb\n");

        assertEquals("i-1", store.get("instanceId"));
        assertEquals("http://d.elb", store.get("baseUrl"));
        store.put("startUtc", "2026-11-30T10:00:00Z");
        assertEquals("2026-11-30T10:00:00Z", store.get("startUtc"));

        verify(s3, times(1)).getObjectAsBytes(any(GetObjectRequest.class));
        assertEquals("instanceId=i-1\nbaseUrl=http://d.elb\nstartUtc=2026-11-30T10:00:00Z\n", writtenBody());
    }

    @Test
    void putAllReplacesEachNameInOrderWithOneWrite() throws Exception {
        stored("endUtc=old\ninstanceId=i-1\nrunFolder=old\n");
        Map<String, String> values = new LinkedHashMap<>();
        values.put("endUtc", "2026-11-30T10:05:00Z");
        values.put("runFolder", "exchangeloadsimulation-1");

        store.putAll(values);

        assertEquals("instanceId=i-1\nendUtc=2026-11-30T10:05:00Z\nrunFolder=exchangeloadsimulation-1\n",
                writtenBody());
    }

    @Test
    void missingStateFileReadsEmpty() {
        when(s3.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().message("missing").build());

        assertEquals("", store.get("startUtc"));
    }

    @Test
    void putCreatesMissingFile() throws Exception {
        when(s3.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(NoSuchKeyException.builder().message("missing").build());

        store.put("a", "1");

        assertEquals("a=1\n", writtenBody());
    }

    /** A GET answered 403, as S3 answers a missing key when the role may list only under a prefix condition. */
    private void accessDenied() {
        when(s3.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(403).message("Access Denied").build());
    }

    /** The listing under {@code prefix=KEY} returns these keys. */
    private void listed(String... keys) {
        ListObjectsV2Response.Builder response = ListObjectsV2Response.builder();
        List<S3Object> contents = new ArrayList<>();
        for (String listedKey : keys) {
            contents.add(S3Object.builder().key(listedKey).build());
        }
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(response.contents(contents).build());
    }

    @Test
    void accessDeniedOnMissingFileReadsEmpty() throws Exception {
        accessDenied();
        listed();

        assertEquals("", store.get("startUtc"));
        store.put("a", "1");

        assertEquals("a=1\n", writtenBody());
        ArgumentCaptor<ListObjectsV2Request> listing = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(s3, atLeastOnce()).listObjectsV2(listing.capture());
        assertEquals(BUCKET, listing.getValue().bucket());
        assertEquals(KEY, listing.getValue().prefix());
        assertEquals(1, listing.getValue().maxKeys());
    }

    @Test
    void accessDeniedOnLongerKeyWithSamePrefixReadsEmpty() {
        accessDenied();
        listed(KEY + ".bak");

        assertEquals("", store.get("startUtc"));
    }

    @Test
    void accessDeniedOnExistingFileStillFails() {
        accessDenied();
        listed(KEY);

        S3Exception failure = assertThrows(S3Exception.class, () -> store.get("startUtc"));

        assertEquals(403, failure.statusCode());
    }

    @Test
    void otherS3ErrorPropagates() {
        when(s3.getObjectAsBytes(any(GetObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(500).message("Internal Error").build());

        S3Exception failure = assertThrows(S3Exception.class, () -> store.get("startUtc"));

        assertEquals(500, failure.statusCode());
        verify(s3, never()).listObjectsV2(any(ListObjectsV2Request.class));
    }

    @Test
    void putAppendsAndReplaces() throws Exception {
        stored("a=1\nb=2\n");

        store.put("a", "3");

        assertEquals("b=2\na=3\n", writtenBody());
    }

    @Test
    void dropRemovesOnlyTheNamedKeys() throws Exception {
        stored("commandId=x\nendUtc=y\ninstanceId=i\n");

        store.drop("commandId", "endUtc");

        assertEquals("instanceId=i\n", writtenBody());
    }

    @Test
    void lastValueWinsOnRead() {
        stored("a=1\na=2\n");

        assertEquals("2", store.get("a"));
    }

    @Test
    void valueMayContainEquals() throws Exception {
        stored("");
        store.put("baseUrl", "http://h/?x=1");
        String body = writtenBody();

        stored(body);

        assertEquals("http://h/?x=1", store.get("baseUrl"));
    }

    @Test
    void suppliersResolveOnceOnFirstAccess() throws Exception {
        AtomicInteger bucketCalls = new AtomicInteger();
        AtomicInteger keyCalls = new AtomicInteger();
        StateStore lazy = new StateStore(s3, () -> {
            bucketCalls.incrementAndGet();
            return BUCKET;
        }, () -> {
            keyCalls.incrementAndGet();
            return KEY;
        });

        assertEquals(0, bucketCalls.get());
        assertEquals(0, keyCalls.get());

        stored("");
        lazy.get("startUtc");
        lazy.put("startUtc", "2026-11-30T10:00:00Z");
        lazy.drop("endUtc");

        assertEquals(1, bucketCalls.get());
        assertEquals(1, keyCalls.get());
    }
}
