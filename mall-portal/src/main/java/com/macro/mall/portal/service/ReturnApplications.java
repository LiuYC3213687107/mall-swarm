package com.macro.mall.portal.service;

import com.macro.mall.model.*;
import com.macro.mall.portal.service.OrderGrants.*;
import com.macro.mall.transaction.ReturnAmountCalculator;

import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.math.*;
import java.security.*;
import java.time.*;
import java.util.*;

@Service
public class ReturnApplications {
    final JdbcTemplate db;

    public ReturnApplications(JdbcTemplate db) {
        this.db = db;
    }

    public record Request(Integer quantity, Long reason_id, String form_ref) {}

    public record Form(String name, String phone, String description, String proofs) {
        public Form {
            if (name == null
                    || name.isBlank()
                    || name.length() > 80
                    || phone == null
                    || !phone.matches("1[0-9]{10}")
                    || description != null && description.length() > 500) throw new Rejected(400);
        }

        public String toString() {
            return "[redacted]";
        }
    }

    record Draft(Form form, long version, long expires) {}

    record Reason(long id, String name, boolean proof, boolean description) {}

    static String hash(Object... values) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            new com.fasterxml.jackson.databind.ObjectMapper()
                                                    .writeValueAsBytes(values)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String binding(Line l) {
        return hash(l.owner(), l.session(), l.epoch(), l.task(), l.order(), l.item(), l.sku());
    }

    @Transactional
    public String draft(Line line, Form f) {
        String ref = OrderGrants.random();
        db.update(
                "insert into"
                    + " oms_return_apply_draft(ref,member_id,order_item_id,binding,version,contact,phone,details,objects,expires_at)"
                    + " values(?,?,?,?,1,?,?,?,?,?)",
                hash(ref),
                line.owner(),
                line.item(),
                binding(line),
                f.name,
                f.phone,
                f.description,
                f.proofs,
                java.sql.Timestamp.from(Instant.now().plusSeconds(900)));
        db.update(
                "update oms_return_apply_draft set version=version+1,expires_at=now() where"
                    + " binding=? and ref<>? and consumed_at is null and expires_at>now()",
                binding(line),
                hash(ref));
        return ref;
    }

    private Draft load(Line l, String ref, boolean lock) {
        if (ref == null) return null;
        var drafts =
                db.query(
                        "select * from oms_return_apply_draft where ref=? and binding=? and"
                            + " member_id=? and order_item_id=? and consumed_at is null and"
                            + " expires_at>now(3)"
                                + (lock ? " for update" : ""),
                        (r, i) ->
                                new Draft(
                                        new Form(
                                                r.getString("contact"),
                                                r.getString("phone"),
                                                r.getString("details"),
                                                r.getString("objects")),
                                        r.getLong("version"),
                                        r.getTimestamp("expires_at").getTime()),
                        hash(OrderGrants.valid(ref)),
                        binding(l),
                        l.owner(),
                        l.item());
        if (drafts.size() != 1) throw new Rejected(410);
        return drafts.get(0);
    }

    public record Quote(
            Map<String, Object> data,
            String digest,
            long expires,
            OmsOrder order,
            OmsOrderItem item,
            Reason reason,
            Draft draft) {}

    private Quote stop(Map<String, Object> data, String state, String reason) {
        data.put("state", state);
        data.put("eligibility_code", reason);
        return new Quote(data, null, 0, null, null, null, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Quote preview(Line l, Request q) {
        return compute(l, q, false);
    }

    private Quote compute(Line l, Request q, boolean lock) {
        String suffix = lock ? " for update" : "";
        var orders =
                db.query(
                        "select * from oms_order where id=? and member_id=? and delete_status=0"
                                + suffix,
                        BeanPropertyRowMapper.newInstance(OmsOrder.class),
                        l.order(),
                        l.owner());
        if (orders.size() != 1) throw new Rejected(404);
        var o = orders.get(0);
        var items =
                db.query(
                        "select * from oms_order_item where order_id=? order by id" + suffix,
                        BeanPropertyRowMapper.newInstance(OmsOrderItem.class),
                        l.order());
        var line =
                items.stream()
                        .filter(
                                i ->
                                        Objects.equals(i.getId(), l.item())
                                                && Objects.equals(i.getProductSkuId(), l.sku()))
                        .findFirst()
                        .orElseThrow(() -> new Rejected(404));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("product", Objects.toString(line.getProductName(), ""));
        d.put("specification", Objects.toString(line.getProductAttr(), ""));
        String sn = o.getOrderSn();
        d.put(
                "masked_order_sn",
                sn == null || sn.length() < 5 ? "****" : "****" + sn.substring(sn.length() - 4));
        if (!Objects.equals(o.getStatus(), 3))
            return stop(d, "NOT_ELIGIBLE", "ORDER_STATUS_" + o.getStatus());
        var days =
                db.queryForList(
                        "select finish_overtime from oms_order_setting where id=1"
                                + (lock ? " lock in share mode" : ""),
                        Integer.class);
        if (o.getReceiveTime() == null
                || o.getReceiveTime().toInstant().isAfter(Instant.now().plusSeconds(1))
                || days.size() != 1
                || days.get(0) == null
                || days.get(0) < 1
                || days.get(0) > 36500
                || o.getPaymentTime() == null
                || line.getProductQuantity() == null
                || line.getProductQuantity() < 1)
            return stop(d, "REVIEW_REQUIRED", "MISSING_HISTORY");
        long deadline =
                o.getReceiveTime()
                        .toInstant()
                        .atZone(ZoneId.of("Asia/Shanghai"))
                        .plusDays(days.get(0))
                        .toInstant()
                        .toEpochMilli();
        d.put("deadline", Instant.ofEpochMilli(deadline).toString());
        if (deadline <= System.currentTimeMillis()) return stop(d, "NOT_ELIGIBLE", "OUT_OF_WINDOW");
        int used = 0;
        boolean active = false;
        BigDecimal reserved = BigDecimal.ZERO, lineReserved = BigDecimal.ZERO;
        var history =
                db.queryForList(
                        "select"
                            + " id,status,order_item_id,member_id,product_count,version,coalesce(return_amount,estimated_amount)"
                            + " as reserved from oms_order_return_apply where order_id=? order by"
                            + " id"
                                + suffix,
                        l.order());
        for (var row : history) {
            if (Objects.equals(row.get("status"), 3)) continue;
            if (row.get("order_item_id") == null
                    || !Objects.equals(row.get("member_id"), l.owner())
                    || !(row.get("reserved") instanceof BigDecimal money)
                    || money.signum() < 0
                    || !(row.get("product_count") instanceof Integer count)
                    || count < 1
                    || !(row.get("status") instanceof Integer state)
                    || state < 0
                    || state > 2) return stop(d, "REVIEW_REQUIRED", "UNRESOLVED_HISTORY");
            reserved = reserved.add(money);
            if (Objects.equals(row.get("order_item_id"), l.item())) {
                if (count > line.getProductQuantity() - used)
                    return stop(d, "REVIEW_REQUIRED", "INVALID_BALANCE");
                used += count;
                active |= state < 2;
                lineReserved = lineReserved.add(money);
            }
        }
        int left = line.getProductQuantity() - used;
        d.put("remaining", left);
        if (active || left == 0)
            return stop(d, "NOT_ELIGIBLE", active ? "IN_PROGRESS" : "EXHAUSTED");
        if (q.quantity != null && (q.quantity < 1 || q.quantity > left))
            return stop(d, "NOT_ELIGIBLE", "INVALID_QUANTITY");
        List<String> missing = new ArrayList<>();
        if (q.quantity == null) missing.add("quantity");
        var reasons =
                db.query(
                        "select id,name,needs_proof,needs_description from oms_order_return_reason"
                            + " where status=1 order by sort,id"
                                + (lock ? " lock in share mode" : ""),
                        (r, i) ->
                                new Reason(
                                        r.getLong(1),
                                        r.getString(2),
                                        r.getBoolean(3),
                                        r.getBoolean(4)));
        Reason reason =
                reasons.stream()
                        .filter(r -> Objects.equals(q.reason_id, r.id))
                        .findFirst()
                        .orElse(null);
        if (reason == null) {
            missing.add("reason_id");
            d.put("reasons", reasons);
        }
        var draft = load(l, q.form_ref, lock);
        if (draft == null) missing.add("form_ref");
        else {
            if (reason != null && reason.proof && draft.form.proofs.isBlank()) missing.add("proof");
            if (reason != null
                    && reason.description
                    && (draft.form.description == null || draft.form.description.isBlank()))
                missing.add("description");
            d.put(
                    "proof_count",
                    draft.form.proofs.isBlank() ? 0 : draft.form.proofs.split(",").length);
            d.put("contact", "*".repeat(Math.min(draft.form.name.length(), 3)));
            d.put("phone", "*******" + draft.form.phone.substring(7));
        }
        if (!missing.isEmpty()) {
            d.put("missing_fields", missing);
            return stop(d, "NEED_MORE_INFO", "INCOMPLETE");
        }
        BigDecimal amount;
        try {
            var cap = ReturnAmountCalculator.verify(o, items);
            var subtotal =
                    line.getRealAmount().multiply(BigDecimal.valueOf(line.getProductQuantity()));
            amount =
                    ReturnAmountCalculator.allocate(
                            subtotal, line.getProductQuantity(), used, q.quantity);
            if (amount.add(reserved).compareTo(cap) > 0
                    || amount.add(lineReserved).compareTo(subtotal) > 0)
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException | ArithmeticException ex) {
            return stop(d, "REVIEW_REQUIRED", "UNVERIFIED_AMOUNT");
        }
        d.put("quantity", q.quantity);
        d.put("reason", reason.name);
        d.put("estimated_amount", amount.toPlainString());
        d.put("currency", "CNY");
        d.put("state", "READY_TO_CONFIRM");
        d.put("eligibility_code", "ELIGIBLE");
        long version =
                db.queryForObject(
                        "select version from oms_order where id=?", Long.class, l.order());
        d.put("business_version", String.valueOf(version));
        d.put("notice", "预计退款金额以商家审核为准，提交后等待审核");
        return new Quote(
                d,
                hash(binding(l), q, d, reason, history, draft.version, draft.form.proofs),
                Math.min(Math.min(deadline, l.expires()), draft.expires),
                o,
                line,
                reason,
                draft);
    }

    public record Receipt(
            UUID operation,
            String digest,
            String source,
            String result,
            String application,
            int status,
            long created) {}

    public Receipt result(UUID op, String digest) {
        var rows =
                db.query(
                        """
select x.source,a.apply_sn,a.status,x.completed_at from oms_return_operation x join oms_order_return_apply a
on x.apply_id=a.id and x.member_id=a.member_id and x.order_item_id=a.order_item_id and a.operation_id=x.operation_id
and a.request_digest=x.request_digest and a.apply_source=x.source where x.operation_id=? and x.request_digest=?
""",
                        (r, i) ->
                                new Receipt(
                                        op,
                                        digest,
                                        r.getString(1),
                                        "SUBMITTED",
                                        r.getString(2),
                                        r.getInt(3),
                                        r.getTimestamp(4).getTime()),
                        op.toString(),
                        digest);
        return rows.isEmpty() ? new Receipt(op, digest, null, "UNKNOWN", null, -1, 0) : rows.get(0);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt submit(Line l, Request q, UUID op, String digest, String source) {
        if (op == null) throw new Rejected(400);
        db.queryForList(
                "select id from oms_order where id=? and member_id=? and delete_status=0 for"
                    + " update",
                l.order(),
                l.owner());
        var existing =
                db.queryForList(
                        "select member_id,order_item_id,source,request_digest from"
                            + " oms_return_operation where operation_id=?",
                        op.toString());
        if (!existing.isEmpty()) {
            var r = existing.get(0);
            if (!Objects.equals(l.owner(), r.get("member_id"))
                    || !Objects.equals(l.item(), r.get("order_item_id"))
                    || !source.equals(r.get("source"))
                    || !Objects.equals(digest, r.get("request_digest"))) throw new Rejected(409);
            return result(op, digest);
        }
        var v = compute(l, q, true);
        if (v.digest == null || !v.digest.equals(digest) || v.expires <= System.currentTimeMillis())
            throw new Rejected(409);
        String number = UUID.randomUUID().toString().replace("-", "");
        var f = v.draft.form;
        var i = v.item;
        if (db.update(
                        "update oms_return_apply_draft set consumed_at=now(3) where ref=? and"
                            + " consumed_at is null and expires_at>now(3)",
                        hash(q.form_ref))
                != 1) throw new Rejected(409);
        db.update(
                """
insert into oms_order_return_apply(order_id,member_id,order_item_id,product_id,product_sku_id,order_sn,member_username,apply_sn,
operation_id,apply_source,request_digest,estimated_amount,reason_id,reason,create_time,status,return_name,return_phone,description,proof_pics,
product_name,product_attr,product_count,product_price,product_real_price,product_pic,product_brand)
values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,now(),0,?,?,?,?,?,?,?,?,?,?,?)
""",
                l.order(),
                l.owner(),
                l.item(),
                i.getProductId(),
                l.sku(),
                v.order.getOrderSn(),
                v.order.getMemberUsername(),
                number,
                op.toString(),
                source,
                digest,
                v.data.get("estimated_amount"),
                v.reason.id,
                v.reason.name,
                f.name,
                f.phone,
                f.description,
                f.proofs,
                i.getProductName(),
                i.getProductAttr(),
                q.quantity,
                i.getProductPrice(),
                i.getRealAmount(),
                i.getProductPic(),
                i.getProductBrand());
        long id =
                db.queryForObject(
                        "select id from oms_order_return_apply where operation_id=?",
                        Long.class,
                        op.toString());
        db.update(
                "insert into"
                    + " oms_return_apply_history(apply_id,new_status,actor,event_type,created_at)"
                    + " values(?,0,?,'SUBMIT',now(3))",
                id,
                source);
        db.update(
                "insert into"
                    + " oms_return_operation(operation_id,member_id,order_item_id,source,request_digest,apply_id,completed_at)"
                    + " values(?,?,?,?,?,?,now(3))",
                op.toString(),
                l.owner(),
                l.item(),
                source,
                digest,
                id);
        return result(op, digest);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> query(
            long owner, Long order, String ref, Integer status, int page, int size) {
        if (page < 1
                || page > 10000
                || size < 1
                || size > 20
                || status != null && (status < 0 || status > 3)) throw new Rejected(400);
        var params = new ArrayList<Object>();
        params.add(owner);
        String where = " where a.member_id=? and a.apply_sn is not null and o.delete_status=0";
        if (ref != null) {
            where += " and a.apply_sn=?";
            params.add(ref);
        }
        if (order != null) {
            where += " and a.order_id=?";
            params.add(order);
        }
        if (status != null) {
            where += " and a.status=?";
            params.add(status);
        }
        params.add(size + 1);
        params.add((page - 1) * size);
        var rows =
                db.query(
                        """
select a.apply_sn,a.product_name,a.product_attr,a.product_count,a.create_time,a.status,a.estimated_amount,a.return_amount,a.public_reason
from oms_order_return_apply a join oms_order o on a.order_id=o.id and o.member_id=a.member_id
"""
                                + where
                                + " order by a.create_time desc,a.id desc limit ? offset ?",
                        (r, n) -> {
                            var m = new LinkedHashMap<String, Object>();
                            m.put("return_ref", r.getString(1));
                            m.put("apply_sn", r.getString(1));
                            m.put("product", r.getString(2));
                            m.put("specification", r.getString(3));
                            m.put("quantity", r.getInt(4));
                            m.put("created_at", r.getTimestamp(5).toInstant().toString());
                            m.put("status", r.getInt(6));
                            m.put("estimated_amount", r.getString(7));
                            m.put("approved_amount", r.getString(8));
                            m.put("public_reason", r.getString(9));
                            m.put(
                                    "next_step",
                                    switch (r.getInt(6)) {
                                        case 0 -> "等待商家审核";
                                        case 1 -> "按商家指引退货";
                                        case 2 -> "退货流程完成，资金状态需另行核实";
                                        default -> "查看拒绝原因";
                                    });
                            return m;
                        },
                        params.toArray());
        if (ref != null && rows.isEmpty()) throw new Rejected(404);
        return Map.of(
                "applications",
                rows.stream().limit(size).toList(),
                "has_more",
                rows.size() > size,
                "page",
                page);
    }
}
