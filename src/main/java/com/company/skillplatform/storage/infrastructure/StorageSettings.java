package com.company.skillplatform.storage.infrastructure;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

record StorageSettings(String active, String source, String dataset, boolean newDataset,
                       String enrollTarget, boolean prune, boolean synthetic, String syntheticMinioBucket, boolean production,
                       Set<String> allowed, Duration deadline, Path spool, Map<String, Instance> instances) {
    record Instance(String provider, String cloud, String endpoint, String region, String bucket,
                    String endpointMode, String protocol, String bucketEndpoint, String serviceEndpoint,
                    String accessKey, String secretId, String secretKey) {
        boolean publicCloud() {
            return "cos".equals(provider) && "public".equals(cloud);
        }

        String fingerprint() {
            String address = "minio".equals(provider) ? normalizeEndpoint(endpoint)
                    : "custom".equals(endpointMode) ? protocol + "://" + host(bucketEndpoint)
                    : "https://" + bucket + ".cos." + region.toLowerCase(Locale.ROOT) + ".myqcloud.com";
            return sha(provider + "\n" + address + "\n" + bucket + "\nwhole-bucket");
        }

        boolean localMinio() {
            return "minio".equals(provider) && Set.of("localhost", "127.0.0.1", "[::1]")
                    .contains(URI.create(normalizeEndpoint(endpoint)).getHost());
        }

        StorageBackend open() {
            required(bucket);
            required(secretKey);
            if ("minio".equals(provider)) {
                return new MinioStorageBackend(normalizeEndpoint(endpoint), required(accessKey), secretKey, bucket);
            }
            String bucketHost = "custom".equals(endpointMode) ? host(bucketEndpoint) : null;
            String serviceHost = bucketHost == null ? null : host(serviceEndpoint);
            return new CosStorageBackend(required(region), bucket, required(secretId), secretKey,
                    required(protocol), bucketHost, serviceHost);
        }
    }

    static StorageSettings read(Environment environment) {
        Binder binder = Binder.get(environment);
        String prefix = "skill-platform.storage.";
        String switches = prefix + "switch.";
        String active = alias(environment.getProperty(prefix + "active-instance", "minio"));
        String source = alias(environment.getProperty(switches + "bootstrap-source", "minio"));
        var instances = new java.util.HashMap<>(binder.bind(prefix + "instances",
                Bindable.mapOf(String.class, Instance.class)).orElseGet(Map::of));
        Instance minio = binder.bind(prefix + "minio", Instance.class).orElseThrow(
                () -> new StorageFailure("STORAGE_CONFIG_INVALID"));
        instances.put("minio", new Instance("minio", null, minio.endpoint(), null, minio.bucket(),
                null, null, null, null, minio.accessKey(), null, minio.secretKey()));
        Duration deadline = binder.bind(switches + "deadline", Duration.class).orElse(Duration.ofMinutes(30));
        if (deadline.isZero() || deadline.isNegative() || deadline.compareTo(Duration.ofDays(1)) > 0) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        return new StorageSettings(active, source, environment.getProperty(switches + "dataset-id", ""),
                environment.getProperty(switches + "new-dataset", Boolean.class, false),
                environment.getProperty(switches + "enroll-target", ""),
                environment.getProperty(switches + "allow-target-prune", Boolean.class, false),
                environment.getProperty(switches + "synthetic-poc", Boolean.class, false),
                environment.getProperty(switches + "synthetic-minio-bucket", ""),
                environment.acceptsProfiles(Profiles.of("prod", "production"))
                        || "production".equals(environment.getProperty(switches + "deployment-environment")),
                binder.bind(switches + "allowed-instances", Bindable.setOf(String.class)).orElseGet(Set::of),
                deadline,
                Path.of(environment.getProperty(switches + "spool-dir", "./data/storage-sync")), instances);
    }

    Instance instance(String id) {
        if (!id.matches("[A-Za-z0-9_-]{1,96}")) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        Instance instance = instances.get(id);
        if (instance == null || !("minio".equals(instance.provider()) || "cos".equals(instance.provider()))) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        if (production && !allowed.contains(id)) {
            throw new StorageFailure("STORAGE_INSTANCE_NOT_ALLOWED");
        }
        if ("cos".equals(instance.provider())) {
            required(instance.region());
            if (instance.publicCloud()) {
                if (production || !synthetic || dataset.isBlank() || !"https".equals(instance.protocol())
                        || !"sdk-default".equals(instance.endpointMode())) {
                    throw new StorageFailure("STORAGE_PUBLIC_COS_FORBIDDEN");
                }
            } else if (!"tce".equals(instance.cloud()) || !"custom".equals(instance.endpointMode())
                    || !("https".equals(instance.protocol()) || (!production && "http".equals(instance.protocol())))) {
                throw new StorageFailure("STORAGE_CONFIG_INVALID");
            }
            if (production && "custom".equals(instance.endpointMode())
                    && publicCosHost(instance.bucketEndpoint())) {
                throw new StorageFailure("STORAGE_PUBLIC_COS_FORBIDDEN");
            }
        }
        required(instance.bucket());
        return instance;
    }

    private static String alias(String id) {
        return "cos".equals(id) ? "cos-public" : id;
    }

    static String sha(String value) {
        return HexFormat.of().formatHex(digest().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String normalizeEndpoint(String endpoint) {
        URI uri;
        try {
            uri = URI.create(required(endpoint));
        } catch (IllegalArgumentException e) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        String protocol = uri.getScheme();
        if (!("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol)) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        int port = uri.getPort();
        boolean defaultPort = port == -1 || ("http".equalsIgnoreCase(protocol) && port == 80)
                || ("https".equalsIgnoreCase(protocol) && port == 443);
        return protocol.toLowerCase(Locale.ROOT) + "://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (defaultPort ? "" : ":" + port);
    }

    private static boolean publicCosHost(String value) {
        String normalized = host(value);
        return normalized.equals("myqcloud.com") || normalized.endsWith(".myqcloud.com");
    }

    private static String host(String host) {
        if (!required(host).matches("[A-Za-z0-9][A-Za-z0-9.-]*")) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) {
            throw new StorageFailure("STORAGE_CONFIG_INVALID");
        }
        return value;
    }
}
