package com.macro.mall.portal.service;

import static org.junit.jupiter.api.Assertions.*;

import com.macro.mall.transaction.ReturnAmountCalculator;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

class ReturnAmountTest {
    @Test
    void rounding() {
        var amount = new BigDecimal("100.00");
        for (int n = 0; n < 3; n++)
            assertEquals(
                    n == 1 ? "33.34" : "33.33",
                    ReturnAmountCalculator.allocate(amount, 3, n, 1).toPlainString());
        assertEquals(amount, ReturnAmountCalculator.allocate(amount, 3, 0, 3));
        assertThrows(
                IllegalArgumentException.class,
                () -> ReturnAmountCalculator.allocate(amount, 3, 2, 2));
    }
}
