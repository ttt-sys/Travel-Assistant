CREATE TABLE app_user (
 id VARCHAR(36) PRIMARY KEY, username VARCHAR(40) NOT NULL UNIQUE,
 display_name VARCHAR(60) NOT NULL, role VARCHAR(20) NOT NULL, password_hash VARCHAR(100) NOT NULL
);
CREATE TABLE auth_session (
 token_hash VARCHAR(64) PRIMARY KEY, user_id VARCHAR(36) NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL, FOREIGN KEY(user_id) REFERENCES app_user(id)
);
CREATE TABLE trip (
 id VARCHAR(36) PRIMARY KEY, owner_id VARCHAR(36) NOT NULL, status VARCHAR(30) NOT NULL,
 version INT NOT NULL, created_at TIMESTAMP(6) NOT NULL, updated_at TIMESTAMP(6) NOT NULL,
 snapshot LONGTEXT NOT NULL, FOREIGN KEY(owner_id) REFERENCES app_user(id)
);
CREATE INDEX idx_trip_owner_created ON trip(owner_id,created_at);
CREATE INDEX idx_trip_status_created ON trip(status,created_at);
CREATE TABLE supplier_order (
 trip_id VARCHAR(36) PRIMARY KEY, order_no VARCHAR(60) NOT NULL UNIQUE,
 amount_cents BIGINT NOT NULL, created_at TIMESTAMP(6) NOT NULL,
 FOREIGN KEY(trip_id) REFERENCES trip(id)
);
CREATE TABLE expense_receipt (
 receipt_no VARCHAR(80) PRIMARY KEY, trip_id VARCHAR(36) NOT NULL,
 FOREIGN KEY(trip_id) REFERENCES trip(id)
);
