-- 制度原文、索引、规则随版本保存；发布指针与组织锁保证检索不会读到半份索引。
CREATE TABLE policy_document (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL,
 title VARCHAR(100) NOT NULL, department_id VARCHAR(36),
 revision INT NOT NULL, latest_version INT NOT NULL, published_version INT,
 UNIQUE(organization_id,id),
 FOREIGN KEY(organization_id) REFERENCES organization(id),
 FOREIGN KEY(organization_id,department_id) REFERENCES department(organization_id,id)
);
CREATE TABLE policy_version (
 organization_id VARCHAR(36) NOT NULL, document_id VARCHAR(36) NOT NULL,
 version_no INT NOT NULL, file_name VARCHAR(160) NOT NULL,
 original_base64 LONGTEXT NOT NULL, content_hash VARCHAR(64) NOT NULL,
 effective_from DATE NOT NULL, effective_to DATE NOT NULL,
 rules_json TEXT NOT NULL, chunk_count INT NOT NULL, created_at_ms BIGINT NOT NULL,
 PRIMARY KEY(organization_id,document_id,version_no),
 FOREIGN KEY(organization_id,document_id) REFERENCES policy_document(organization_id,id)
);
CREATE TABLE policy_chunk (
 organization_id VARCHAR(36) NOT NULL, document_id VARCHAR(36) NOT NULL,
 version_no INT NOT NULL, paragraph_no INT NOT NULL,
 content TEXT NOT NULL, vector_json TEXT NOT NULL,
 PRIMARY KEY(organization_id,document_id,version_no,paragraph_no),
 FOREIGN KEY(organization_id,document_id,version_no)
 REFERENCES policy_version(organization_id,document_id,version_no)
);
CREATE TABLE policy_audit (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL,
 document_id VARCHAR(36) NOT NULL, actor_id VARCHAR(36) NOT NULL,
 action VARCHAR(30) NOT NULL, version_no INT NOT NULL, at_ms BIGINT NOT NULL,
 FOREIGN KEY(organization_id,document_id) REFERENCES policy_document(organization_id,id)
);
CREATE TABLE policy_answer (
 id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(36) NOT NULL, snapshot_json LONGTEXT NOT NULL, created_at_ms BIGINT NOT NULL,
 FOREIGN KEY(organization_id,owner_id) REFERENCES app_user(organization_id,id)
);
CREATE INDEX idx_policy_scope ON policy_document(organization_id,department_id);
CREATE INDEX idx_policy_answer_owner ON policy_answer(organization_id,owner_id,created_at_ms);
CREATE TABLE travel_policy_snapshot (
 organization_id VARCHAR(36) NOT NULL, trip_id VARCHAR(36) NOT NULL, plan_revision INT NOT NULL,
 evaluation_json LONGTEXT NOT NULL,
 PRIMARY KEY(organization_id,trip_id,plan_revision),
 FOREIGN KEY(organization_id,trip_id) REFERENCES travel_application(organization_id,id)
);
