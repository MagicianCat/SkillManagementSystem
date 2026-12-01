package com.company.skillplatform.storage.infrastructure;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

final class StorageReferences {
    private static final String[] LIVE = {
        "SELECT source_object_key, source_sha256 FROM skill_version WHERE source_object_key <> 'pending'",
        "SELECT object_key, sha256 FROM skill_source_revision WHERE object_key <> 'pending'",
        "SELECT object_key, sha256 FROM skill_artifact",
        "SELECT object_key, sha256 FROM skill_bundle WHERE status = 'AVAILABLE'",
        "SELECT object_key, sha256 FROM external_resource_version",
        "SELECT object_key, sha256 FROM external_asdm_tool_asset WHERE status = 'READY'",
        "SELECT current_object_key, '' FROM skill_usage_conversation WHERE status = 'ACTIVE'",
        "SELECT conversation_chunk_object_key, '' FROM skill_usage_event WHERE conversation_status = 'STAGED'",
        // Snapshot hashes in the DB describe plaintext; the storage backend holds ciphertext.
        "SELECT f.snapshot_storage_key, '' FROM collab_asdm_package_file f JOIN collab_asdm_package p ON p.id=f.package_id WHERE p.package_status <> 'PUBLISHED'",
        "SELECT snapshot_storage_key, '' FROM collab_asdm_sync_file WHERE publish_status <> 'PUBLISHED'"
    };

    private StorageReferences() {}

    static Map<String, Set<String>> read(JdbcTemplate jdbc) {
        Map<String, Set<String>> result = new HashMap<>();
        for (String query : LIVE) {
            jdbc.query(query, row -> {
                String key = row.getString(1);
                if (key != null && !key.isBlank()) {
                    String hash = row.getString(2);
                    result.computeIfAbsent(key, ignored -> new HashSet<>()).add(hash == null ? "" : hash);
                }
                if (result.size() > 100_000) {
                    throw new StorageFailure("STORAGE_REFERENCE_LIMIT");
                }
            });
        }
        return result;
    }
}
