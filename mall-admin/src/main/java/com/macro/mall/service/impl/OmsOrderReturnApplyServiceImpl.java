package com.macro.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.macro.mall.dao.OmsOrderReturnApplyDao;
import com.macro.mall.dto.OmsOrderReturnApplyResult;
import com.macro.mall.dto.OmsReturnApplyQueryParam;
import com.macro.mall.dto.OmsUpdateStatusParam;
import com.macro.mall.mapper.OmsOrderReturnApplyMapper;
import com.macro.mall.model.OmsOrderReturnApply;
import com.macro.mall.service.OmsOrderReturnApplyService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/** 订单退货管理Service Created by macro on 2018/10/18. */
@Service
public class OmsOrderReturnApplyServiceImpl implements OmsOrderReturnApplyService {
    @Autowired private OmsOrderReturnApplyDao returnApplyDao;
    @Autowired private OmsOrderReturnApplyMapper returnApplyMapper;

    @Override
    public List<OmsOrderReturnApply> list(
            OmsReturnApplyQueryParam queryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        return returnApplyDao.getList(queryParam);
    }

    @Autowired private org.springframework.jdbc.core.JdbcTemplate db;

    @Override
    @org.springframework.transaction.annotation.Transactional
    public int delete(List<Long> ids) {
        int count = 0;
        for (Long id : ids) {
            int changed =
                    db.update(
                            "update oms_order_return_apply set archived=1,version=version+1 where"
                                + " id=? and status=3 and archived=0",
                            id);
            if (changed == 1) history(id, 3, 3, "ARCHIVE");
            count += changed;
        }
        return count;
    }

    private void history(long id, int before, int after, String event) {
        db.update(
                "insert into"
                    + " oms_return_apply_history(apply_id,prior_status,new_status,actor,event_type,created_at)"
                    + " values(?,?,?,'ADMIN',?,now(3))",
                id,
                before,
                after,
                event);
    }

    @Override
    @org.springframework.transaction.annotation.Transactional(
            isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public int updateStatus(Long id, OmsUpdateStatusParam p) {
        if (p.getStatus() == null || p.getStatus() < 1 || p.getStatus() > 3) return 0;
        int next = p.getStatus(), prior = next == 2 ? 1 : 0;
        var orderIds =
                db.queryForList(
                        "select order_id from oms_order_return_apply where id=? and member_id is"
                            + " not null and order_item_id is not null",
                        Long.class,
                        id);
        if (orderIds.size() != 1) return 0;
        var order = orderIds.get(0);
        var cap =
                db.queryForObject(
                        "select pay_amount-freight_amount from oms_order where id=? for update",
                        java.math.BigDecimal.class,
                        order);
        var rows =
                db.queryForList(
                        "select version,estimated_amount from oms_order_return_apply where id=? and"
                            + " status=? for update",
                        id,
                        prior);
        if (rows.size() != 1) return 0;
        var version = rows.get(0).get("version");
        int changed;
        if (next == 1) {
            var approved = p.getReturnAmount();
            var total =
                    db.queryForObject(
                            "select coalesce(sum(return_amount),0) from oms_order_return_apply"
                                + " where order_id=? and status in (1,2)",
                            java.math.BigDecimal.class,
                            order);
            if (approved == null
                    || approved.scale() > 2
                    || approved.signum() < 0
                    || cap == null
                    || !(rows.get(0).get("estimated_amount")
                            instanceof java.math.BigDecimal estimate)
                    || approved.compareTo(estimate) > 0
                    || total.add(approved).compareTo(cap) > 0) return 0;
            changed =
                    db.update(
                            "update oms_order_return_apply set"
                                + " version=version+1,status=1,return_amount=?,company_address_id=?,handle_time=now(),handle_man=?,handle_note=?"
                                + " where id=? and status=0 and version=?",
                            approved,
                            p.getCompanyAddressId(),
                            p.getHandleMan(),
                            p.getHandleNote(),
                            id,
                            version);
        } else if (next == 2) {
            changed =
                    db.update(
                            "update oms_order_return_apply set"
                                + " version=version+1,status=2,receive_time=now(),receive_man=?,receive_note=?"
                                + " where id=? and status=1 and version=?",
                            p.getReceiveMan(),
                            p.getReceiveNote(),
                            id,
                            version);
        } else {
            String reason =
                    java.util.Set.of("不符合退货条件", "资料不完整", "商品信息不符")
                                    .contains(java.util.Objects.toString(p.getPublicReason(), ""))
                            ? p.getPublicReason()
                            : "请联系商城客服核实";
            changed =
                    db.update(
                            "update oms_order_return_apply set"
                                + " version=version+1,status=3,public_reason=?,handle_time=now(),handle_man=?,handle_note=?"
                                + " where id=? and status=0 and version=?",
                            reason,
                            p.getHandleMan(),
                            p.getHandleNote(),
                            id,
                            version);
        }
        if (changed == 1) history(id, prior, next, "REVIEW");
        return changed;
    }

    @Override
    public OmsOrderReturnApplyResult getItem(Long id) {
        return returnApplyDao.getDetail(id);
    }
}
