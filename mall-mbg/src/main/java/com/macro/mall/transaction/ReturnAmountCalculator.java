package com.macro.mall.transaction;

import com.macro.mall.model.*;

import java.math.*;
import java.util.*;

public final class ReturnAmountCalculator {
    private ReturnAmountCalculator() {}

    private static BigDecimal amount(BigDecimal n) {
        if (n == null || n.signum() < 0) throw new IllegalArgumentException();
        return n.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static BigDecimal allocate(BigDecimal total, int count, int used, int quantity) {
        if (count <= 0 || used < 0 || quantity < 1 || used > count - quantity)
            throw new IllegalArgumentException();
        var unit = amount(total);
        return unit.multiply(BigDecimal.valueOf(used + quantity))
                .divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP)
                .subtract(
                        unit.multiply(BigDecimal.valueOf(used))
                                .divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP));
    }

    public static BigDecimal verify(OmsOrder order, List<OmsOrderItem> lines) {
        var sum = BigDecimal.ZERO;
        if (order.getDiscountAmount() != null && order.getDiscountAmount().signum() != 0)
            throw new IllegalArgumentException();
        for (var l : lines) {
            var real =
                    amount(l.getProductPrice())
                            .subtract(amount(l.getPromotionAmount()))
                            .subtract(amount(l.getCouponAmount()))
                            .subtract(amount(l.getIntegrationAmount()));
            if (l.getProductQuantity() == null
                    || l.getProductQuantity() < 1
                    || real.compareTo(amount(l.getRealAmount())) != 0)
                throw new IllegalArgumentException();
            sum = sum.add(real.multiply(BigDecimal.valueOf(l.getProductQuantity())));
        }
        if (sum.add(amount(order.getFreightAmount())).compareTo(amount(order.getPayAmount())) != 0)
            throw new IllegalArgumentException();
        return sum;
    }
}
