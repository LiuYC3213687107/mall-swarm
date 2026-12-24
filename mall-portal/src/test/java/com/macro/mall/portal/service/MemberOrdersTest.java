package com.macro.mall.portal.service;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class MemberOrdersTest {
    @Test
    void ownershipIsPartOfTheSameQuery() {
        var group = MemberOrders.owned(27, List.of(3L)).getOredCriteria();
        assertEquals(1, group.size());
        var clauses = group.get(0).getAllCriteria();
        assertEquals(
                List.of("id in", "member_id =", "delete_status ="),
                clauses.stream().map(c -> c.getCondition()).toList());
        assertEquals(27L, clauses.get(1).getValue());
        assertEquals(0, clauses.get(2).getValue());
    }

    @Test
    void rejectsInvalidReference() {
        assertThrows(OrderGrants.Rejected.class, () -> OrderGrants.valid("27"));
        assertEquals(64, OrderGrants.random().length());
    }
}
