package com.macro.mall.portal.controller;

import com.macro.mall.common.api.CommonResult;
import com.macro.mall.portal.service.ProductReadService;
import com.macro.mall.portal.service.ProductReadService.*;

import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/product")
public class ProductReadController {
    private final ProductReadService reads;

    public ProductReadController(ProductReadService reads) {
        this.reads = reads;
    }

    @GetMapping("/dictionary")
    public CommonResult<ProductReadService.Dictionary> dictionary() {
        return CommonResult.success(reads.dictionary());
    }

    @PostMapping("/batchSummary")
    public CommonResult<List<Summary>> summaries(@RequestBody List<Long> ids) {
        if (ids.isEmpty() || ids.size() > 30 || ids.stream().anyMatch(id -> id == null || id <= 0))
            return CommonResult.validateFailed("invalid product list");
        return CommonResult.success(reads.summaries(ids.stream().distinct().toList()));
    }

    @PostMapping("/skuAvailability")
    public CommonResult<List<Availability>> availability(@RequestBody List<Selection> selections) {
        if (selections.isEmpty()
                || selections.size() > 100
                || selections.stream()
                        .anyMatch(
                                s ->
                                        s == null
                                                || s.productId() <= 0
                                                || s.skuId() <= 0
                                                || s.quantity() < 1
                                                || s.quantity() > 999))
            return CommonResult.validateFailed("invalid selections");
        return CommonResult.success(reads.availability(selections.stream().distinct().toList()));
    }
}
