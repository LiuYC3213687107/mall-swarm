-- Empty disposable schema only. The runner supplies a temporary BCrypt hash.
INSERT INTO ums_member(id,username,password,status) VALUES
(653001,'nova653a',@test_hash,1),(653002,'nova653b',@test_hash,1);
INSERT INTO oms_order(id,member_id,order_sn,create_time,status,delete_status,receiver_name,receiver_phone,total_amount,freight_amount,promotion_amount,coupon_amount,integration_amount,discount_amount,pay_amount,delivery_company,delivery_sn,delivery_time) VALUES
(65301,653001,'202601010000000021','2026-01-01 00:00:00',2,0,'PRIVATE-CANARY','13900000001',200,10,20,10,5,0,175,'顺丰','SF00008621','2026-01-02 12:00:00'),
(65302,653001,'202601310000000021','2026-01-31 23:59:59',1,0,'PRIVATE-CANARY','13900000001',300,0,0,0,0,0,300,NULL,NULL,NULL),
(65303,653001,'202602010000000003','2026-02-01 00:00:00',0,0,'PRIVATE-CANARY','13900000001',400,0,0,0,0,0,400,NULL,NULL,NULL),
(65304,653001,'202602010000000004','2026-02-01 00:00:00',4,1,'PRIVATE-CANARY','13900000001',500,0,0,0,0,0,500,NULL,NULL,NULL),
(65305,653002,'202602010000000005','2026-02-01 00:00:00',1,0,'PRIVATE-CANARY','13900000002',600,0,0,0,0,0,600,NULL,NULL,NULL),
(65306,653001,'202602010000000006','2026-02-01 00:00:00',3,0,'PRIVATE-CANARY','13900000001',700,0,0,0,0,0,650,NULL,NULL,NULL);
INSERT INTO oms_order_item(order_id,product_id,product_name,product_quantity,product_price) VALUES
(65301,37,'历史手机',1,100),(65301,40,'旧耳机',2,50),(65302,41,'茶杯',1,300),
(65303,42,'帽子',1,400),(65304,43,'已删除',1,500),(65305,44,'会员乙',1,600),(65306,45,'背包',1,700);
