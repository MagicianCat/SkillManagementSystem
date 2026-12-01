package com.company.skillplatform.storage.infrastructure;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Explicitly opt in with the credentials of the dedicated synthetic fixture buckets. */
@EnabledIfEnvironmentVariable(named = "STORAGE_LIVE_TEST", matches = "true")
class StorageBackendLiveTest {
    @Test
    void localMinio() throws Exception {
        String bucket = required("MINIO_BUCKET");
        assertTrue(bucket.startsWith("poc-"), "Use a dedicated POC bucket");
        try (var backend = new MinioStorageBackend("http://127.0.0.1:9000",
                System.getenv().getOrDefault("MINIO_ACCESS_KEY", "minioadmin"), required("MINIO_SECRET_KEY"), bucket)) {
            backend.verifyAccess(false);
            contract(backend);
        }
    }

    @Test
    void publicCos() throws Exception {
        try (var backend = new CosStorageBackend(required("COS_REGION"), required("COS_BUCKET"),
                required("COS_SECRET_ID"), required("COS_SECRET_KEY"), "https", null, null, 1)) {
            backend.verifyAccess(false);
            contract(backend);
            verifyMultiplePages(backend);
        }
    }

    private static void contract(StorageBackend backend) throws Exception {
        assertContract(backend, "poc/connectivity/" + UUID.randomUUID() + "/中文 +%.txt", "0123456789");
        assertContract(backend, "poc/connectivity/" + UUID.randomUUID() + "/folder/", "");
    }

    private static void assertContract(StorageBackend backend, String key, String value) throws Exception {
        assertTrue(backend.head(key).isEmpty());
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        var metadata = new StorageBackend.Metadata(bytes.length, "text/plain", null, Map.of(), Map.of());
        try {
            backend.put(key, new ByteArrayInputStream(bytes), metadata);
            assertTrue(metadata.matches(backend.head(key).orElseThrow()));
            try (var stream = backend.open(key, null, null)) {
                assertArrayEquals(bytes, stream.readAllBytes());
            }
            if (!value.isEmpty()) {
                try (var stream = backend.open(key, 2L, 4L)) {
                    assertArrayEquals("2345".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
                }
            }
            assertListed(backend, Set.of(key));
        } finally {
            backend.delete(key);
        }
        assertTrue(backend.head(key).isEmpty());
    }

    private static void verifyMultiplePages(StorageBackend backend) throws Exception {
        String prefix = "poc/connectivity/" + UUID.randomUUID() + "/";
        Set<String> expected = Set.of(prefix + "a +%.txt", prefix + "中文.txt");
        byte[] payload = {65};
        var metadata = new StorageBackend.Metadata(payload.length, "text/plain", null, Map.of(), Map.of());
        try {
            for (String key : expected) {
                backend.put(key, new ByteArrayInputStream(payload), metadata);
                assertTrue(backend.head(key).isPresent(), "Uploaded page fixture must be visible to HEAD");
            }
            assertListed(backend, expected);
        } finally {
            for (String key : expected) {
                backend.delete(key);
            }
        }
    }

    private static void assertListed(StorageBackend backend, Set<String> expected) throws Exception {
        Set<String> found = new HashSet<>();
        // Public COS can briefly omit a PUT from LIST even though HEAD already sees it.
        for (int attempt = 0; attempt < 10; attempt++) {
            found.clear();
            for (String key : backend.keys()) {
                if (expected.contains(key)) {
                    assertTrue(found.add(key), "Each object must occur once");
                }
            }
            if (found.equals(expected)) {
                return;
            }
            Thread.sleep(350);
        }
        assertEquals(expected, found);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertNotNull(value, name + " is required");
        assertFalse(value.isBlank(), name + " is required");
        return value;
    }
}
