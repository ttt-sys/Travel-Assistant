CREATE TABLE travel_fulfillment (
    id VARCHAR(36) PRIMARY KEY,
    organization_id VARCHAR(36) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    trip_id VARCHAR(36) NOT NULL,
    plan_revision INT NOT NULL,
    status VARCHAR(40) NOT NULL,
    next_attempt_ms BIGINT NOT NULL,
    lease_token VARCHAR(36),
    lease_until_ms BIGINT NOT NULL,
    snapshot_json TEXT NOT NULL,
    UNIQUE (organization_id, trip_id, plan_revision),
    FOREIGN KEY (organization_id, trip_id) REFERENCES travel_application(organization_id, id)
);
CREATE INDEX idx_fulfillment_dispatch ON travel_fulfillment(status, next_attempt_ms, lease_until_ms);

CREATE TABLE expense_attachment (
    id VARCHAR(36) PRIMARY KEY,
    organization_id VARCHAR(36) NOT NULL,
    trip_id VARCHAR(36) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    receipt_no VARCHAR(80) NOT NULL,
    file_name VARCHAR(160) NOT NULL,
    content_type VARCHAR(40) NOT NULL,
    size_bytes BIGINT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    FOREIGN KEY (organization_id, trip_id) REFERENCES travel_application(organization_id, id)
);
CREATE INDEX idx_attachment_trip ON expense_attachment(organization_id, trip_id);
CREATE TABLE expense_attachment_chunk (
    attachment_id VARCHAR(36) NOT NULL,
    chunk_no INT NOT NULL,
    content_base64 TEXT NOT NULL,
    PRIMARY KEY (attachment_id, chunk_no),
    FOREIGN KEY (attachment_id) REFERENCES expense_attachment(id)
);
