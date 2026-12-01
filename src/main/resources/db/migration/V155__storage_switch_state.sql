CREATE TABLE storage_runtime_state (
    singleton_id TINYINT PRIMARY KEY,
    dataset_id VARCHAR(96) NOT NULL UNIQUE,
    active_instance_id VARCHAR(96) NOT NULL,
    active_fingerprint CHAR(64) NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    pending_run_id CHAR(36) NULL,
    updated_at DATETIME(3) NOT NULL
);

CREATE TABLE storage_instance_registry (
    dataset_id VARCHAR(96) NOT NULL,
    instance_id VARCHAR(96) NOT NULL,
    fingerprint CHAR(64) NOT NULL UNIQUE,
    ownership_status VARCHAR(24) NOT NULL,
    last_verified_generation BIGINT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (dataset_id, instance_id)
);

CREATE TABLE storage_switch_run (
    run_id CHAR(36) PRIMARY KEY,
    dataset_id VARCHAR(96) NOT NULL,
    source_instance_id VARCHAR(96) NOT NULL,
    source_fingerprint CHAR(64) NOT NULL,
    target_instance_id VARCHAR(96) NOT NULL,
    target_fingerprint CHAR(64) NOT NULL,
    source_generation BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL,
    phase VARCHAR(32) NOT NULL,
    source_count BIGINT NOT NULL DEFAULT 0,
    source_bytes BIGINT NOT NULL DEFAULT 0,
    copied_count BIGINT NOT NULL DEFAULT 0,
    skipped_count BIGINT NOT NULL DEFAULT 0,
    pruned_count BIGINT NOT NULL DEFAULT 0,
    verified_count BIGINT NOT NULL DEFAULT 0,
    error_summary VARCHAR(1024) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    INDEX idx_storage_run_dataset (dataset_id, created_at)
);
