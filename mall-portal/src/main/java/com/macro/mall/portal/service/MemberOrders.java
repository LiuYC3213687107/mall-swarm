package com.macro.mall.portal.service;

import com.macro.mall.mapper.*;
import com.macro.mall.model.*;
import com.macro.mall.portal.dao.MemberOrderDao;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class MemberOrders {
    private final MemberOrderDao search;
    private final OmsOrderMapper orders;
    private final OmsOrderItemMapper items;

    public MemberOrders(MemberOrderDao search, OmsOrderMapper orders, OmsOrderItemMapper items) {
        this.search = search;
        this.orders = orders;
        this.items = items;
    }

    public record Filter(
            String number,
            String suffix,
            Integer status,
            Date start,
            Date end,
            BigDecimal min,
            BigDecimal max,
            Long product,
            String keyword,
            int page,
            int size) {}

    public record Purchase(OmsOrder order, List<OmsOrderItem> items) {}

    public record Page(List<Purchase> purchases, boolean more) {}

    public static OmsOrderExample owned(long owner, List<Long> ids) {
        var q = new OmsOrderExample();
        q.createCriteria().andIdIn(ids).andMemberIdEqualTo(owner).andDeleteStatusEqualTo(0);
        return q;
    }

    public Page list(long owner, Filter f) {
        if (f.page() < 1 || f.page() > 100000 || f.size() < 1 || f.size() > 20)
            throw new IllegalArgumentException();
        var ids = search.selectPage(owner, f, (f.page() - 1) * f.size(), f.size() + 1);
        var result = read(owner, ids.stream().limit(f.size()).toList(), true);
        return new Page(result, ids.size() > f.size());
    }

    public List<Purchase> read(long owner, List<Long> ids, boolean includeItems) {
        if (ids.isEmpty()) return List.of();
        var visible =
                orders.selectByExample(owned(owner, ids)).stream()
                        .collect(Collectors.toMap(OmsOrder::getId, o -> o));
        if (visible.isEmpty()) return List.of();
        var q = new OmsOrderItemExample();
        q.createCriteria().andOrderIdIn(new ArrayList<>(visible.keySet()));
        q.setOrderByClause("id asc");
        Map<Long, List<OmsOrderItem>> lines =
                includeItems
                        ? items.selectByExample(q).stream()
                                .collect(Collectors.groupingBy(OmsOrderItem::getOrderId))
                        : Map.of();
        return ids.stream()
                .filter(visible::containsKey)
                .map(id -> new Purchase(visible.get(id), lines.getOrDefault(id, List.of())))
                .toList();
    }
}
