-- 远程辅助服务独立存储，不持有核心差旅数据库凭据。
CREATE TABLE remote_expense_task (
 id VARCHAR(36) PRIMARY KEY,
 context_id VARCHAR(36) NOT NULL,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 message_id VARCHAR(36) NOT NULL,
 input_json CLOB NOT NULL,
 input_hash VARCHAR(64) NOT NULL,
 state VARCHAR(20) NOT NULL,
 result_json CLOB,
 created_at_ms BIGINT NOT NULL,
 updated_at_ms BIGINT NOT NULL,
 lease_until_ms BIGINT NOT NULL,
 UNIQUE(organization_id,owner_id,message_id)
);
CREATE INDEX idx_remote_due ON remote_expense_task(state,created_at_ms);
