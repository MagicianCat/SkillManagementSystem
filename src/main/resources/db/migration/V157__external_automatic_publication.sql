ALTER TABLE external_resource ADD desired_generation BIGINT NOT NULL DEFAULT 0,
    ADD published_generation BIGINT NULL;
ALTER TABLE external_resource_version ADD resource_type VARCHAR(16) NULL;
UPDATE external_resource_version v JOIN external_resource r ON r.id=v.resource_id
SET v.resource_type=r.resource_type;
ALTER TABLE external_resource_version MODIFY resource_type VARCHAR(16) NOT NULL,
    ADD UNIQUE KEY uk_external_version_typed_hash (resource_id,resource_type,sha256),
    DROP INDEX uk_external_version_hash;
UPDATE external_resource SET desired_generation=1 WHERE current_version_id IS NOT NULL;

INSERT INTO iam_user(time_created,time_updated,identity_provider,external_user_id,username,display_name,status)
VALUES(NOW(3),NOW(3),'SYSTEM','EXTERNAL_RESOURCE_AUTOMATION','external_resource_automation','外部资源自动发布','ACTIVE');

CREATE TABLE external_auto_publish_gate (id INT PRIMARY KEY);
INSERT INTO external_auto_publish_gate VALUES (1),(2);
CREATE TABLE external_receive_rate (
    source_system VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    minute_bucket BIGINT NOT NULL, request_count INT NOT NULL,
    PRIMARY KEY(source_system,minute_bucket), KEY ix_external_receive_minute(minute_bucket)
);
CREATE TABLE external_auto_publish_job (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    resource_id BIGINT NOT NULL, version_id BIGINT NOT NULL, generation BIGINT NOT NULL,
    resource_type VARCHAR(16) NOT NULL, source_system VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    source_resource_id VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    trigger_role_id BIGINT NOT NULL, request_id VARCHAR(128) NOT NULL,
    snapshot_json JSON NOT NULL, status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    attempt_count INT NOT NULL DEFAULT 0, retry_epoch INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    lease_until DATETIME(3), lease_token BIGINT NOT NULL DEFAULT 0,
    total_count INT NOT NULL DEFAULT 0, success_count INT NOT NULL DEFAULT 0,
    failure_count INT NOT NULL DEFAULT 0, last_error_code VARCHAR(128), last_error_message VARCHAR(2048),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), started_at DATETIME(3), finished_at DATETIME(3),
    UNIQUE KEY uk_external_auto_generation(resource_id,generation),
    KEY ix_external_auto_schedule(status,next_attempt_at,id),
    KEY ix_external_auto_lease(status,lease_until),
    KEY ix_external_auto_metrics(status,resource_type,created_at),
    KEY ix_external_auto_source(source_system,status,created_at),
    CONSTRAINT fk_external_auto_resource FOREIGN KEY(resource_id) REFERENCES external_resource(id),
    CONSTRAINT fk_external_auto_version FOREIGN KEY(version_id) REFERENCES external_resource_version(id)
);
CREATE TABLE external_auto_publish_item (
    job_id BIGINT NOT NULL, item_key VARCHAR(520) COLLATE utf8mb4_bin NOT NULL,
    entry_path VARCHAR(512) COLLATE utf8mb4_bin, status VARCHAR(24) NOT NULL,
    target_id BIGINT, target_revision BIGINT, build_task_id BIGINT,
    error_code VARCHAR(128), error_message VARCHAR(2048),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(job_id,item_key),
    CONSTRAINT fk_external_auto_item_job FOREIGN KEY(job_id) REFERENCES external_auto_publish_job(id)
);
CREATE TABLE external_publish_binding (
    resource_id BIGINT NOT NULL, target_type VARCHAR(16) NOT NULL,
    item_key VARCHAR(520) COLLATE utf8mb4_bin NOT NULL, target_id BIGINT NOT NULL,
    last_success_generation BIGINT NOT NULL, last_published_digest CHAR(64) NOT NULL,
    last_published_target_revision BIGINT NOT NULL, sync_status VARCHAR(24) NOT NULL,
    PRIMARY KEY(resource_id,target_type,item_key), UNIQUE KEY uk_external_auto_target(target_type,target_id),
    CONSTRAINT fk_external_auto_binding_resource FOREIGN KEY(resource_id) REFERENCES external_resource(id)
);
ALTER TABLE external_import_record ADD auto_job_id BIGINT NULL, ADD generation BIGINT NULL,
    ADD KEY ix_external_import_auto_job(auto_job_id);

CREATE TABLE external_role_update_batch (
    id BIGINT AUTO_INCREMENT PRIMARY KEY, role_id BIGINT NOT NULL,
    source_system VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    external_role_id VARCHAR(255) NOT NULL, role_name VARCHAR(512) NOT NULL,
    role_status VARCHAR(16) NOT NULL, role_changed BOOLEAN NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    opened_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_admitted_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    sealed_at DATETIME(3), completed_at DATETIME(3), summary_json JSON,
    KEY ix_external_batch_role(role_id,status,id), KEY ix_external_batch_scan(status,id)
);
CREATE TABLE external_role_update_request (
    id BIGINT AUTO_INCREMENT PRIMARY KEY, batch_id BIGINT NOT NULL,
    request_id VARCHAR(128) NOT NULL, expires_at DATETIME(3) NOT NULL, completed_at DATETIME(3),
    KEY ix_external_batch_request(batch_id,completed_at),
    CONSTRAINT fk_external_batch_request FOREIGN KEY(batch_id) REFERENCES external_role_update_batch(id)
);
CREATE TABLE external_role_update_item (
    request_row_id BIGINT NOT NULL, ordinal INT NOT NULL, external_resource_id VARCHAR(255) COLLATE utf8mb4_bin,
    name VARCHAR(512), resource_type VARCHAR(16), previous_type VARCHAR(16), external_version VARCHAR(128),
    receive_status VARCHAR(24) NOT NULL DEFAULT 'PENDING', version_id BIGINT, job_id BIGINT,
    error_code VARCHAR(128), error_message VARCHAR(2048),
    PRIMARY KEY(request_row_id,ordinal), KEY ix_external_batch_job(job_id),
    CONSTRAINT fk_external_batch_item_request FOREIGN KEY(request_row_id) REFERENCES external_role_update_request(id)
);
ALTER TABLE external_role_card_event ADD update_batch_id BIGINT NULL,
    ADD UNIQUE KEY uk_external_role_update_card(update_batch_id),
    ADD send_lease_until DATETIME(3) NULL;

CREATE TABLE external_auto_publish_attempt (
    id BIGINT AUTO_INCREMENT PRIMARY KEY, job_id BIGINT NOT NULL, lease_token BIGINT,
    retry_epoch INT NOT NULL, operator_id BIGINT, status VARCHAR(24) NOT NULL,
    error_code VARCHAR(128), error_message VARCHAR(2048),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), finished_at DATETIME(3),
    UNIQUE KEY uk_external_auto_attempt(job_id,lease_token),
    CONSTRAINT fk_external_auto_attempt_job FOREIGN KEY(job_id) REFERENCES external_auto_publish_job(id)
);

INSERT INTO external_auto_publish_gate VALUES (3);
CREATE TABLE external_card_send_gate (id INT PRIMARY KEY, next_at DATETIME(3) NOT NULL);
INSERT INTO external_card_send_gate VALUES (1,NOW(3));
