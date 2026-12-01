package com.company.skillplatform.storage.infrastructure;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

final class StorageMirror {
    private static final int MAX_OBJECTS = 100_000;
    private static final long MAX_BYTES = 512L * 1024 * 1024;
    private final StorageBackend source;
    private final StorageBackend target;
    private final Path spool;
    private final long started = System.nanoTime();
    private final long timeout;
    private final Runnable checkLock;

    record Verified(StorageBackend.Metadata metadata, String sha) {
        boolean matches(Verified other) {
            return metadata.matches(other.metadata) && sha.equals(other.sha);
        }
    }

    record Counts(long objects, long bytes, long copied, long skipped, long pruned) {}

    StorageMirror(StorageBackend source, StorageBackend target, Path spool, Duration deadline, Runnable checkLock) {
        this.source = source;
        this.target = target;
        this.spool = spool;
        this.timeout = deadline.toNanos();
        this.checkLock = checkLock;
    }

    Counts sync(Set<String> sourceKeys, Set<String> targetKeys, boolean prune,
                Map<String, Set<String>> references, java.util.function.Consumer<String> phase) throws Exception {
        if (!sourceKeys.containsAll(references.keySet())) {
            throw new StorageFailure("STORAGE_REFERENCE_MISSING");
        }
        Set<String> stale = new HashSet<>(targetKeys);
        stale.removeAll(sourceKeys);
        if (!stale.isEmpty() && (!prune || sourceKeys.isEmpty())) {
            throw new StorageFailure("STORAGE_PRUNE_NOT_ALLOWED");
        }
        Map<String, Verified> expected = new HashMap<>();
        long bytes = 0;
        long copied = 0;
        phase.accept("COPY");
        Files.createDirectories(spool);
        Path work = Files.createTempDirectory(spool, "switch-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            for (String key : sourceKeys) {
                Path file = Files.createTempFile(work, "object-", ".tmp");
                try {
                    Verified original;
                    try (OutputStream out = Files.newOutputStream(file)) {
                        original = read(source, key, out);
                    }
                    for (String sha : references.getOrDefault(key, Set.of())) {
                        if (!sha.isEmpty() && !sha.equalsIgnoreCase(original.sha())) {
                            throw new StorageFailure("STORAGE_REFERENCE_HASH_MISMATCH");
                        }
                    }
                    expected.put(key, original);
                    bytes += original.metadata().size();
                    if (!targetKeys.contains(key) || !original.matches(read(target, key, OutputStream.nullOutputStream()))) {
                        upload(key, file, original.metadata());
                        copied++;
                    }
                } finally {
                    Files.deleteIfExists(file);
                }
            }
            phase.accept("VERIFY");
            verifyContents(target, expected);
            if (!stale.isEmpty()) {
                phase.accept("PRUNE");
                for (String key : stale) {
                    check();
                    target.delete(key);
                    if (target.head(key).isPresent()) {
                        throw new StorageFailure("STORAGE_DELETE_FAILED");
                    }
                }
            }
            phase.accept("FINAL_VERIFY");
            if (!inventory(target).equals(sourceKeys) || !inventory(source).equals(sourceKeys)) {
                throw new StorageFailure("STORAGE_VERIFY_FAILED");
            }
            verifyContents(target, expected);
            verifyContents(source, expected);
        } finally {
            Files.deleteIfExists(work);
        }
        return new Counts(sourceKeys.size(), bytes, copied, sourceKeys.size() - copied, stale.size());
    }

    Set<String> inventory(StorageBackend backend) {
        try {
            check();
            Set<String> result = new HashSet<>();
            for (String key : backend.keys()) {
                check();
                if (result.size() >= MAX_OBJECTS || !result.add(key)) {
                    throw new StorageFailure("STORAGE_LIST_LIMIT_OR_DUPLICATE");
                }
            }
            return result;
        } catch (Exception e) {
            throw StorageFailure.from("STORAGE_LIST_FAILED", e);
        }
    }

    private void upload(String key, Path file, StorageBackend.Metadata metadata) throws Exception {
        for (int attempt = 1; ; attempt++) {
            check();
            try (InputStream in = Files.newInputStream(file)) {
                target.put(key, in, metadata);
                return;
            } catch (Exception e) {
                if (attempt == 3 || !transientFailure(e)) {
                    throw StorageFailure.from("STORAGE_COPY_FAILED", e);
                }
                Thread.sleep((200L << (attempt - 1)) + java.util.concurrent.ThreadLocalRandom.current().nextLong(100));
            }
        }
    }

    private static boolean transientFailure(Exception e) {
        if (e instanceof com.qcloud.cos.exception.CosServiceException cos) {
            return cos.getStatusCode() == 429 || cos.getStatusCode() >= 500;
        }
        if (e instanceof io.minio.errors.ErrorResponseException minio) {
            return minio.response().code() == 429 || minio.response().code() >= 500;
        }
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException || cause instanceof java.net.ConnectException) {
                return true;
            }
        }
        return false;
    }

    private void verifyContents(StorageBackend backend, Map<String, Verified> expected) throws Exception {
        for (var entry : expected.entrySet()) {
            if (!entry.getValue().matches(read(backend, entry.getKey(), OutputStream.nullOutputStream()))) {
                throw new StorageFailure("STORAGE_VERIFY_FAILED");
            }
        }
    }

    private Verified read(StorageBackend backend, String key, OutputStream out) throws Exception {
        check();
        var metadata = backend.head(key).orElseThrow(() -> new StorageFailure("STORAGE_OBJECT_MISSING"));
        if (metadata.size() < 0 || metadata.size() > MAX_BYTES) {
            throw new StorageFailure("STORAGE_OBJECT_SIZE_UNSUPPORTED");
        }
        var digest = StorageSettings.digest();
        long count = 0;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = backend.open(key, null, null)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (System.nanoTime() - started >= timeout) {
                    throw new StorageFailure("STORAGE_SYNC_DEADLINE_EXCEEDED");
                }
                count += read;
                if (count > metadata.size()) {
                    throw new StorageFailure("STORAGE_OBJECT_SIZE_MISMATCH");
                }
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
        }
        if (count != metadata.size()) {
            throw new StorageFailure("STORAGE_OBJECT_SIZE_MISMATCH");
        }
        return new Verified(metadata, HexFormat.of().formatHex(digest.digest()));
    }

    private void check() {
        if (System.nanoTime() - started >= timeout) {
            throw new StorageFailure("STORAGE_SYNC_DEADLINE_EXCEEDED");
        }
        checkLock.run();
    }
}
