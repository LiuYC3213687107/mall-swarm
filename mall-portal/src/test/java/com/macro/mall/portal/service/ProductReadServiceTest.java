package com.macro.mall.portal.service;

import static org.junit.jupiter.api.Assertions.*;

import com.macro.mall.model.*;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Date;

class ProductReadServiceTest {
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void lockedAndInsufficient() {
        var s = new PmsSkuStock();
        s.setProductId(1L);
        s.setId(2L);
        s.setStock(10);
        s.setLowStock(2);
        s.setLockStock(8);
        assertEquals("LOW_STOCK", ProductReadService.offer(s, 3, now).status());
        assertFalse(ProductReadService.offer(s, 3, now).satisfied());
        assertTrue(ProductReadService.offer(s, 2, now).satisfied());
        s.setLockStock(10);
        assertEquals("OUT_OF_STOCK", ProductReadService.offer(s, 1, now).status());
        s.setLockStock(0);
        assertEquals("IN_STOCK", ProductReadService.offer(s, 1, now).status());
    }

    @Test
    void incompleteOrInvalidStockIsUnknown() {
        var s = new PmsSkuStock();
        s.setProductId(1L);
        s.setId(2L);
        s.setStock(3);
        for (Integer lock : new Integer[] {null, -1, 4}) {
            s.setLockStock(lock);
            var result = ProductReadService.offer(s, 1, now);
            assertEquals("UNKNOWN", result.status());
            assertNull(result.satisfied());
        }
    }

    @Test
    void onlyUnconditionalValidOffers() {
        var p = new PmsProduct();
        var s = new PmsSkuStock();
        p.setPromotionType(1);
        p.setPromotionStartTime(Date.from(now));
        p.setPromotionEndTime(Date.from(now.plusSeconds(5)));
        p.setPromotionPerLimit(0);
        s.setPrice(BigDecimal.TEN);
        s.setPromotionPrice(BigDecimal.ONE);
        assertEquals(BigDecimal.ONE, ProductReadService.promotion(p, s, now));
        assertNull(ProductReadService.promotion(p, s, now.plusSeconds(5)));
        p.setPromotionPerLimit(1);
        assertNull(ProductReadService.promotion(p, s, now));
    }
}
