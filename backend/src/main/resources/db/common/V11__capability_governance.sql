-- 能力开关是组织级配置，不授予调用者额外的业务权限。
CREATE TABLE capability_setting (
 organization_id VARCHAR(36) NOT NULL,
 capability_id VARCHAR(40) NOT NULL,
 enabled BOOLEAN NOT NULL,
 revision INT NOT NULL,
 PRIMARY KEY (organization_id,capability_id),
 FOREIGN KEY (organization_id) REFERENCES organization(id)
);
INSERT INTO capability_setting(organization_id,capability_id,enabled,revision)
 SELECT id,'skill.rail',TRUE,0 FROM organization;
INSERT INTO capability_setting(organization_id,capability_id,enabled,revision)
 SELECT id,'skill.flight',TRUE,0 FROM organization;
INSERT INTO capability_setting(organization_id,capability_id,enabled,revision)
 SELECT id,'skill.hotel',TRUE,0 FROM organization;
INSERT INTO capability_setting(organization_id,capability_id,enabled,revision)
 SELECT id,'skill.map',TRUE,0 FROM organization;
INSERT INTO capability_setting(organization_id,capability_id,enabled,revision)
 SELECT id,'mcp.weather',TRUE,0 FROM organization;
INSERT INTO capability_setting(organization_id,capability_id,enabled,revision)
 SELECT id,'mcp.policy',TRUE,0 FROM organization;
-- 调用只保存可信身份、能力标识及结果码，不保存查询原文、制度片段或服务凭据。
CREATE TABLE capability_call (
 id VARCHAR(36) PRIMARY KEY,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 trip_id VARCHAR(36),
 capability_id VARCHAR(40) NOT NULL,
 operation VARCHAR(60) NOT NULL,
 status VARCHAR(20) NOT NULL,
 error_code VARCHAR(60),
 started_at_ms BIGINT NOT NULL,
 elapsed_ms BIGINT,
 FOREIGN KEY (organization_id,owner_id) REFERENCES app_user(organization_id,id)
);
CREATE INDEX idx_capability_calls ON capability_call(organization_id,owner_id,started_at_ms);
