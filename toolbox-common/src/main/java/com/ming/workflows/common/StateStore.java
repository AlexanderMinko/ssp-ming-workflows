package com.ming.workflows.common;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * The workflow's state file in S3: {@code name=value} lines, readable with {@code aws s3 cp ... -}. The object is read
 * once, on first use, and kept in memory; every write updates that copy and puts the whole file back (one PUT, no GET).
 * That holds because one step at a time owns a workflow's state file: Argo runs preflight and run one after the other,
 * then the exit handler's cancel and collect. A missing object reads as empty ({@link #readIfPresent}). Any other S3 failure propagates. The bucket and key may be
 * given as suppliers: they are resolved once, on the first access, so building a store makes no AWS call. Which bucket
 * and key is the workflow's business (load-run: {@code ReportsBucket}).
 */
public final class StateStore {

    private final S3Client s3;
    private final Supplier<String> bucketSupplier;
    private final Supplier<String> keySupplier;
    private String bucket;
    private String key;
    /** The file's lines as last read or written; {@code null} until the first access. */
    private List<String> lines;

    public StateStore(S3Client s3, String bucket, String key) {
        this(s3, () -> bucket, () -> key);
    }

    /** Resolves {@code bucket} and {@code key} once, on the first {@code get}, {@code put} or {@code drop}. */
    public StateStore(S3Client s3, Supplier<String> bucket, Supplier<String> key) {
        this.s3 = s3;
        this.bucketSupplier = bucket;
        this.keySupplier = key;
    }

    /**
     * The object's text, or empty when the object doesn't exist. The workflow's role may list the bucket only under
     * {@code s3:prefix = reports/*}, and a GET carries no prefix, so S3 answers a missing key with 403, not 404. A 403
     * is therefore confirmed with a listing under the key itself: no object of exactly that key means missing.
     * Otherwise the original 403 propagates, like every other S3 failure.
     */
    public static Optional<String> readIfPresent(S3Client s3, String bucket, String key) {
        try {
            return Optional.of(s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
                    .asUtf8String());
        } catch (NoSuchKeyException missing) {
            return Optional.empty();
        } catch (S3Exception failure) {
            if (failure.statusCode() == 403 && !exists(s3, bucket, key, failure)) {
                return Optional.empty();
            }
            throw failure;
        }
    }

    /** Whether a listing under {@code key} returns exactly {@code key}. A failed listing rethrows {@code denied}. */
    private static boolean exists(S3Client s3, String bucket, String key, S3Exception denied) {
        List<S3Object> contents;
        try {
            contents = s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(key).maxKeys(1).build())
                    .contents();
        } catch (S3Exception listingFailure) {
            denied.addSuppressed(listingFailure);
            throw denied;
        }
        return contents.stream().anyMatch(object -> object.key().equals(key));
    }

    /** The last value written for {@code name}, or "" when it is unset. */
    public String get(String name) {
        String prefix = name + "=";
        return load().reversed().stream()
                .filter(line -> line.startsWith(prefix))
                .findFirst()
                .map(line -> line.substring(prefix.length()))
                .orElse("");
    }

    /** Replaces {@code name}: the old lines go, the new line goes to the end. */
    public void put(String name, String value) {
        putAll(Map.of(name, value));
    }

    /** Replaces each name, as {@link #put} does, in the map's order, with one write. */
    public void putAll(Map<String, String> values) {
        List<String> updated = without(load(), values.keySet());
        values.forEach((name, value) -> updated.add(name + "=" + value));
        save(updated);
    }

    /** Removes every line of the given names (a retried run must not inherit the last attempt's values). */
    public void drop(String... names) {
        save(without(load(), Set.copyOf(Arrays.asList(names))));
    }

    private void resolve() {
        if (bucket == null) {
            bucket = bucketSupplier.get();
            key = keySupplier.get();
        }
    }

    /** The file's lines; read from S3 only the first time. */
    private List<String> load() {
        if (lines == null) {
            resolve();
            String content = readIfPresent(s3, bucket, key).orElse("");
            lines = Arrays.stream(content.split("\n")).filter(line -> !line.isEmpty()).toList();
        }
        return lines;
    }

    private static List<String> without(List<String> lines, Collection<String> names) {
        return lines.stream()
                .filter(line -> !isNamed(line, names))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /** Whether {@code line} is {@code <one of names>=…}. */
    private static boolean isNamed(String line, Collection<String> names) {
        int separator = line.indexOf('=');
        return separator >= 0 && names.contains(line.substring(0, separator));
    }

    private void save(List<String> updated) {
        resolve();
        String content = updated.stream().map(line -> line + "\n").collect(Collectors.joining());
        s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("text/plain").build(),
                RequestBody.fromString(content, StandardCharsets.UTF_8));
        lines = updated;
    }
}
