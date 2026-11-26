-- 时间戳均为 UTC 毫秒；租约只协调执行，业务写入仍由版本号与原子回执保护。
CREATE TABLE agent_run (
    id VARCHAR(36) PRIMARY KEY,
    organization_id VARCHAR(36) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    trip_id VARCHAR(36) NOT NULL,
    trip_version INT NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    status VARCHAR(20) NOT NULL,
    lease_token VARCHAR(36),
    lease_until_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, owner_id, request_id),
    UNIQUE (organization_id, trip_id, trip_version),
    FOREIGN KEY (organization_id, owner_id) REFERENCES app_user(organization_id, id),
    FOREIGN KEY (organization_id, trip_id) REFERENCES travel_application(organization_id, id)
);
CREATE INDEX idx_agent_dispatch ON agent_run(status, lease_until_ms, updated_at_ms);
CREATE INDEX idx_agent_trip ON agent_run(organization_id, owner_id, trip_id, updated_at_ms);
CREATE TABLE agent_request_key (
    organization_id VARCHAR(36) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (organization_id, owner_id, request_id),
    FOREIGN KEY (organization_id, run_id) REFERENCES agent_run(organization_id, id)
);
CREATE TABLE agent_step (
    organization_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    sequence_no INT NOT NULL,
    tool_name VARCHAR(40) NOT NULL,
    status VARCHAR(20) NOT NULL,
    arguments_json LONGTEXT NOT NULL,
    result_json LONGTEXT,
    snapshot_json LONGTEXT NOT NULL,
    PRIMARY KEY (organization_id, run_id, sequence_no),
    FOREIGN KEY (organization_id, run_id) REFERENCES agent_run(organization_id, id)
);
CREATE TABLE agent_event (
    organization_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    sequence_no INT NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    PRIMARY KEY (organization_id, run_id, sequence_no),
    FOREIGN KEY (organization_id, run_id) REFERENCES agent_run(organization_id, id)
);
-- 本地保存候选方案与此回执同事务提交；恢复先检查回执，不再次执行副作用。
CREATE TABLE agent_effect (
    organization_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    operation VARCHAR(30) NOT NULL,
    trip_version INT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (organization_id, run_id, operation),
    FOREIGN KEY (organization_id, run_id) REFERENCES agent_run(organization_id, id)
);
