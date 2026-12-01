package com.company.skillplatform.storage.infrastructure;

import com.company.skillplatform.common.application.BusinessException;
import com.company.skillplatform.storage.domain.ObjectStoragePort;
import java.io.InputStream;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

final class ActiveObjectStorageAdapter implements ObjectStoragePort {
    private static final Logger log = LoggerFactory.getLogger(ActiveObjectStorageAdapter.class);
    private final StorageBackend backend;
    private final StorageRuntimeLock lock;

    ActiveObjectStorageAdapter(StorageBackend backend, StorageRuntimeLock lock) {
        this.backend = backend;
        this.lock = lock;
    }

    public void put(String key, InputStream content, long size, String contentType) {
        call(true, () -> {
            backend.put(key, content, new StorageBackend.Metadata(size, contentType, null, Map.of(), Map.of()));
            return null;
        });
    }

    public InputStream get(String key) {
        return call(false, () -> backend.open(key, null, null));
    }

    public InputStream get(String key, long offset, long length) {
        return call(false, () -> {
            if (offset < 0 || length < 0) {
                throw new IllegalArgumentException("Invalid range");
            }
            if (length == 0) {
                return InputStream.nullInputStream();
            }
            Math.addExact(offset, length - 1);
            return backend.open(key, offset, length);
        });
    }

    public StorageObjectMetadata stat(String key) {
        return call(false, () -> backend.head(key)
                .map(value -> new StorageObjectMetadata(value.size(), value.type(), value.etag()))
                .orElseThrow(() -> new StorageFailure("STORAGE_OBJECT_MISSING")));
    }

    public boolean exists(String key) {
        return call(false, () -> backend.head(key).isPresent());
    }

    public void delete(String key) {
        call(true, () -> {
            backend.delete(key);
            return null;
        });
    }

    private <T> T call(boolean write, java.util.concurrent.Callable<T> operation) {
        String code = write ? "STORAGE_WRITE_FAILED" : "STORAGE_READ_FAILED";
        try {
            lock.check();
            return operation.call();
        } catch (Exception e) {
            log.warn("[Yanshu][Storage] {}", StorageFailure.from(code, e).getMessage());
            throw new BusinessException(code, "Object storage operation failed", HttpStatus.BAD_GATEWAY);
        }
    }
}
