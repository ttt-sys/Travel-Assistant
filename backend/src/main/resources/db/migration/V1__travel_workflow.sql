CREATE TABLE app_user (
  id VARCHAR(36) PRIMARY KEY,
  username VARCHAR(40) NOT NULL UNIQUE,
  display_name VARCHAR(60) NOT NULL,
  role VARCHAR(20) NOT NULL,
  password_hash VARCHAR(100) NOT NULL
);
CREATE TABLE auth_session (
  token_hash VARCHAR(64) PRIMARY KEY,
  user_id VARCHAR(36) NOT NULL REFERENCES app_user(id),
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE TABLE trip (
  id VARCHAR(36) PRIMARY KEY,
  owner_id VARCHAR(36) NOT NULL REFERENCES app_user(id),
  status VARCHAR(30) NOT NULL,
  version INT NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
  snapshot CLOB NOT NULL
);
CREATE INDEX idx_trip_owner_created ON trip(owner_id, created_at);
CREATE INDEX idx_trip_status_created ON trip(status, created_at);
-- 供应商侧模拟数据独立落库，超时后依靠同一业务键查询，不重复出票。
CREATE TABLE supplier_order (
  trip_id VARCHAR(36) PRIMARY KEY REFERENCES trip(id),
  order_no VARCHAR(60) NOT NULL UNIQUE,
  amount_cents BIGINT NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE TABLE expense_receipt (
  receipt_no VARCHAR(80) PRIMARY KEY,
  trip_id VARCHAR(36) NOT NULL REFERENCES trip(id)
);
