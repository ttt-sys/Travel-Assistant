-- 发布内容与执行快照追加保存；不覆盖既有审批、行程或制度引用。
CREATE TABLE release_head (
 organization_id VARCHAR(36) PRIMARY KEY, revision INT NOT NULL,
 FOREIGN KEY(organization_id) REFERENCES organization(id)
);
INSERT INTO release_head SELECT id,0 FROM organization;
CREATE TABLE release_manifest (
 organization_id VARCHAR(36) NOT NULL, content_hash VARCHAR(64) NOT NULL,
 snapshot_json LONGTEXT NOT NULL,
 PRIMARY KEY(organization_id,content_hash),
 FOREIGN KEY(organization_id) REFERENCES organization(id)
);
CREATE TABLE assistant_release (
 organization_id VARCHAR(36) NOT NULL, revision INT NOT NULL,
 content_hash VARCHAR(64) NOT NULL, actor_id VARCHAR(36) NOT NULL,
 reason VARCHAR(200) NOT NULL, created_at_ms BIGINT NOT NULL,
 PRIMARY KEY(organization_id,revision),
 FOREIGN KEY(organization_id,content_hash) REFERENCES release_manifest(organization_id,content_hash)
);
CREATE TABLE release_binding (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL,
 kind VARCHAR(40) NOT NULL, run_id VARCHAR(36) NOT NULL, resource_id VARCHAR(36) NOT NULL,
 release_revision INT NOT NULL, content_hash VARCHAR(64) NOT NULL,
 drifted BOOLEAN NOT NULL, created_at_ms BIGINT NOT NULL,
 FOREIGN KEY(organization_id,content_hash) REFERENCES release_manifest(organization_id,content_hash)
);
CREATE INDEX idx_release_binding ON release_binding(organization_id,created_at_ms);
-- 历史任务没有可靠的首次执行时间，保留NULL；只对之后的实际认领记录时间。
ALTER TABLE analysis_task ADD COLUMN first_started_at_ms BIGINT;
ALTER TABLE remote_expense_run ADD COLUMN first_started_at_ms BIGINT;
