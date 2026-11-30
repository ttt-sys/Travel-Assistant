-- 报表为只读分析快照，不参与审批或订单写入。小型产物与任务同事务保存，过期清空正文。
CREATE TABLE analysis_task (
 id VARCHAR(36) PRIMARY KEY,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 trip_id VARCHAR(36) NOT NULL,
 request_id VARCHAR(36) NOT NULL,
 trip_version INT NOT NULL,
 kind VARCHAR(32) NOT NULL,
 status VARCHAR(20) NOT NULL,
 attempt INT NOT NULL,
 execution_id VARCHAR(36),
 input_json LONGTEXT NOT NULL,
 report_json LONGTEXT,
 error_code VARCHAR(40),
 created_at_ms BIGINT NOT NULL,
 updated_at_ms BIGINT NOT NULL,
 lease_until_ms BIGINT NOT NULL,
 expires_at_ms BIGINT NOT NULL,
 UNIQUE (organization_id,owner_id,request_id),
 FOREIGN KEY (organization_id,owner_id) REFERENCES app_user(organization_id,id),
 FOREIGN KEY (organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
CREATE INDEX idx_analysis_dispatch ON analysis_task(status,created_at_ms);
CREATE INDEX idx_analysis_owner ON analysis_task(organization_id,owner_id,trip_id,created_at_ms);
