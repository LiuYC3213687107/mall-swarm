package com.macro.mall;

import static org.junit.jupiter.api.Assertions.*;

import com.macro.mall.dto.OmsUpdateStatusParam;
import com.macro.mall.service.impl.OmsOrderReturnApplyServiceImpl;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;

@EnabledIfEnvironmentVariable(
        named = "NOVA_RETURN_JDBC",
        matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/nova_return_test")
class ReturnReviewTest {
    JdbcTemplate db;
    TransactionTemplate tx;
    OmsOrderReturnApplyServiceImpl service = new OmsOrderReturnApplyServiceImpl();

    @BeforeEach
    void init() {
        var ds =
                new DriverManagerDataSource(
                        System.getenv("NOVA_RETURN_JDBC")
                                + "?allowPublicKeyRetrieval=true&useSSL=false",
                        System.getenv("NOVA_RETURN_USER"),
                        System.getenv("NOVA_RETURN_PASSWORD"));
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        ReflectionTestUtils.setField(service, "db", db);
        db.update("delete from oms_return_apply_history where apply_id=655");
        db.update("delete from oms_order_return_apply where order_id=655");
        db.update("delete from oms_order where id=655");
        db.update(
                "insert into"
                    + " oms_order(id,member_id,receiver_name,receiver_phone,pay_amount,freight_amount)"
                    + " values(655,655,'fixture','fixture',100,0)");
        db.update(
                "insert into"
                    + " oms_order_return_apply(id,order_id,member_id,order_item_id,status,estimated_amount)"
                    + " values(655,655,655,655,0,60)");
    }

    int change(int state, String amount) {
        var p = new OmsUpdateStatusParam();
        p.setStatus(state);
        p.setReturnAmount(new BigDecimal(amount));
        p.setPublicReason("资料不完整");
        return tx.execute(t -> service.updateStatus(655L, p));
    }

    int count() {
        return db.queryForObject(
                "select count(*) from oms_return_apply_history where apply_id=655", Integer.class);
    }

    @Test
    void lifecycle() {
        assertEquals(0, change(2, "0"));
        assertEquals(1, change(1, "56"));
        assertEquals(1, change(2, "0"));
        assertEquals(0, change(3, "0"));
        assertEquals(2, count());
    }

    @Test
    void refusal() {
        assertEquals(1, change(3, "0"));
        assertEquals(1, tx.execute(t -> service.delete(List.of(655L))).intValue());
        assertEquals(2, count());
        assertEquals(
                "资料不完整",
                db.queryForObject(
                        "select public_reason from oms_order_return_apply where id=655 and"
                            + " archived=1",
                        String.class));
    }

    @Test
    void limits() {
        assertEquals(0, change(1, "61"));
        db.update(
                "insert into"
                    + " oms_order_return_apply(order_id,member_id,order_item_id,status,return_amount)"
                    + " values(655,655,656,2,50)");
        assertEquals(0, change(1, "55"));
        assertEquals(0, count());
    }

    @Test
    void concurrent() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var gate = new CyclicBarrier(2);
            var a =
                    pool.submit(
                            () -> {
                                gate.await();
                                return change(1, "50");
                            });
            var b =
                    pool.submit(
                            () -> {
                                gate.await();
                                return change(3, "0");
                            });
            assertEquals(1, a.get() + b.get());
            assertEquals(1, count());
        } finally {
            pool.shutdownNow();
        }
    }
}
