-- V1 保持不变；旧 trip/supplier_order/expense_receipt 只保留迁移前资料。
-- 一家公司对应一个隔离组织。新增时间点为 UTC epoch 毫秒，金额为人民币分。
CREATE TABLE organization (
 id VARCHAR(36) PRIMARY KEY, code VARCHAR(30) NOT NULL UNIQUE, name VARCHAR(100) NOT NULL
);
CREATE TABLE department (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL, name VARCHAR(100) NOT NULL,
 UNIQUE(organization_id,id), UNIQUE(organization_id,name),
 FOREIGN KEY(organization_id) REFERENCES organization(id)
);
INSERT INTO organization(id,code,name) VALUES('org-demo','demo','行知科技（演示组织）');
INSERT INTO organization(id,code,name) VALUES('org-partner','partner','远川科技（隔离演示）');
INSERT INTO department(id,organization_id,name) VALUES('dept-demo','org-demo','客户交付部');
INSERT INTO department(id,organization_id,name) VALUES('dept-partner','org-partner','业务拓展部');
ALTER TABLE app_user ADD COLUMN organization_id VARCHAR(36) NOT NULL DEFAULT 'org-demo';
ALTER TABLE app_user ADD COLUMN department_id VARCHAR(36) NOT NULL DEFAULT 'dept-demo';
ALTER TABLE app_user ADD CONSTRAINT uq_user_org UNIQUE(organization_id,id);
ALTER TABLE app_user ADD CONSTRAINT fk_user_department FOREIGN KEY(organization_id,department_id) REFERENCES department(organization_id,id);
CREATE TABLE travel_application (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL, department_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL, owner_name VARCHAR(60) NOT NULL,
 status VARCHAR(30) NOT NULL, version INT NOT NULL,
 created_at_ms BIGINT NOT NULL, updated_at_ms BIGINT NOT NULL,
 origin VARCHAR(20) NOT NULL, destination VARCHAR(20) NOT NULL,
 start_date DATE NOT NULL, end_date DATE NOT NULL, purpose VARCHAR(300) NOT NULL,
 budget_cents BIGINT NOT NULL, preferences VARCHAR(600),
 plan_revision INT NOT NULL, selected_plan_id VARCHAR(60), approved_plan_id VARCHAR(60),
 planning_json LONGTEXT,
 UNIQUE(organization_id,id),
 FOREIGN KEY(organization_id,owner_id) REFERENCES app_user(organization_id,id),
 FOREIGN KEY(organization_id,department_id) REFERENCES department(organization_id,id),
 CHECK(budget_cents >= 100), CHECK(version >= 0)
);
CREATE INDEX idx_application_owner ON travel_application(organization_id,owner_id,created_at_ms,id);
CREATE INDEX idx_application_department ON travel_application(organization_id,department_id,created_at_ms,id);
CREATE INDEX idx_application_status ON travel_application(organization_id,status,created_at_ms,id);
CREATE TABLE itinerary_plan (
 organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL,
 revision INT NOT NULL, plan_id VARCHAR(60) NOT NULL, position_no INT NOT NULL,
 total_cents BIGINT NOT NULL, compliant BOOLEAN NOT NULL, created_at_ms BIGINT NOT NULL,
 snapshot LONGTEXT NOT NULL,
 PRIMARY KEY(organization_id,trip_id,revision,plan_id),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
CREATE TABLE travel_booking (
 organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL,
 order_no VARCHAR(60), amount_cents BIGINT NOT NULL, status VARCHAR(30) NOT NULL, mode VARCHAR(30) NOT NULL,
 PRIMARY KEY(organization_id,trip_id),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
CREATE TABLE booking_supplier_order (
 organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL,
 order_no VARCHAR(60) NOT NULL, amount_cents BIGINT NOT NULL, created_at_ms BIGINT NOT NULL,
 PRIMARY KEY(organization_id,trip_id), UNIQUE(organization_id,order_no),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
CREATE TABLE expense_claim (
 organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL,
 total_cents BIGINT NOT NULL, PRIMARY KEY(organization_id,trip_id),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
CREATE TABLE expense_claim_line (
 organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL, line_no INT NOT NULL,
 receipt_no VARCHAR(80) NOT NULL, category VARCHAR(20) NOT NULL, expense_date DATE NOT NULL,
 amount_cents BIGINT NOT NULL, description VARCHAR(200) NOT NULL,
 PRIMARY KEY(organization_id,trip_id,line_no), UNIQUE(organization_id,receipt_no),
 FOREIGN KEY(organization_id,trip_id) REFERENCES expense_claim(organization_id,trip_id),
 CHECK(amount_cents > 0)
);
CREATE TABLE audit_event (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL,
 sequence_no INT NOT NULL, occurred_at_ms BIGINT NOT NULL, actor_id VARCHAR(36), actor_name VARCHAR(60) NOT NULL,
 action VARCHAR(60) NOT NULL, detail VARCHAR(1000) NOT NULL,
 UNIQUE(organization_id,trip_id,sequence_no),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id),
 FOREIGN KEY(organization_id,actor_id) REFERENCES app_user(organization_id,id)
);
CREATE TABLE approval_record (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL,
 stage VARCHAR(20) NOT NULL, approved BOOLEAN NOT NULL, note VARCHAR(300) NOT NULL,
 actor_id VARCHAR(36), actor_name VARCHAR(60) NOT NULL, decided_at_ms BIGINT NOT NULL,
 application_version INT, plan_revision INT,
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id),
 FOREIGN KEY(organization_id,actor_id) REFERENCES app_user(organization_id,id)
);
CREATE INDEX idx_approval_trip ON approval_record(organization_id,trip_id,decided_at_ms);
