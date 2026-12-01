package com.company.skillplatform.storage.infrastructure;

import io.minio.*;
import io.minio.errors.ErrorResponseException;
import java.io.InputStream;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

final class MinioStorageBackend implements StorageBackend {
    private static final String[] HEADERS = {
        "Content-Encoding", "Content-Disposition", "Cache-Control", "Content-Language", "Expires"
    };
    private final MinioClient client;
    private final String bucket;

    MinioStorageBackend(String endpoint, String access, String secret, String bucket) {
        this.client = MinioClient.builder().endpoint(endpoint).credentials(access, secret).build();
        this.client.setTimeout(5000, 60000, 60000);
        this.bucket = bucket;
    }

    public Iterable<String> keys() {
        return () -> new Iterator<>() {
            private final Iterator<Result<io.minio.messages.Item>> results = client.listObjects(
                    ListObjectsArgs.builder().bucket(bucket).recursive(true).build()).iterator();

            public boolean hasNext() {
                return results.hasNext();
            }

            public String next() {
                try {
                    return results.next().get().objectName();
                } catch (Exception e) {
                    throw StorageFailure.from("STORAGE_LIST_FAILED", e);
                }
            }
        };
    }

    public Optional<Metadata> head(String key) throws Exception {
        try {
            var stat = client.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build());
            Map<String, String> headers = new LinkedHashMap<>();
            for (String header : HEADERS) {
                String value = stat.headers().get(header);
                if (value != null) {
                    headers.put(header, value);
                }
            }
            return Optional.of(new Metadata(stat.size(), stat.contentType(), stat.etag(), headers, stat.userMetadata()));
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code()) || "NoSuchObject".equals(e.errorResponse().code())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    public InputStream open(String key, Long offset, Long length) throws Exception {
        var request = GetObjectArgs.builder().bucket(bucket).object(key);
        if (offset != null) {
            request.offset(offset).length(length);
        }
        return client.getObject(request.build());
    }

    public void put(String key, InputStream content, Metadata metadata) throws Exception {
        client.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(content, metadata.size(), -1)
                .contentType(metadata.type()).headers(metadata.headers()).userMetadata(metadata.user()).build());
    }

    public void delete(String key) throws Exception {
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
    }

    public void verifyAccess(boolean create) throws Exception {
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            if (!create) {
                throw new StorageFailure("STORAGE_BUCKET_MISSING");
            }
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        }
    }

    public void close() throws Exception {
        client.close();
    }
}
