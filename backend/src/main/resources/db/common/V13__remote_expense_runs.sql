-- 本地run绑定远程任务，主业务库仍为授权与财务事实来源。
CREATE TABLE remote_expense_run (
 id VARCHAR(36) PRIMARY KEY,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 owner_role VARCHAR(20) NOT NULL,
 trip_id VARCHAR(36) NOT NULL,
 trip_version INT NOT NULL,
 request_id VARCHAR(36) NOT NULL,
 status VARCHAR(24) NOT NULL,
 remote_task_id VARCHAR(36),
 remote_state VARCHAR(24),
 recovery_count INT NOT NULL,
 cancel_requested BOOLEAN NOT NULL,
 error_code VARCHAR(40),
 snapshot_json LONGTEXT NOT NULL,
 result_json LONGTEXT,
 revision INT NOT NULL,
 lease_until_ms BIGINT NOT NULL,
 deadline_at_ms BIGINT NOT NULL,
 next_poll_at_ms BIGINT NOT NULL,
 created_at_ms BIGINT NOT NULL,
 updated_at_ms BIGINT NOT NULL,
 UNIQUE(organization_id,owner_id,request_id),
 FOREIGN KEY(organization_id,owner_id) REFERENCES app_user(organization_id,id),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
CREATE INDEX idx_remote_expense_due ON remote_expense_run(status,next_poll_at_ms);
CREATE INDEX idx_remote_expense_owner ON remote_expense_run(organization_id,owner_id,trip_id,created_at_ms);
