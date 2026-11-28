-- 偏好不包含订单、日期、预算或授权。清空保留版本墓碑，防止旧页面复活已删除记忆。
CREATE TABLE travel_preference (
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 version INT NOT NULL,
 departure_period VARCHAR(20),
 price_preference VARCHAR(20),
 hotel_limit_cents BIGINT,
 PRIMARY KEY (organization_id, owner_id),
 FOREIGN KEY (organization_id, owner_id) REFERENCES app_user(organization_id,id)
);
-- Hook只存元数据，不保存提示词、工具参数、原文或凭据。
CREATE TABLE execution_hook (
 id VARCHAR(36) PRIMARY KEY,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 resource_id VARCHAR(36) NOT NULL,
 operation VARCHAR(80) NOT NULL,
 status VARCHAR(20) NOT NULL,
 started_at_ms BIGINT NOT NULL,
 elapsed_ms BIGINT,
 input_chars INT NOT NULL,
 context_chars INT NOT NULL,
 omitted_turns INT NOT NULL,
 prompt_tokens BIGINT,
 completion_tokens BIGINT,
 FOREIGN KEY (organization_id,owner_id) REFERENCES app_user(organization_id,id)
);
CREATE INDEX idx_hook_owner ON execution_hook(organization_id,owner_id,started_at_ms);
