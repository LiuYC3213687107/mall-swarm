package com.macro.mall.portal.service.impl;

import com.macro.mall.portal.domain.OmsOrderReturnApplyParam;
import com.macro.mall.portal.service.*;
import com.macro.mall.portal.service.OmsPortalOrderReturnApplyService;
import com.macro.mall.portal.util.StpMemberUtil;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/** 订单退货管理Service实现类 Created by macro on 2018/10/17. */
@Service
public class OmsPortalOrderReturnApplyServiceImpl implements OmsPortalOrderReturnApplyService {

    @Autowired ReturnApplications returns;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    @Override
    @org.springframework.transaction.annotation.Transactional(
            isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ReturnApplications.Receipt create(OmsOrderReturnApplyParam q) {
        long owner = StpMemberUtil.getLoginIdAsLong();
        if (q.getProofPics() != null && !q.getProofPics().isBlank())
            throw new OrderGrants.Rejected(400);
        var lines =
                db.query(
                        "select i.id,i.product_sku_id from oms_order o join oms_order_item i on"
                            + " i.order_id=o.id where o.member_id=? and o.id=? and"
                            + " o.delete_status=0 and i.product_id=? and (? is null or i.id=?) for"
                            + " update",
                        (r, n) ->
                                new OrderGrants.Line(
                                        owner,
                                        "PAGE",
                                        "PAGE",
                                        "PAGE",
                                        "PAGE",
                                        q.getOrderId(),
                                        r.getLong(1),
                                        r.getLong(2),
                                        Long.MAX_VALUE),
                        owner,
                        q.getOrderId(),
                        q.getProductId(),
                        q.getOrderItemId(),
                        q.getOrderItemId());
        if (lines.size() != 1) throw new OrderGrants.Rejected(404);
        // Replay the original operation before re-evaluating today's return window.
        if (q.getRequestId() != null) {
            var previous =
                    db.queryForList(
                            """
select request_digest,product_count,reason,return_name,return_phone,description
from oms_order_return_apply where operation_id=? and member_id=? and order_item_id=?
and apply_source='PAGE' for update
""",
                            q.getRequestId().toString(),
                            owner,
                            lines.get(0).item());
            if (!previous.isEmpty()) {
                var prior = previous.get(0);
                if (!Objects.equals(prior.get("product_count"), q.getProductCount())
                        || !Objects.equals(prior.get("reason"), q.getReason())
                        || !Objects.equals(prior.get("return_name"), q.getReturnName())
                        || !Objects.equals(prior.get("return_phone"), q.getReturnPhone())
                        || !Objects.equals(prior.get("description"), q.getDescription()))
                    throw new OrderGrants.Rejected(409);
                var receipt =
                        returns.result(q.getRequestId(), (String) prior.get("request_digest"));
                if (receipt.application() == null) throw new OrderGrants.Rejected(409);
                return receipt;
            }
            if (!db.queryForList(
                            "select 1 from oms_return_operation where operation_id=?",
                            q.getRequestId().toString())
                    .isEmpty()) throw new OrderGrants.Rejected(409);
        }
        var reasons =
                db.queryForList(
                        "select id from oms_order_return_reason where name=? and status=1",
                        Long.class,
                        q.getReason());
        if (reasons.size() != 1) throw new OrderGrants.Rejected(400);
        var l = lines.get(0);
        String ref =
                returns.draft(
                        l,
                        new ReturnApplications.Form(
                                q.getReturnName(), q.getReturnPhone(), q.getDescription(), ""));
        var request = new ReturnApplications.Request(q.getProductCount(), reasons.get(0), ref);
        var v = returns.preview(l, request);
        if (v.digest() == null) throw new OrderGrants.Rejected(409);
        return returns.submit(
                l,
                request,
                q.getRequestId() == null ? UUID.randomUUID() : q.getRequestId(),
                v.digest(),
                "PAGE");
    }
}
