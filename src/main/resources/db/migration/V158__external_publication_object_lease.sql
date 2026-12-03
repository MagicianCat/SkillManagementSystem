CREATE TABLE external_publication_object_lease (
    object_key VARCHAR(512) NOT NULL PRIMARY KEY,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY ix_external_publication_object_lease_age(created_at)
);
