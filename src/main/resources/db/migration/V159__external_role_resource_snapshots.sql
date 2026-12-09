ALTER TABLE external_role_resource
  ADD status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  ADD last_seen_snapshot_id BIGINT NULL,
  ADD last_seen_at DATETIME(3) NULL,
  ADD inactive_at DATETIME(3) NULL,
  ADD KEY ix_external_role_resource_resource_status(resource_id,status,role_id);
ALTER TABLE external_role ADD resource_snapshot_generation BIGINT NOT NULL DEFAULT 0;
ALTER TABLE external_resource ADD availability_status VARCHAR(16) NOT NULL DEFAULT 'INACTIVE';
ALTER TABLE skill ADD external_source_active BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE wiki_document ADD external_platform_active BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE external_role_resource_snapshot (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  role_id BIGINT NOT NULL,
  generation BIGINT NOT NULL,
  request_id VARCHAR(128) NOT NULL,
  batch_request_id BIGINT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'RECEIVING',
  expected_count INT NOT NULL,
  success_count INT NOT NULL DEFAULT 0,
  failure_count INT NOT NULL DEFAULT 0,
  added_count INT NOT NULL DEFAULT 0,
  reactivated_count INT NOT NULL DEFAULT 0,
  inactivated_count INT NOT NULL DEFAULT 0,
  unchanged_count INT NOT NULL DEFAULT 0,
  started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  completed_at DATETIME(3) NULL,
  applied_at DATETIME(3) NULL,
  summary_json JSON NULL,
  UNIQUE KEY uk_role_snapshot_generation(role_id,generation),
  KEY ix_role_snapshot_status(status,started_at),
  KEY ix_role_snapshot_batch(batch_request_id),
  FOREIGN KEY (role_id) REFERENCES external_role(id)
);
CREATE TABLE external_role_resource_snapshot_item (
  snapshot_id BIGINT NOT NULL,
  ordinal INT NOT NULL,
  external_resource_id VARCHAR(255) NULL,
  resource_id BIGINT NULL,
  resource_type VARCHAR(16) NULL,
  version_id BIGINT NULL,
  receive_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
  error_code VARCHAR(128) NULL,
  error_message VARCHAR(2048) NULL,
  PRIMARY KEY(snapshot_id,ordinal),
  FOREIGN KEY (snapshot_id) REFERENCES external_role_resource_snapshot(id)
);
CREATE TABLE external_role_membership_republish_job (
  resource_id BIGINT PRIMARY KEY,
  republish_document BOOLEAN NOT NULL DEFAULT FALSE,
  scheduled_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(255) NULL,
  KEY ix_external_membership_schedule(scheduled_at,resource_id),
  FOREIGN KEY (resource_id) REFERENCES external_resource(id)
);
UPDATE external_resource r SET availability_status='ACTIVE' WHERE EXISTS (
  SELECT 1 FROM external_role_resource rr JOIN external_role er ON er.id=rr.role_id
  WHERE rr.resource_id=r.id AND rr.status='ACTIVE' AND er.status='ACTIVE'
);
UPDATE skill s SET external_source_active=EXISTS (
  SELECT 1 FROM external_import_record i JOIN external_resource_version v ON v.id=i.resource_version_id
  JOIN external_resource r ON r.id=v.resource_id
  WHERE i.target_type='SKILL' AND i.result='SUCCESS' AND i.target_id=s.id
    AND r.resource_type='SKILL' AND r.availability_status='ACTIVE'
) WHERE EXISTS (SELECT 1 FROM external_import_record i WHERE i.target_type='SKILL' AND i.result='SUCCESS' AND i.target_id=s.id);
UPDATE wiki_document d SET external_platform_active=EXISTS (
  SELECT 1 FROM external_import_record i JOIN external_resource_version v ON v.id=i.resource_version_id
  JOIN external_resource r ON r.id=v.resource_id
  LEFT JOIN external_publish_binding b ON b.resource_id=r.id AND b.target_type='WIKI' AND b.target_id=d.id
  WHERE i.target_type='WIKI' AND i.result='SUCCESS' AND i.target_id=d.id
    AND r.resource_type=v.resource_type AND r.availability_status='ACTIVE'
    AND (b.resource_id IS NULL OR b.sync_status='CURRENT')
) WHERE EXISTS (SELECT 1 FROM external_import_record i
  WHERE i.target_type='WIKI' AND i.result='SUCCESS' AND i.target_id=d.id);

UPDATE wiki_document d SET external_platform_active=EXISTS (
  SELECT 1 FROM external_asdm_tool_asset a JOIN external_resource r ON r.id=a.resource_id
  WHERE a.wiki_document_id=d.id AND a.status='READY'
    AND r.resource_type='ASDM-TOOL' AND r.availability_status='ACTIVE'
) WHERE EXISTS (SELECT 1 FROM external_asdm_tool_asset a WHERE a.wiki_document_id=d.id);

CREATE TABLE external_resource_version_label (
  resource_id BIGINT NOT NULL,
  resource_type VARCHAR(16) NOT NULL,
  external_version VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
  version_id BIGINT NOT NULL,
  PRIMARY KEY(resource_id,resource_type,external_version),
  FOREIGN KEY (version_id) REFERENCES external_resource_version(id)
);
INSERT INTO external_resource_version_label(resource_id,resource_type,external_version,version_id)
SELECT resource_id,resource_type,external_version,MIN(id) FROM external_resource_version
WHERE external_version IS NOT NULL AND external_version<>''
GROUP BY resource_id,resource_type,external_version;

CREATE TABLE external_agent_bundle_scope (
  bundle_id BIGINT NOT NULL,
  role_id BIGINT NOT NULL,
  skill_id BIGINT NOT NULL,
  version_id BIGINT NOT NULL,
  knowledge_scope VARCHAR(32) NOT NULL,
  audience VARCHAR(16) NOT NULL,
  PRIMARY KEY(bundle_id,role_id,skill_id,version_id),
  FOREIGN KEY (bundle_id) REFERENCES skill_bundle(id) ON DELETE CASCADE
);
