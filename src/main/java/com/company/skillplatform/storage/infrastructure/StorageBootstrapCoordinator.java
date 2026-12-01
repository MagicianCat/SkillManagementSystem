package com.company.skillplatform.storage.infrastructure;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class StorageBootstrapCoordinator {
    private static final Logger log = LoggerFactory.getLogger(StorageBootstrapCoordinator.class);
    private final StorageSettings settings;
    private final StorageRuntimeLock lock;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    record State(String dataset, String active, String fingerprint, long generation, String pending) {}
    record Pending(String target, String fingerprint) {}

    StorageBootstrapCoordinator(StorageSettings settings, StorageRuntimeLock lock) {
        this.settings = settings;
        this.lock = lock;
        this.jdbc = lock.jdbc();
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(lock.dataSource()));
    }

    State run() throws Exception {
        var target = settings.instance(settings.active());
        State state = state(false);
        if (state == null) {
            state = initialize();
        }
        if (!settings.dataset().isBlank() && !settings.dataset().equals(state.dataset())) {
            throw new StorageFailure("STORAGE_DATASET_MISMATCH");
        }
        var source = settings.instance(state.active());
        if (!state.fingerprint().equals(source.fingerprint())) {
            throw new StorageFailure("STORAGE_IDENTITY_MISMATCH");
        }
        if (state.active().equals(settings.active())) {
            try (StorageBackend backend = source.open()) {
                backend.verifyAccess(false);
                if (state.pending() != null) {
                    verifyReferences(backend, StorageReferences.read(jdbc));
                    cancel(state);
                }
            }
            log.info("[Yanshu][Storage] storage.bootstrap.ready instance={} generation={}", state.active(),
                    state.generation());
            return state(false);
        }
        if (source.fingerprint().equals(target.fingerprint())) {
            throw new StorageFailure("STORAGE_SOURCE_TARGET_NOT_DISTINCT");
        }
        if (source.publicCloud() || target.publicCloud()) {
            var peer = target.publicCloud() ? source : target;
            if (!"minio".equals(peer.provider()) && !peer.publicCloud()) {
                throw new StorageFailure("STORAGE_PUBLIC_COS_FORBIDDEN");
            }
            if ("minio".equals(peer.provider()) && (!peer.localMinio() || !(peer.bucket().startsWith("poc-")
                    || peer.bucket().equals(settings.syntheticMinioBucket())))) {
                throw new StorageFailure("STORAGE_PUBLIC_COS_FORBIDDEN");
            }
        }
        return switchTo(state, source, target);
    }

    private State initialize() throws Exception {
        String id = settings.source();
        if (settings.newDataset() && settings.dataset().isBlank()) {
            throw new StorageFailure("STORAGE_DATASET_REQUIRED");
        }
        if (!id.equals("minio") && !settings.newDataset()) {
            throw new StorageFailure("STORAGE_BOOTSTRAP_SOURCE_INVALID");
        }
        String dataset = settings.dataset().isBlank() ? UUID.randomUUID().toString() : settings.dataset();
        if (!dataset.matches("[A-Za-z0-9_-]{1,96}")) {
            throw new StorageFailure("STORAGE_DATASET_MISMATCH");
        }
        var source = settings.instance(id);
        Map<String, Set<String>> references = StorageReferences.read(jdbc);
        if (settings.newDataset() && !references.isEmpty()) {
            throw new StorageFailure("STORAGE_NEW_DATASET_NOT_EMPTY");
        }
        try (StorageBackend backend = source.open()) {
            // Preserve lazy bucket creation for the original MinIO configuration in an empty installation.
            backend.verifyAccess("minio".equals(source.provider()) && references.isEmpty());
            if (settings.newDataset() && backend.keys().iterator().hasNext()) {
                throw new StorageFailure("STORAGE_NEW_DATASET_NOT_EMPTY");
            }
            verifyReferences(backend, references);
        }
        lock.check();
        tx.executeWithoutResult(status -> {
            register(dataset, id, source.fingerprint(), "VERIFIED", 0L);
            jdbc.update("""
                    INSERT INTO storage_runtime_state
                    (singleton_id,dataset_id,active_instance_id,active_fingerprint,generation,updated_at)
                    VALUES (1,?,?,?,0,NOW(3))
                    """, dataset, id, source.fingerprint());
        });
        return state(false);
    }

    private State switchTo(State state, StorageSettings.Instance source, StorageSettings.Instance target)
            throws Exception {
        String run = UUID.randomUUID().toString();
        String targetId = settings.active();
        String fingerprint = target.fingerprint();
        if (state.pending() != null) {
            Pending pending = jdbc.queryForObject("""
                    SELECT target_instance_id,target_fingerprint FROM storage_switch_run WHERE run_id=?
                    """, (rs, row) -> new Pending(rs.getString(1), rs.getString(2)), state.pending());
            if (pending == null || !targetId.equals(pending.target()) || !fingerprint.equals(pending.fingerprint())) {
                throw new StorageFailure("STORAGE_PENDING_TARGET_MISMATCH");
            }
        }
        tx.executeWithoutResult(status -> {
            requireState(state);
            if (state.pending() != null) {
                jdbc.update("""
                        UPDATE storage_switch_run SET status='INTERRUPTED',updated_at=NOW(3)
                        WHERE run_id=? AND status='RUNNING'
                        """, state.pending());
            }
            jdbc.update("""
                    INSERT INTO storage_switch_run
                    (run_id,dataset_id,source_instance_id,source_fingerprint,target_instance_id,target_fingerprint,
                    source_generation,status,phase,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,?,'RUNNING','PREFLIGHT',NOW(3),NOW(3))
                    """, run, state.dataset(), state.active(), state.fingerprint(), targetId, fingerprint, state.generation());
            jdbc.update("UPDATE storage_runtime_state SET pending_run_id=?,updated_at=NOW(3) WHERE singleton_id=1", run);
        });
        long started = System.nanoTime();
        try {
            StorageMirror.Counts counts;
            try (StorageBackend from = source.open(); StorageBackend to = target.open()) {
                from.verifyAccess(false);
                to.verifyAccess(false);
                StorageMirror mirror = new StorageMirror(from, to, settings.spool(), settings.deadline(), lock::check);
                phase(run, "INVENTORY");
                Set<String> sourceKeys = mirror.inventory(from);
                Set<String> targetKeys = mirror.inventory(to);
                enroll(state.dataset(), targetId, fingerprint, targetKeys);
                counts = mirror.sync(sourceKeys, targetKeys, settings.prune(), StorageReferences.read(jdbc),
                        value -> phase(run, value));
            }
            lock.check();
            phase(run, "COMMIT");
            tx.executeWithoutResult(status -> {
                requireState(new State(state.dataset(), state.active(), state.fingerprint(), state.generation(), run));
                jdbc.update("""
                        UPDATE storage_runtime_state SET active_instance_id=?,active_fingerprint=?,
                        generation=generation+1,pending_run_id=NULL,updated_at=NOW(3) WHERE singleton_id=1
                        """, targetId, fingerprint);
                jdbc.update("""
                        UPDATE storage_instance_registry SET ownership_status='VERIFIED',last_verified_generation=?,
                        updated_at=NOW(3) WHERE dataset_id=? AND instance_id=?
                        """, state.generation() + 1, state.dataset(), targetId);
                jdbc.update("""
                        UPDATE storage_switch_run SET status='SUCCEEDED',source_count=?,source_bytes=?,copied_count=?,
                        skipped_count=?,pruned_count=?,verified_count=?,updated_at=NOW(3) WHERE run_id=?
                        """, counts.objects(), counts.bytes(), counts.copied(), counts.skipped(), counts.pruned(),
                        counts.objects(), run);
            });
            log.info("[Yanshu][StorageSwitch] storage.switch.committed run={} source={} target={} generation={} counts={} elapsedMs={}",
                    run, state.active(), targetId, state.generation() + 1, counts, (System.nanoTime() - started) / 1_000_000);
            return state(false);
        } catch (Exception e) {
            StorageFailure failure = StorageFailure.from("STORAGE_SWITCH_FAILED", e);
            try {
                State observed = state(false);
                if (observed != null && run.equals(observed.pending())) {
                    jdbc.update("""
                            UPDATE storage_switch_run SET status='FAILED',error_summary=?,updated_at=NOW(3)
                            WHERE run_id=? AND status='RUNNING'
                            """, failure.getMessage(), run);
                }
            } catch (RuntimeException ignored) {
                // An unknown commit outcome must be resolved from the next successful DB read.
            }
            log.error("[Yanshu][StorageSwitch] storage.switch.failed run={} error={}", run, failure.getMessage());
            throw failure;
        }
    }

    private void enroll(String dataset, String target, String fingerprint, Set<String> keys) {
        List<String> known = jdbc.queryForList("""
                SELECT fingerprint FROM storage_instance_registry WHERE dataset_id=? AND instance_id=?
                """, String.class, dataset, target);
        if (known.isEmpty()) {
            if (!keys.isEmpty() || !target.equals(settings.enrollTarget())) {
                throw new StorageFailure("STORAGE_OWNERSHIP_MISMATCH");
            }
            register(dataset, target, fingerprint, "ENROLLED", null);
        } else if (!fingerprint.equals(known.get(0))) {
            throw new StorageFailure("STORAGE_IDENTITY_MISMATCH");
        }
    }

    private void register(String dataset, String id, String fingerprint, String status, Long generation) {
        jdbc.update("""
                INSERT INTO storage_instance_registry
                (dataset_id,instance_id,fingerprint,ownership_status,last_verified_generation,updated_at)
                VALUES (?,?,?,?,?,NOW(3))
                """, dataset, id, fingerprint, status, generation);
    }

    private void cancel(State state) {
        tx.executeWithoutResult(status -> {
            requireState(state);
            jdbc.update("""
                    UPDATE storage_switch_run SET status='CANCELLED',updated_at=NOW(3) WHERE run_id=?
                    """, state.pending());
            jdbc.update("UPDATE storage_runtime_state SET pending_run_id=NULL,updated_at=NOW(3) WHERE singleton_id=1");
        });
    }

    private void phase(String run, String phase) {
        jdbc.update("UPDATE storage_switch_run SET phase=?,updated_at=NOW(3) WHERE run_id=?", phase, run);
        log.info("[Yanshu][StorageSwitch] run={} phase={}", run, phase);
    }

    private State state(boolean forUpdate) {
        return jdbc.query("""
                SELECT dataset_id,active_instance_id,active_fingerprint,generation,pending_run_id
                FROM storage_runtime_state WHERE singleton_id=1
                """ + (forUpdate ? " FOR UPDATE" : ""), (rs, row) -> new State(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getLong(4), rs.getString(5))).stream().findFirst().orElse(null);
    }

    private void requireState(State expected) {
        lock.check();
        if (!expected.equals(state(true))) {
            throw new StorageFailure("STORAGE_COMMIT_STATE_CHANGED");
        }
    }

    private static void verifyReferences(StorageBackend backend, Map<String, Set<String>> references) throws Exception {
        for (String key : references.keySet()) {
            if (backend.head(key).isEmpty()) {
                throw new StorageFailure("STORAGE_REFERENCE_MISSING");
            }
        }
    }
}
