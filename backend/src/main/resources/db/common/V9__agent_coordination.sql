-- 协作任务的输入/结果快照与节点关系同事务写入；时间为 UTC 毫秒，费用为人民币分。
CREATE TABLE coordination_run (
    id VARCHAR(36) PRIMARY KEY,
    organization_id VARCHAR(36) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    source_trip_id VARCHAR(36) NOT NULL,
    parent_run_id VARCHAR(36),
    request_id VARCHAR(36) NOT NULL,
    status VARCHAR(32) NOT NULL,
    revision INT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, owner_id, request_id),
    FOREIGN KEY (organization_id, owner_id) REFERENCES app_user(organization_id, id),
    FOREIGN KEY (organization_id, source_trip_id) REFERENCES travel_application(organization_id, id),
    FOREIGN KEY (organization_id, parent_run_id) REFERENCES coordination_run(organization_id, id)
);
CREATE INDEX idx_coordination_dispatch ON coordination_run(status, updated_at_ms);
CREATE INDEX idx_coordination_trip ON coordination_run(organization_id, owner_id, source_trip_id, updated_at_ms);
CREATE TABLE coordination_node (
    organization_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    id VARCHAR(36) NOT NULL,
    parent_id VARCHAR(36),
    agent_kind VARCHAR(32) NOT NULL,
    sequence_no INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    planner_run_id VARCHAR(36),
    snapshot_json LONGTEXT NOT NULL,
    PRIMARY KEY (organization_id, id),
    UNIQUE (organization_id, run_id, sequence_no),
    FOREIGN KEY (organization_id, run_id) REFERENCES coordination_run(organization_id, id),
    FOREIGN KEY (organization_id, parent_id) REFERENCES coordination_node(organization_id, id),
    FOREIGN KEY (organization_id, planner_run_id) REFERENCES agent_run(organization_id, id)
);
