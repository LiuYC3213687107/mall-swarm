package com.macro.mall.portal.service;

import static org.junit.jupiter.api.Assertions.*;

import com.macro.mall.transaction.OrderCloseService;
import com.macro.mall.transaction.OrderCloseService.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;

/** Disposable schema with mall.sql and order-cancellation.sql applied. */
@EnabledIfEnvironmentVariable(
        named = "NOVA_CANCEL_JDBC",
        matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/nova_cancel_test")
class OrderCloseTest {
    JdbcTemplate db;
    OrderCloseService service;
    TransactionTemplate tx;
    UUID op;
    Preview initial;

    // Synchronize all callers but bound physical connections to the disposable instance.
    static com.alibaba.druid.pool.DruidDataSource ds;

    @BeforeAll
    static void connect() {
        ds = new com.alibaba.druid.pool.DruidDataSource();
        ds.setUrl(System.getenv("NOVA_CANCEL_JDBC"));
        ds.setUsername(System.getenv("NOVA_CANCEL_USER"));
        ds.setPassword(System.getenv("NOVA_CANCEL_PASSWORD"));
        ds.setMaxActive(8);
        ds.setMaxWait(25000);
        ds.setTestWhileIdle(false);
    }

    @AfterAll
    static void disconnect() {
        if (ds != null) ds.close();
    }

    @BeforeEach
    void seed() {
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new OrderCloseService(db, e -> {});
        op = UUID.randomUUID();
        for (String table :
                List.of(
                        "oms_order_points",
                        "oms_order_item",
                        "oms_order_operate_history",
                        "oms_order_operation",
                        "oms_payment_review"))
            db.update("delete from " + table + " where order_id=654");
        for (String table :
                List.of(
                        "ums_member",
                        "oms_order",
                        "sms_coupon",
                        "sms_coupon_history",
                        "pms_sku_stock"))
            db.update("delete from " + table + " where id in (654,655)");
        db.update("insert into ums_member(id,integration) values(654,20)");
        db.update(
                "insert into"
                    + " oms_order(id,member_id,order_sn,create_time,status,delete_status,pay_amount,coupon_id,use_integration,payment_guard,receiver_name,receiver_phone)"
                    + " values(654,654,'654001',now(),0,0,18.45,654,9,'LOCAL','fixture','fixture')");
        db.update("insert into sms_coupon(id,end_time) values(654,now()+interval 1 day)");
        db.update(
                "insert into"
                        + " sms_coupon_history(id,member_id,coupon_id,use_status,order_id,order_sn)"
                        + " values(654,654,654,1,654,'654001'),(655,654,654,1,655,'655001')");
        db.update(
                "insert into pms_sku_stock(id,sku_code,stock,lock_stock)"
                        + " values(654,'t654',20,5),(655,'t655',12,2)");
        db.update(
                "insert into oms_order_item(order_id,product_sku_id,product_name,product_quantity)"
                        + " values(654,654,'a',2),(654,655,'b',2),(654,654,'a',3)");
        initial = preview();
        assertEquals("ELIGIBLE", initial.eligibility_code());
    }

    Preview preview() {
        return service.preview(654, 654, Reason.OTHER);
    }

    int value(String sql) {
        return db.queryForObject("select " + sql, Integer.class);
    }

    Receipt close(Source source) {
        return tx.execute(
                t ->
                        service.close(
                                654,
                                654L,
                                source,
                                Reason.OTHER,
                                source == Source.AGENT ? op : UUID.randomUUID(),
                                initial.business_version(),
                                initial.digest(),
                                "TEST"));
    }

    void unchanged() {
        assertEquals(0, value("status from oms_order where id=654"));
        assertEquals(5, value("lock_stock from pms_sku_stock where id=654"));
        assertEquals(1, value("use_status from sms_coupon_history where id=654"));
        assertEquals(20, value("integration from ums_member where id=654"));
        assertEquals(0, value("count(*) from oms_order_operation where order_id=654"));
    }

    void once() {
        assertEquals(4, value("status from oms_order where id=654"));
        assertEquals(1, value("version from oms_order where id=654"));
        assertEquals(1, value("count(*) from oms_order_operate_history where order_id=654"));
        assertEquals(1, value("count(*) from oms_order_operation where order_id=654"));
        assertEquals(1, value("count(*) from oms_order_points where order_id=654 and delta=9"));
        assertEquals(0, value("sum(lock_stock) from pms_sku_stock where id in (654,655)"));
        assertEquals(32, value("sum(stock) from pms_sku_stock where id in (654,655)"));
        assertEquals(1, value("use_status from sms_coupon_history where id=655"));
        assertEquals(0, value("use_status from sms_coupon_history where id=654"));
        assertEquals(29, value("integration from ums_member where id=654"));
    }

    @Test
    void ownership() {
        assertThrows(Invisible.class, () -> service.preview(654, 655, null));
        db.update("update oms_order set delete_status=1 where id=654");
        assertThrows(Invisible.class, this::preview);
        unchanged();
    }

    @Test
    void replay() {
        unchanged();
        var result = close(Source.AGENT);
        assertEquals("AGENT", result.source());
        assertEquals(op, result.operation());
        assertEquals(result, close(Source.AGENT));
        once();
        assertEquals("UNKNOWN", service.result(UUID.randomUUID(), initial.digest()).result());
        assertThrows(
                Conflict.class,
                () ->
                        service.close(
                                654, 654L, Source.AGENT, Reason.OTHER, op, 0L, "wrong", "TEST"));
    }

    @Test
    void paidAndShipped() {
        for (int state : List.of(1, 2, 3, 4, 5)) {
            db.update("update oms_order set status=? where id=654", state);
            assertEquals("ORDER_NOT_CANCELABLE", close(Source.AGENT).result());
            assertEquals(state, value("status from oms_order where id=654"));
            assertEquals(5, value("lock_stock from pms_sku_stock where id=654"));
        }
    }

    @Test
    void stale() {
        db.update("update oms_order set pay_amount=1 where id=654");
        assertEquals("STATE_CONFLICT", close(Source.AGENT).result());
        db.update("update oms_order set pay_amount=18.45,version=version+1 where id=654");
        assertEquals("STATE_CONFLICT", close(Source.AGENT).result());
        db.update("update oms_order set use_integration=null,integration_amount=2 where id=654");
        assertEquals("REVIEW", preview().eligibility_code());
        unchanged();
    }

    @Test
    void coupon() {
        db.update("update sms_coupon_history set order_id=null where id=654");
        assertEquals("REVIEW", preview().eligibility_code());
        db.update("update sms_coupon_history set order_id=654 where id=654");
        db.update("update sms_coupon set end_time=now()-interval 1 day where id=654");
        assertEquals("STATE_CONFLICT", close(Source.AGENT).result());
        initial = preview();
        assertEquals("EXPIRED", close(Source.AGENT).coupon());
        assertEquals(2, value("use_status from sms_coupon_history where id=654"));
        assertEquals(1, value("use_status from sms_coupon_history where id=655"));
    }

    @Test
    void stockRollback() {
        db.update("update pms_sku_stock set lock_stock=1 where id=655");
        assertThrows(Conflict.class, () -> close(Source.AGENT));
        unchanged();
        db.update("delete from pms_sku_stock where id=655");
        assertThrows(Conflict.class, () -> close(Source.AGENT));
        unchanged();
    }

    @Test
    void creditRollback() {
        db.update(
                "insert into oms_order_points(order_id,kind,member_id,delta,created_at)"
                        + " values(654,'CREDIT',654,9,now())");
        assertThrows(
                org.springframework.dao.DuplicateKeyException.class, () -> close(Source.AGENT));
        unchanged();
    }

    void race(int size, java.util.function.IntConsumer task) throws Exception {
        var pool = Executors.newFixedThreadPool(size);
        var gate = new CyclicBarrier(size);
        try {
            var jobs = new ArrayList<Future<?>>();
            for (int i = 0; i < size; i++) {
                int index = i;
                jobs.add(
                        pool.submit(
                                () -> {
                                    gate.await(15, TimeUnit.SECONDS);
                                    task.accept(index);
                                    return null;
                                }));
            }
            for (var job : jobs) job.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void hundred() throws Exception {
        race(100, i -> assertEquals(op, close(Source.AGENT).operation()));
        once();
    }

    @Test
    void competingSources() throws Exception {
        race(3, i -> close(List.of(Source.AGENT, Source.USER, Source.ADMIN).get(i)));
        once();
    }

    @Test
    void pointsRace() throws Exception {
        race(
                2,
                i -> {
                    if (i == 0) close(Source.AGENT);
                    else db.update("update ums_member set integration=integration+6 where id=654");
                });
        assertEquals(35, value("integration from ums_member where id=654"));
    }

    @Test
    void timeout() throws Exception {
        db.update(
                "insert into oms_order_setting(id,normal_order_overtime) values(1,30) on duplicate"
                        + " key update normal_order_overtime=30");
        assertEquals("STATE_CONFLICT", close(Source.SYSTEM_TIMEOUT).result());
        unchanged();
        db.update("update oms_order set create_time=now()-interval 1 hour where id=654");
        race(3, i -> close(i == 0 ? Source.AGENT : Source.SYSTEM_TIMEOUT));
        once();
    }

    @Test
    void paymentRace() throws Exception {
        race(
                2,
                i -> {
                    if (i == 0) close(Source.AGENT);
                    else tx.execute(t -> service.paid(654, 654L, 1, null));
                });
        if (value("status from oms_order where id=654") == 4) once();
        else {
            assertEquals(1, value("status from oms_order where id=654"));
            assertEquals(25, value("sum(stock) from pms_sku_stock where id in (654,655)"));
            assertEquals(0, value("count(*) from oms_order_operation where order_id=654"));
        }
    }

    @Test
    void external() {
        service.external("654001", 654, new BigDecimal("18.45"));
        assertEquals("REVIEW", preview().eligibility_code());
        assertEquals("STATE_CONFLICT", close(Source.AGENT).result());
        unchanged();
        assertEquals(7, service.paid(654, null, 1, new BigDecimal("18.45")));
        assertEquals(0, service.paid(654, null, 1, new BigDecimal("18.45")));
    }

    @Test
    void late() {
        close(Source.AGENT);
        for (int i = 0; i < 2; i++) service.paid(654, null, 1, new BigDecimal("18.45"));
        once();
        assertEquals(1, value("count(*) from oms_payment_review where order_id=654"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NOVA_CANCEL_AMQP_PORT", matches = "[0-9]+")
    void broker() throws Exception {
        var broker =
                new org.springframework.amqp.rabbit.connection.CachingConnectionFactory(
                        "127.0.0.1", Integer.parseInt(System.getenv("NOVA_CANCEL_AMQP_PORT")));
        broker.setUsername("fixture");
        broker.setPassword(System.getenv("NOVA_CANCEL_AMQP_PASSWORD"));
        try {
            var rabbit = new org.springframework.amqp.rabbit.core.RabbitTemplate(broker);
            db.update(
                    "insert into oms_order_setting(id,normal_order_overtime) values(1,30) on"
                            + " duplicate key update normal_order_overtime=30");
            rabbit.convertAndSend("mall.order.direct", "mall.order.cancel", 654L);
            Thread.sleep(500);
            unchanged();
            db.update("update oms_order set create_time=now()-interval 1 hour where id=654");
            rabbit.convertAndSend("mall.order.direct", "mall.order.cancel", 654L);
            rabbit.convertAndSend("mall.order.direct", "mall.order.cancel", 654L);
            for (int i = 0; i < 100 && value("status from oms_order where id=654") == 0; i++)
                Thread.sleep(100);
            assertEquals(
                    1,
                    value(
                            "count(*) from oms_order where id=654 and"
                                    + " close_source='SYSTEM_TIMEOUT'"));
            assertEquals("ORDER_NOT_CANCELABLE", close(Source.AGENT).result());
            once();
        } finally {
            broker.destroy();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NOVA_CANCEL_CONSUMER_LOG", matches = ".+")
    void delayedCloseRace() throws Exception {
        var log = java.nio.file.Path.of(System.getenv("NOVA_CANCEL_CONSUMER_LOG"));
        long offset = java.nio.file.Files.size(log);
        var broker = new org.springframework.amqp.rabbit.connection.CachingConnectionFactory(
                "127.0.0.1", Integer.parseInt(System.getenv("NOVA_CANCEL_AMQP_PORT")));
        broker.setUsername("fixture");
        broker.setPassword(System.getenv("NOVA_CANCEL_AMQP_PASSWORD"));
        try {
            db.update("insert into oms_order_setting(id,normal_order_overtime) values(1,30) on duplicate key update normal_order_overtime=30");
            db.update("update oms_order set create_time=now()-interval 1 hour where id=654");
            initial = preview();
            var rabbit = new org.springframework.amqp.rabbit.core.RabbitTemplate(broker);
            rabbit.convertAndSend("mall.order.direct.ttl", "mall.order.cancel.ttl", 654L, message -> {
                message.getMessageProperties().setExpiration("250");
                return message;
            });
            Thread.sleep(250);
            var result = close(Source.AGENT);
            // Dedicated listener, one test at a time. Wait for the delivery even if Agent won.
            try (var input = new java.io.RandomAccessFile(log.toFile(), "r")) {
                input.seek(offset);
                boolean processed = false;
                for (int i=0; i<100 && !processed; i++) {
                    Thread.sleep(100);
                    String line;
                    while ((line=input.readLine())!=null)
                        if (line.contains("Timeout candidate processed")) processed=true;
                }
                assertTrue(processed);
            }
            once();
            var expected = "CLOSED".equals(result.result()) ? "AGENT" : "SYSTEM_TIMEOUT";
            assertEquals(expected, db.queryForObject("select close_source from oms_order where id=654", String.class));
            assertEquals(expected, db.queryForObject("select operation_source from oms_order_operation where order_id=654", String.class));
        } finally {
            broker.destroy();
        }
    }

    @Test
    void createAndClose() {
        var o = new com.macro.mall.model.OmsOrder();
        o.setId(654L);
        o.setOrderSn("654001");
        o.setMemberId(654L);
        o.setCouponId(654L);
        o.setUseIntegration(9);
        db.update("update oms_order set payment_guard='UNKNOWN' where id=654");
        db.update(
                "update sms_coupon_history set use_status=0,order_id=null,order_sn=null where"
                    + " id=654");
        assertEquals("REVIEW", preview().eligibility_code());
        tx.executeWithoutResult(t -> service.created(o, 654L));
        assertEquals(11, value("integration from ums_member where id=654"));
        assertEquals(654, value("order_id from sms_coupon_history where id=654"));
        initial = preview();
        assertEquals("CLOSED", close(Source.AGENT).result());
        assertEquals(20, value("integration from ums_member where id=654"));
        assertEquals(0, value("sum(delta) from oms_order_points where order_id=654"));
    }
}
