-- Apply before deploying Portal/Admin. Legacy payment exposure is unknown.
ALTER TABLE oms_order
 ADD COLUMN version BIGINT NOT NULL DEFAULT 0,
 ADD COLUMN payment_guard VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
 ADD COLUMN close_reason VARCHAR(32), ADD COLUMN closed_at DATETIME(3),
 ADD COLUMN close_source VARCHAR(20), ADD COLUMN close_operation_id CHAR(36) UNIQUE;
CREATE TABLE oms_order_operation (
 operation_id CHAR(36) PRIMARY KEY, order_id BIGINT NOT NULL UNIQUE,
 member_id BIGINT NOT NULL, operation_source VARCHAR(20) NOT NULL,
 request_digest CHAR(64) NOT NULL, before_status INT NOT NULL, after_status INT NOT NULL,
 points_restored INT NOT NULL, coupon_effect VARCHAR(16) NOT NULL,
 units_released INT NOT NULL, completed_at DATETIME(3) NOT NULL
) ENGINE=InnoDB;
CREATE TABLE oms_order_points (
 order_id BIGINT NOT NULL, kind VARCHAR(10) NOT NULL, member_id BIGINT NOT NULL,
 delta INT NOT NULL, operation_id CHAR(36) UNIQUE, created_at DATETIME NOT NULL,
 cache_pending INT NOT NULL DEFAULT 1, PRIMARY KEY(order_id,kind), INDEX pending_cache(cache_pending,created_at)
) ENGINE=InnoDB;
CREATE TABLE oms_payment_review (
 order_id BIGINT PRIMARY KEY, detected_at DATETIME NOT NULL
) ENGINE=InnoDB;
-- Review only. Never infer points or channel status from discount amounts.
SELECT payment_guard,COUNT(*) AS pending,
 SUM(CASE WHEN integration_amount>0 AND use_integration IS NULL THEN 1 ELSE 0 END) AS missing_points,
 SUM(CASE WHEN coupon_id IS NOT NULL AND
 (SELECT COUNT(*) FROM sms_coupon_history h WHERE h.order_id=o.id AND h.member_id=o.member_id
 AND h.coupon_id=o.coupon_id AND h.use_status=1)<>1 THEN 1 ELSE 0 END) AS missing_coupon
 FROM oms_order o WHERE status=0 AND delete_status=0 GROUP BY payment_guard;
