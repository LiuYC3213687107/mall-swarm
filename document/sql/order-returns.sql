-- Apply once after order-cancellation.sql. Leave uncertain legacy ownership NULL.
ALTER TABLE oms_order_return_apply
 ADD member_id BIGINT, ADD order_item_id BIGINT, ADD product_sku_id BIGINT,
 ADD apply_sn CHAR(32) UNIQUE, ADD operation_id CHAR(36) UNIQUE,
 ADD apply_source VARCHAR(16), ADD request_digest CHAR(64), ADD estimated_amount DECIMAL(14,2),
 ADD reason_id BIGINT, ADD version BIGINT NOT NULL DEFAULT 0, ADD archived TINYINT NOT NULL DEFAULT 0,
 ADD public_reason VARCHAR(100),
 ADD active_line BIGINT GENERATED ALWAYS AS (CASE WHEN status IN (0,1) THEN order_item_id END) STORED,
 ADD UNIQUE KEY one_active_return(active_line),
 ADD INDEX member_returns(member_id,create_time,id), ADD INDEX return_lines(order_id,order_item_id,status);
ALTER TABLE oms_order_return_reason ADD needs_proof TINYINT NOT NULL DEFAULT 0,
 ADD needs_description TINYINT NOT NULL DEFAULT 0;
CREATE TABLE oms_return_apply_history(
 id BIGINT PRIMARY KEY AUTO_INCREMENT,apply_id BIGINT NOT NULL,prior_status INT,new_status INT NOT NULL,
 actor VARCHAR(80) NOT NULL,event_type VARCHAR(16) NOT NULL,created_at DATETIME(3) NOT NULL,
 INDEX by_application(apply_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE oms_return_apply_draft(
 ref CHAR(64) PRIMARY KEY, member_id BIGINT NOT NULL,order_item_id BIGINT NOT NULL,
 binding CHAR(64) NOT NULL,version BIGINT NOT NULL,contact VARCHAR(80) NOT NULL,
 phone VARCHAR(20) NOT NULL,details VARCHAR(500),objects VARCHAR(1000) NOT NULL,
 expires_at DATETIME(3) NOT NULL, consumed_at DATETIME(3),
 INDEX expiry(consumed_at,expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE oms_return_operation(
 operation_id CHAR(36) PRIMARY KEY,member_id BIGINT NOT NULL,order_item_id BIGINT NOT NULL,
 source VARCHAR(16) NOT NULL,request_digest CHAR(64) NOT NULL,apply_id BIGINT UNIQUE NOT NULL,
 completed_at DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- Review ambiguous history before enabling writes. Never match on username alone.
SELECT order_id, COUNT(*) AS unresolved FROM oms_order_return_apply
 WHERE member_id IS NULL OR order_item_id IS NULL GROUP BY order_id;
