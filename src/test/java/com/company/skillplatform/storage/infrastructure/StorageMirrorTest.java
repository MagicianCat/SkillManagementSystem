package com.company.skillplatform.storage.infrastructure;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class StorageMirrorTest {
    @TempDir Path spool;

    @Test
    void copiesSameSizeChangesAndMetadataBeforePruning() throws Exception {
        MemoryBackend source = new MemoryBackend();
        MemoryBackend target = new MemoryBackend();
        source.seed("中文/ +%.txt", "new", "text/plain");
        source.seed("folder/", "", "application/octet-stream");
        source.seed("unchanged", "same", "text/plain");
        target.seed("中文/ +%.txt", "old", "application/octet-stream");
        target.seed("removed", "stale", "text/plain");
        target.seed("unchanged", "same", "text/plain");

        var mirror = mirror(source, target);
        var result = mirror.sync(mirror.inventory(source), mirror.inventory(target), true,
                Map.of("中文/ +%.txt", Set.of(StorageSettings.sha("new"))), ignored -> {});
        assertEquals(new StorageMirror.Counts(3, 7, 2, 1, 1), result);
        assertEquals(source.keys(), target.keys());
        assertEquals("new", target.text("中文/ +%.txt"));
        assertTrue(source.head("中文/ +%.txt").orElseThrow().matches(target.head("中文/ +%.txt").orElseThrow()));
    }

    @Test
    void refusesAnEmptySourceOrMissingBusinessReference() {
        MemoryBackend source = new MemoryBackend();
        MemoryBackend target = new MemoryBackend();
        target.seed("retained", "value", "text/plain");
        var mirror = mirror(source, target);
        assertEquals("STORAGE_PRUNE_NOT_ALLOWED", assertThrows(StorageFailure.class,
                () -> mirror.sync(Set.of(), Set.of("retained"), true, Map.of(), ignored -> {})).getMessage());
        assertEquals("STORAGE_REFERENCE_MISSING", assertThrows(StorageFailure.class,
                () -> mirror.sync(Set.of(), Set.of("retained"), true,
                        Map.of("missing", Set.of("")), ignored -> {})).getMessage());
        assertEquals(Set.of("retained"), target.keys());
    }

    @Test
    void corruptUploadCannotTriggerPruning() {
        MemoryBackend source = new MemoryBackend();
        MemoryBackend target = new MemoryBackend();
        source.seed("copied", "good", "text/plain");
        target.seed("retained", "value", "text/plain");
        target.corrupt = true;
        var mirror = mirror(source, target);
        assertEquals("STORAGE_VERIFY_FAILED", assertThrows(StorageFailure.class,
                () -> mirror.sync(source.keys(), target.keys(), true, Map.of(), ignored -> {})).getMessage());
        assertEquals("value", target.text("retained"));
        assertEquals("good", source.text("copied"));
    }

    @Test
    void customEndpointUsesExactHostAndChecksBucket() {
        var endpoint = new CosStorageBackend.ConfiguredEndpoint("bucket-123", "bucket.intranet", "cos.intranet");
        assertEquals("bucket.intranet", endpoint.buildGeneralApiEndpoint("bucket-123"));
        assertEquals("cos.intranet", endpoint.buildGetServiceApiEndpoint());
        assertThrows(StorageFailure.class, () -> endpoint.buildGeneralApiEndpoint("other-bucket"));
    }

    @Test
    void physicalIdentityIgnoresCredentialRotationAndNormalizesEndpoint() {
        var original = new StorageSettings.Instance("minio", null, "HTTP://localhost:80/", null, "poc-fixture",
                null, null, null, null, "first-user", null, "first-secret");
        var rotated = new StorageSettings.Instance("minio", null, "http://localhost", null, "poc-fixture",
                null, null, null, null, "second-user", null, "second-secret");
        var different = new StorageSettings.Instance("minio", null, "http://localhost:9000", null, "poc-fixture",
                null, null, null, null, "first-user", null, "first-secret");
        assertEquals(original.fingerprint(), rotated.fingerprint());
        assertNotEquals(original.fingerprint(), different.fingerprint());
    }

    @Test
    void productionRejectsPublicCosEvenWhenAllowlisted() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("skill-platform.storage.minio.bucket", "poc-fixture")
                .withProperty("skill-platform.storage.instances.cos-public.provider", "cos")
                .withProperty("skill-platform.storage.instances.cos-public.cloud", "public")
                .withProperty("skill-platform.storage.instances.cos-public.region", "ap-guangzhou")
                .withProperty("skill-platform.storage.instances.cos-public.bucket", "poc-fixture-123")
                .withProperty("skill-platform.storage.instances.cos-public.protocol", "https")
                .withProperty("skill-platform.storage.instances.cos-public.endpoint-mode", "sdk-default")
                .withProperty("skill-platform.storage.switch.dataset-id", "synthetic")
                .withProperty("skill-platform.storage.switch.synthetic-poc", "true")
                .withProperty("skill-platform.storage.switch.allowed-instances", "minio,cos-public");
        environment.setActiveProfiles("prod");
        var settings = StorageSettings.read(environment);
        assertEquals("STORAGE_PUBLIC_COS_FORBIDDEN", assertThrows(StorageFailure.class,
                () -> settings.instance("cos-public")).getMessage());
    }

    private StorageMirror mirror(MemoryBackend source, MemoryBackend target) {
        return new StorageMirror(source, target, spool, Duration.ofMinutes(1), () -> {});
    }

    private static final class MemoryBackend implements StorageBackend {
        private final Map<String, byte[]> objects = new HashMap<>();
        private final Map<String, Metadata> metadata = new HashMap<>();
        private boolean corrupt;

        void seed(String key, String value, String type) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            objects.put(key, bytes);
            metadata.put(key, new Metadata(bytes.length, type, null, Map.of("Cache-Control", "no-store"), Map.of()));
        }

        String text(String key) {
            return new String(objects.get(key), StandardCharsets.UTF_8);
        }

        public Set<String> keys() {
            return new HashSet<>(objects.keySet());
        }

        public Optional<Metadata> head(String key) {
            return Optional.ofNullable(metadata.get(key));
        }

        public InputStream open(String key, Long offset, Long length) {
            return new ByteArrayInputStream(objects.get(key));
        }

        public void put(String key, InputStream content, Metadata value) throws IOException {
            byte[] bytes = content.readAllBytes();
            if (corrupt) {
                bytes[0] ^= 1;
            }
            objects.put(key, bytes);
            metadata.put(key, value);
        }

        public void delete(String key) {
            objects.remove(key);
            metadata.remove(key);
        }

        public void verifyAccess(boolean create) {}
        public void close() {}
    }
}
