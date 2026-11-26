ALTER TABLE travel_application ADD COLUMN meeting_location VARCHAR(200);
ALTER TABLE travel_application ADD COLUMN departure_period VARCHAR(20);
ALTER TABLE travel_application ADD COLUMN price_preference VARCHAR(20);

CREATE TABLE travel_conversation (
    id VARCHAR(36) PRIMARY KEY,
    organization_id VARCHAR(36) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    version INT NOT NULL,
    draft_json LONGTEXT NOT NULL,
    trip_id VARCHAR(36),
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    UNIQUE (organization_id, id),
    FOREIGN KEY (organization_id, owner_id) REFERENCES app_user(organization_id, id),
    FOREIGN KEY (organization_id, trip_id) REFERENCES travel_application(organization_id, id)
);
CREATE INDEX idx_conversation_owner ON travel_conversation(organization_id, owner_id, updated_at_ms);
CREATE TABLE conversation_turn (
    organization_id VARCHAR(36) NOT NULL,
    conversation_id VARCHAR(36) NOT NULL,
    sequence_no INT NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    input_hash VARCHAR(64) NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    PRIMARY KEY (organization_id, conversation_id, sequence_no),
    UNIQUE (organization_id, conversation_id, request_id),
    FOREIGN KEY (organization_id, conversation_id) REFERENCES travel_conversation(organization_id, id)
);
