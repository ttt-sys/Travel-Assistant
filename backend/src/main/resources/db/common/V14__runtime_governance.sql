-- 不含密钥或服务地址；版本追加写，回滚创建新版本，历史任务引用不改变。
CREATE TABLE runtime_revision (
 organization_id VARCHAR(36) NOT NULL,
 revision INT NOT NULL,
 config_json LONGTEXT NOT NULL,
 author_id VARCHAR(36),
 reason VARCHAR(200) NOT NULL,
 created_at_ms BIGINT NOT NULL,
 PRIMARY KEY (organization_id,revision),
 FOREIGN KEY (organization_id) REFERENCES organization(id)
);
INSERT INTO runtime_revision SELECT id,0,
 '{"planning":{"perUser":50,"perOrganization":200},"coordination":{"perUser":50,"perOrganization":200},"analysis":{"perUser":5,"perOrganization":50},"remoteExpense":{"perUser":3,"perOrganization":50},"dailyBudgetCents":0,"pricedModel":"","inputCentsPerMillion":0,"outputCentsPerMillion":0,"maxOutputTokens":1024}',
 NULL,'初始配置',0 FROM organization;
CREATE TABLE runtime_head (
 organization_id VARCHAR(36) PRIMARY KEY,
 revision INT NOT NULL,
 FOREIGN KEY (organization_id) REFERENCES organization(id)
);
INSERT INTO runtime_head SELECT id,0 FROM organization;
-- 每种任务独立准入锁；锁内只进行数据库操作，不等待工具或网络。
CREATE TABLE runtime_gate (
 organization_id VARCHAR(36) NOT NULL,
 kind VARCHAR(30) NOT NULL,
 PRIMARY KEY (organization_id,kind),
 FOREIGN KEY (organization_id) REFERENCES organization(id)
);
INSERT INTO runtime_gate SELECT id,'PLANNING' FROM organization;
INSERT INTO runtime_gate SELECT id,'COORDINATION' FROM organization;
INSERT INTO runtime_gate SELECT id,'ANALYSIS' FROM organization;
INSERT INTO runtime_gate SELECT id,'REMOTE_EXPENSE' FROM organization;
INSERT INTO runtime_gate SELECT id,'MODEL' FROM organization;
CREATE TABLE runtime_admission (
 id VARCHAR(36) PRIMARY KEY,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 kind VARCHAR(30) NOT NULL,
 run_id VARCHAR(36) NOT NULL,
 resource_id VARCHAR(36) NOT NULL,
 trace_id VARCHAR(36) NOT NULL,
 config_revision INT NOT NULL,
 admitted_at_ms BIGINT NOT NULL,
 FOREIGN KEY (organization_id,owner_id) REFERENCES app_user(organization_id,id)
);
CREATE INDEX idx_admission_org ON runtime_admission(organization_id,admitted_at_ms);
CREATE TABLE model_charge (
 id VARCHAR(36) PRIMARY KEY,
 organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL,
 resource_id VARCHAR(36) NOT NULL,
 operation VARCHAR(40) NOT NULL,
 trace_id VARCHAR(36) NOT NULL,
 config_revision INT NOT NULL,
 budget_day VARCHAR(10) NOT NULL,
 reserved_cents BIGINT NOT NULL,
 charged_cents BIGINT,
 prompt_tokens BIGINT,
 completion_tokens BIGINT,
 status VARCHAR(20) NOT NULL,
 error_code VARCHAR(60),
 created_at_ms BIGINT NOT NULL,
 elapsed_ms BIGINT,
 FOREIGN KEY (organization_id,owner_id) REFERENCES app_user(organization_id,id)
);
CREATE INDEX idx_model_daily ON model_charge(organization_id,budget_day);
