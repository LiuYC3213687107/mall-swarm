package com.macro.mall.transaction;

import com.macro.mall.model.OmsOrder;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.math.BigDecimal;
import java.security.*;
import java.util.*;

/** All callers lock the order before touching stock, coupons or balances. */
@Service
public class OrderCloseService {
    private final JdbcTemplate db;
    private final ApplicationEventPublisher events;

    public OrderCloseService(JdbcTemplate db, ApplicationEventPublisher events) {
        this.db = db;
        this.events = events;
    }

    public enum Reason {
        CHANGED_MIND,
        WRONG_PRODUCT,
        WRONG_ADDRESS,
        DUPLICATE_ORDER,
        PAYMENT_ISSUE,
        OTHER
    }

    public enum Source {
        AGENT,
        USER,
        ADMIN,
        SYSTEM_TIMEOUT
    }

    public record Balance(long member) {}

    public record Line(long sku, String name, String specification, int quantity) {}

    public record Preview(
            String masked_order_sn,
            int order_status,
            BigDecimal pay_amount,
            List<Line> items,
            String eligibility_code,
            String coupon_effect,
            Integer points_to_restore,
            long business_version,
            String digest) {}

    public record Receipt(
            UUID operation,
            String digest,
            String source,
            String result,
            int points,
            String coupon,
            int units) {}

    public static class Invisible extends RuntimeException {}

    public static class Conflict extends RuntimeException {}

    private static void require(boolean ok) {
        if (!ok) throw new Conflict();
    }

    private static String hash(Object... parts) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            new com.fasterxml.jackson.databind.ObjectMapper()
                                                    .writeValueAsBytes(parts)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record Order(
            long owner,
            String sn,
            long version,
            int status,
            String guard,
            boolean paid,
            BigDecimal amount,
            Long coupon,
            Integer points,
            boolean discounted,
            boolean hasCoupon,
            BigDecimal freight,
            BigDecimal discount) {}

    private Order order(long id, Long owner, boolean lock) {
        var rows =
                db.query(
                        "select * from oms_order where id=? and delete_status=0"
                                + (lock ? " for update" : ""),
                        (r, i) ->
                                new Order(
                                        r.getLong("member_id"),
                                        r.getString("order_sn"),
                                        r.getLong("version"),
                                        r.getObject("status") == null ? -1 : r.getInt("status"),
                                        r.getString("payment_guard"),
                                        r.getTimestamp("payment_time") != null,
                                        r.getBigDecimal("pay_amount"),
                                        r.getObject("coupon_id", Long.class),
                                        r.getObject("use_integration", Integer.class),
                                        r.getDouble("integration_amount") > 0,
                                        r.getDouble("coupon_amount") > 0,
                                        r.getBigDecimal("freight_amount"),
                                        r.getBigDecimal("discount_amount")),
                        id);
        if (rows.size() != 1 || owner != null && owner != rows.get(0).owner) throw new Invisible();
        return rows.get(0);
    }

    private List<Line> lines(long id, boolean lock) {
        return db.query(
                "select product_sku_id,product_name,product_attr,product_quantity from"
                        + " oms_order_item where order_id=? order by id"
                        + (lock ? " for update" : ""),
                (r, i) -> new Line(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4)),
                id);
    }

    private record Coupon(long id, String effect) {}

    private Coupon coupon(long id, Order o, boolean lock) {
        if (o.coupon == null) return new Coupon(0, o.hasCoupon ? "UNKNOWN" : "NONE");
        var rows =
                db.query(
                        """
select h.id,case when c.end_time is null then 'UNKNOWN' when c.end_time<=now() then 'EXPIRED' else 'RESTORE' end
from sms_coupon_history h join sms_coupon c on c.id=h.coupon_id
where h.order_id=? and h.order_sn=? and h.member_id=? and h.coupon_id=? and h.use_status=1
"""
                                + (lock ? " for update" : ""),
                        (r, i) -> new Coupon(r.getLong(1), r.getString(2)),
                        id,
                        o.sn,
                        o.owner,
                        o.coupon);
        return rows.size() == 1 ? rows.get(0) : new Coupon(0, "UNKNOWN");
    }

    private Preview inspect(long id, Order o, Reason reason, Coupon c, boolean lock) {
        var items = lines(id, lock);
        boolean uncertain =
                !"LOCAL".equals(o.guard)
                        || o.paid
                        || o.amount == null
                        || o.amount.signum() < 0
                        || o.sn == null
                        || c.effect.equals("UNKNOWN")
                        || o.points == null
                        || o.points < 0
                        || o.points == 0 && o.discounted
                        || items.isEmpty()
                        || items.stream().anyMatch(l -> l.quantity <= 0 || l.sku <= 0);
        String eligibility =
                o.status != 0 ? "ORDER_NOT_CANCELABLE" : uncertain ? "REVIEW" : "ELIGIBLE";
        String mask =
                o.sn == null || o.sn.length() <= 4
                        ? "****"
                        : "****" + o.sn.substring(o.sn.length() - 4);
        return new Preview(
                mask,
                o.status,
                o.amount,
                items,
                eligibility,
                c.effect,
                o.points,
                o.version,
                hash("WHOLE", id, o, items, c, reason));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Preview preview(long id, long owner, Reason reason) {
        var o = order(id, owner, false);
        return inspect(id, o, reason, coupon(id, o, false), false);
    }

    public Receipt result(UUID op, String digest) {
        var rows =
                db.query(
                        """
select a.operation_source,a.points_restored,a.coupon_effect,a.units_released
from oms_order_operation a join oms_order o on o.id=a.order_id and o.member_id=a.member_id
and o.close_operation_id=a.operation_id and o.close_source=a.operation_source
where a.operation_id=? and a.request_digest=? and a.after_status=4 and o.status=4
""",
                        (r, i) ->
                                new Receipt(
                                        op,
                                        digest,
                                        r.getString(1),
                                        "CLOSED",
                                        r.getInt(2),
                                        r.getString(3),
                                        r.getInt(4)),
                        op.toString(),
                        digest);
        return rows.isEmpty() ? new Receipt(op, digest, null, "UNKNOWN", 0, null, 0) : rows.get(0);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Receipt close(
            long id,
            Long owner,
            Source source,
            Reason reason,
            UUID op,
            Long version,
            String digest,
            String origin) {
        require(source != null && op != null);
        if (source == Source.USER || source == Source.AGENT) require(owner != null);
        var o = order(id, owner, true);
        if (source == Source.AGENT) {
            require(digest != null && version != null);
            var replay =
                    db.query(
                            "select order_id,member_id,operation_source,request_digest from"
                                    + " oms_order_operation where operation_id=?",
                            (r, i) ->
                                    r.getLong(1) == id
                                            && r.getLong(2) == o.owner
                                            && source.name().equals(r.getString(3))
                                            && digest.equals(r.getString(4)),
                            op.toString());
            if (!replay.isEmpty()) {
                require(replay.get(0));
                return result(op, digest);
            }
        }
        if (o.status != 0) return new Receipt(op, digest, null, "ORDER_NOT_CANCELABLE", 0, null, 0);
        var c = coupon(id, o, true);
        var p = inspect(id, o, reason, c, true);
        if (!p.eligibility_code.equals("ELIGIBLE")
                || source == Source.AGENT && (version != o.version || !p.digest.equals(digest)))
            return new Receipt(op, digest, null, "STATE_CONFLICT", 0, null, 0);
        String due =
                source == Source.SYSTEM_TIMEOUT
                        ? " and timestampdiff(minute,create_time,now())>=(select"
                                + " normal_order_overtime from oms_order_setting where id=1 and"
                                + " normal_order_overtime>0)"
                        : "";
        int changed =
                db.update(
                        """
update oms_order set status=4,version=version+1,closed_at=now(),modify_time=now(),close_operation_id=?,close_reason=?,close_source=?
where id=? and member_id=? and version=? and status=0 and delete_status=0 and payment_time is null and payment_guard='LOCAL'
"""
                                + due,
                        op.toString(),
                        reason == null ? null : reason.name(),
                        source.name(),
                        id,
                        o.owner,
                        o.version);
        if (changed != 1) return new Receipt(op, digest, null, "STATE_CONFLICT", 0, null, 0);
        int units = release(p.items, false);
        if (c.id != 0)
            require(
                    db.update(
                                    """
update sms_coupon_history set use_status=?,use_time=null,order_id=null,order_sn=null
where id=? and order_id=? and member_id=? and use_status=1
""",
                                    c.effect.equals("EXPIRED") ? 2 : 0,
                                    c.id,
                                    id,
                                    o.owner)
                            == 1);
        if (o.points > 0) balance(id, o.owner, o.points, op);
        require(
                db.update(
                                "insert into"
                                    + " oms_order_operate_history(order_id,operate_man,create_time,order_status,note)"
                                    + " values(?,?,now(),4,?)",
                                id,
                                source.name(),
                                origin + " " + op)
                        == 1);
        require(
                db.update(
                                "insert into"
                                    + " oms_order_operation(operation_id,order_id,member_id,operation_source,request_digest,before_status,after_status,points_restored,coupon_effect,units_released,completed_at)"
                                    + " values(?,?,?,?,?,0,4,?,?,?,now())",
                                op.toString(),
                                id,
                                o.owner,
                                source.name(),
                                p.digest,
                                o.points,
                                c.effect,
                                units)
                        == 1);
        return result(op, p.digest);
    }

    private int release(List<Line> items, boolean paid) {
        require(!items.isEmpty());
        var groups = new TreeMap<Long, Integer>();
        for (var l : items) {
            require(l.sku > 0 && l.quantity > 0);
            groups.merge(l.sku, l.quantity, Math::addExact);
        }
        int total = 0;
        for (var e : groups.entrySet()) {
            int n = e.getValue();
            require(
                    db.update(
                                    "update pms_sku_stock set lock_stock=lock_stock-?,stock=stock-?"
                                            + " where id=? and lock_stock>=? and stock>=?",
                                    n,
                                    paid ? n : 0,
                                    e.getKey(),
                                    n,
                                    paid ? n : 0)
                            == 1);
            total = Math.addExact(total, n);
        }
        return total;
    }

    private void balance(long id, long member, int delta, UUID op) {
        require(
                db.update(
                                "update ums_member set integration=coalesce(integration,0)+? where"
                                        + " id=? and coalesce(integration,0)+?>=0",
                                delta,
                                member,
                                delta)
                        == 1);
        require(
                db.update(
                                "insert into"
                                    + " oms_order_points(order_id,member_id,kind,delta,operation_id,created_at)"
                                    + " values(?,?,?,?,?,now())",
                                id,
                                member,
                                delta > 0 ? "CREDIT" : "DEBIT",
                                delta,
                                op == null ? null : op.toString())
                        == 1);
        events.publishEvent(new Balance(member));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean beginPriceChange(long id) {
        return db.update(
                        "update oms_order set version=version+1 where id=? and status=0 and"
                            + " delete_status=0 and payment_guard='LOCAL'",
                        id)
                == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(long sku, int n) {
        require(
                n > 0
                        && db.update(
                                        "update pms_sku_stock set lock_stock=lock_stock+? where"
                                                + " id=? and stock-lock_stock>=?",
                                        n,
                                        sku,
                                        n)
                                == 1);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void created(OmsOrder o, Long history) {
        require(o.getUseIntegration() != null && o.getUseIntegration() >= 0);
        require(
                db.update(
                                "update oms_order set payment_guard='LOCAL' where id=? and status=0"
                                        + " and payment_guard='UNKNOWN'",
                                o.getId())
                        == 1);
        if (o.getCouponId() != null)
            require(
                    history != null
                            && db.update(
                                            "update sms_coupon_history set"
                                                + " use_status=1,use_time=now(),order_id=?,order_sn=?"
                                                + " where id=? and member_id=? and coupon_id=? and"
                                                + " use_status=0",
                                            o.getId(),
                                            o.getOrderSn(),
                                            history,
                                            o.getMemberId(),
                                            o.getCouponId())
                                    == 1);
        if (o.getUseIntegration() > 0)
            balance(o.getId(), o.getMemberId(), -o.getUseIntegration(), null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void external(String sn, long member, BigDecimal amount) {
        require(
                db.update(
                                "update oms_order set payment_guard='EXTERNAL',version=version+1"
                                        + " where order_sn=? and member_id=? and pay_amount=? and"
                                        + " status=0 and delete_status=0 and payment_guard in"
                                        + " ('LOCAL','EXTERNAL')",
                                sn,
                                member,
                                amount)
                        == 1);
    }

    @Transactional
    public int paid(long id, Long owner, int type, BigDecimal amount) {
        var o = order(id, owner, true);
        if (o.status != 0) {
            if (o.status == 4 && owner == null)
                db.update(
                        "insert into oms_payment_review(order_id,detected_at) values(?,now()) on"
                                + " duplicate key update order_id=order_id",
                        id);
            return 0;
        }
        require(
                owner != null
                        ? "LOCAL".equals(o.guard)
                        : "EXTERNAL".equals(o.guard)
                                && amount != null
                                && amount.compareTo(o.amount) == 0);
        require(
                db.update(
                                "update oms_order set"
                                    + " status=1,payment_time=now(),pay_type=?,version=version+1"
                                    + " where id=? and member_id=? and status=0 and version=? and"
                                    + " delete_status=0",
                                type,
                                id,
                                o.owner,
                                o.version)
                        == 1);
        return release(lines(id, true), true);
    }
}
