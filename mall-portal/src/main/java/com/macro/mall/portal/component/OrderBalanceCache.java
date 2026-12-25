package com.macro.mall.portal.component;

import com.macro.mall.portal.service.UmsMemberCacheService;
import com.macro.mall.transaction.OrderCloseService.Balance;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class OrderBalanceCache {
    private final UmsMemberCacheService cache;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public OrderBalanceCache(
            UmsMemberCacheService cache, JdbcTemplate db, PlatformTransactionManager manager) {
        this.cache = cache;
        this.db = db;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener
    public void committed(Balance event) {
        try {
            cache.delMember(event.member());
        } catch (RuntimeException unavailable) {
            /* Durable pending row is retried below. */
        }
    }

    // Also handles credits committed by the admin application.
    @Scheduled(fixedDelay = 10000)
    public void retry() {
        var pending =
                db.query(
                        "select order_id,kind,member_id from oms_order_points where cache_pending=1"
                                + " order by created_at limit 100",
                        (r, i) -> new Pending(r.getLong(1), r.getString(2), r.getLong(3)));
        for (var item : pending) {
            cache.delMember(item.member);
            tx.executeWithoutResult(
                    s ->
                            db.update(
                                    "update oms_order_points set cache_pending=0 where order_id=?"
                                            + " and kind=?",
                                    item.id,
                                    item.kind));
        }
    }

    record Pending(long id, String kind, long member) {}
}
