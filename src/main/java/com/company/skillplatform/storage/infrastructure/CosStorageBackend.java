package com.company.skillplatform.storage.infrastructure;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.BasicCOSCredentials;
import com.qcloud.cos.endpoint.EndpointBuilder;
import com.qcloud.cos.exception.CosServiceException;
import com.qcloud.cos.http.HttpProtocol;
import com.qcloud.cos.model.*;
import com.qcloud.cos.region.Region;
import java.io.InputStream;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

final class CosStorageBackend implements StorageBackend {
    private final COSClient client;
    private final String bucket;
    private final int pageSize;

    record ConfiguredEndpoint(String bucket, String bucketHost, String serviceHost) implements EndpointBuilder {
        public String buildGeneralApiEndpoint(String requestedBucket) {
            if (!bucket.equals(requestedBucket)) {
                throw new StorageFailure("STORAGE_CONFIG_INVALID");
            }
            return bucketHost;
        }

        public String buildGetServiceApiEndpoint() {
            return serviceHost;
        }
    }

    CosStorageBackend(String region, String bucket, String id, String secret, String protocol,
                      String bucketHost, String serviceHost) {
        this(region, bucket, id, secret, protocol, bucketHost, serviceHost, 1000);
    }

    CosStorageBackend(String region, String bucket, String id, String secret, String protocol,
                      String bucketHost, String serviceHost, int pageSize) {
        ClientConfig config = new ClientConfig(new Region(region));
        config.setHttpProtocol(HttpProtocol.valueOf(protocol));
        config.setConnectionTimeout(5000);
        config.setSocketTimeout(60000);
        config.setMaxErrorRetry(0);
        if (bucketHost != null) {
            config.setEndpointBuilder(new ConfiguredEndpoint(bucket, bucketHost, serviceHost));
        }
        this.bucket = bucket;
        this.pageSize = pageSize;
        this.client = new COSClient(new BasicCOSCredentials(id, secret), config);
    }

    public Iterable<String> keys() {
        return () -> new Iterator<>() {
            private Iterator<COSObjectSummary> page = Collections.emptyIterator();
            private String marker;
            private boolean more = true;

            public boolean hasNext() {
                while (!page.hasNext() && more) {
                    ListObjectsRequest request = new ListObjectsRequest();
                    request.setBucketName(bucket);
                    request.setMarker(marker);
                    request.setMaxKeys(pageSize);
                    ObjectListing listing = client.listObjects(request);
                    page = listing.getObjectSummaries().iterator();
                    more = listing.isTruncated();
                    String next = listing.getNextMarker();
                    if (more && (!page.hasNext() || next == null || next.isBlank() || next.equals(marker))) {
                        throw new StorageFailure("STORAGE_LIST_CURSOR_INVALID");
                    }
                    marker = next;
                }
                return page.hasNext();
            }

            public String next() {
                hasNext();
                return page.next().getKey();
            }
        };
    }

    public Optional<Metadata> head(String key) {
        try {
            ObjectMetadata metadata = client.getObjectMetadata(bucket, key);
            Map<String, String> headers = new LinkedHashMap<>();
            add(headers, "Content-Encoding", metadata.getContentEncoding());
            add(headers, "Content-Disposition", metadata.getContentDisposition());
            add(headers, "Cache-Control", metadata.getCacheControl());
            add(headers, "Content-Language", metadata.getContentLanguage());
            if (metadata.getHttpExpiresDate() != null) {
                throw new StorageFailure("STORAGE_METADATA_UNSUPPORTED");
            }
            return Optional.of(new Metadata(metadata.getContentLength(), metadata.getContentType(),
                    metadata.getETag(), headers, metadata.getUserMetadata()));
        } catch (CosServiceException e) {
            if (e.getStatusCode() == 404 && !"NoSuchBucket".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static void add(Map<String, String> headers, String name, String value) {
        if (value != null) {
            headers.put(name, value);
        }
    }

    public InputStream open(String key, Long offset, Long length) {
        GetObjectRequest request = new GetObjectRequest(bucket, key);
        if (offset != null) {
            request.setRange(offset, Math.addExact(offset, length - 1));
        }
        return client.getObject(request).getObjectContent();
    }

    public void put(String key, InputStream content, Metadata metadata) {
        ObjectMetadata request = new ObjectMetadata();
        request.setContentLength(metadata.size());
        request.setContentType(metadata.type());
        if (metadata.headers().containsKey("Expires")) {
            throw new StorageFailure("STORAGE_METADATA_UNSUPPORTED");
        }
        metadata.headers().forEach(request::setHeader);
        request.setUserMetadata(metadata.user());
        client.putObject(bucket, key, content, request);
    }

    public void delete(String key) {
        client.deleteObject(bucket, key);
    }

    public void verifyAccess(boolean create) {
        client.headBucket(new HeadBucketRequest(bucket));
    }

    public void close() {
        client.shutdown();
    }
}
