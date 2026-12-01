package com.company.skillplatform.storage.infrastructure;

import java.io.InputStream;
import java.util.Map;
import java.util.Optional;

interface StorageBackend extends AutoCloseable {
    record Metadata(long size, String type, String etag, Map<String, String> headers, Map<String, String> user) {
        boolean matches(Metadata other) {
            return size == other.size && java.util.Objects.equals(type, other.type)
                    && headers.equals(other.headers) && user.equals(other.user);
        }
    }

    Iterable<String> keys() throws Exception;
    Optional<Metadata> head(String key) throws Exception;
    InputStream open(String key, Long offset, Long length) throws Exception;
    void put(String key, InputStream content, Metadata metadata) throws Exception;
    void delete(String key) throws Exception;
    void verifyAccess(boolean create) throws Exception;
    void close() throws Exception;
}
