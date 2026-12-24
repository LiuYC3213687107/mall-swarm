package com.macro.mall.portal.service;

import com.macro.mall.mapper.*;
import com.macro.mall.model.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/** Batch visibility and inventory projection. Never expose raw or reserved quantities. */
@Service
@Transactional(readOnly = true)
public class ProductReadService {
    private final PmsProductMapper products;
    private final PmsSkuStockMapper skus;
    private final PmsProductAttributeMapper attributes;
    private final PmsProductAttributeValueMapper values;

    private final PmsBrandMapper brands;
    private final PmsProductCategoryMapper categories;

    public record Label(Long id, String name, Long parentId) {}

    public record Dictionary(List<Label> brands, List<Label> categories) {}

    public Dictionary dictionary() {
        var b = new PmsBrandExample();
        b.createCriteria().andShowStatusEqualTo(1);
        var c = new PmsProductCategoryExample();
        c.createCriteria().andShowStatusEqualTo(1);
        return new Dictionary(
                brands.selectByExample(b).stream()
                        .map(x -> new Label(x.getId(), x.getName(), null))
                        .toList(),
                categories.selectByExample(c).stream()
                        .map(x -> new Label(x.getId(), x.getName(), x.getParentId()))
                        .toList());
    }

    public ProductReadService(
            PmsBrandMapper brands,
            PmsProductCategoryMapper categories,
            PmsProductMapper products,
            PmsSkuStockMapper skus,
            PmsProductAttributeMapper attributes,
            PmsProductAttributeValueMapper values) {
        this.brands = brands;
        this.categories = categories;
        this.products = products;
        this.skus = skus;
        this.attributes = attributes;
        this.values = values;
    }

    public record Selection(long productId, long skuId, int quantity) {}

    public record Availability(
            long productId,
            long skuId,
            int quantity,
            BigDecimal price,
            String status,
            Boolean satisfied,
            Instant observedAt) {}

    public record Variant(
            Long id, String spData, String pic, Availability offer, BigDecimal promotionPrice) {}

    public record Summary(
            Long id,
            String name,
            String pic,
            Long brandId,
            String brand,
            Long categoryId,
            String category,
            String subTitle,
            BigDecimal displayPrice,
            Integer promotionType,
            Map<String, String> parameters,
            List<Variant> variants) {}

    public static Availability offer(PmsSkuStock s, int quantity, Instant time) {
        Integer stock = s.getStock(), locked = s.getLockStock(), threshold = s.getLowStock();
        String status = "UNKNOWN";
        Boolean satisfied = null;
        if (stock != null && locked != null && stock >= 0 && locked >= 0 && locked <= stock) {
            int free = stock - locked;
            satisfied = free >= quantity;
            status =
                    free == 0
                            ? "OUT_OF_STOCK"
                            : threshold != null && free <= threshold ? "LOW_STOCK" : "IN_STOCK";
        }
        return new Availability(
                s.getProductId(), s.getId(), quantity, s.getPrice(), status, satisfied, time);
    }

    // Only unconditional single-item offers with a known validity window are comparable.
    public static BigDecimal promotion(PmsProduct p, PmsSkuStock sku, Instant now) {
        if (!Objects.equals(p.getPromotionType(), 1)
                || !Objects.equals(p.getPromotionPerLimit(), 0)
                || p.getPromotionStartTime() == null
                || p.getPromotionEndTime() == null
                || now.isBefore(p.getPromotionStartTime().toInstant())
                || !now.isBefore(p.getPromotionEndTime().toInstant())) return null;
        var price = sku.getPromotionPrice();
        return price != null
                        && price.signum() > 0
                        && sku.getPrice() != null
                        && price.compareTo(sku.getPrice()) <= 0
                ? price
                : null;
    }

    private List<PmsProduct> visible(List<Long> ids) {
        PmsProductExample query = new PmsProductExample();
        query.createCriteria().andIdIn(ids).andDeleteStatusEqualTo(0).andPublishStatusEqualTo(1);
        return products.selectByExample(query);
    }

    public List<Availability> availability(List<Selection> requested) {
        var visible =
                visible(requested.stream().map(Selection::productId).distinct().toList()).stream()
                        .map(PmsProduct::getId)
                        .collect(Collectors.toSet());
        if (visible.isEmpty()) return List.of();
        var query = new PmsSkuStockExample();
        query.createCriteria()
                .andIdIn(requested.stream().map(Selection::skuId).toList())
                .andProductIdIn(new ArrayList<>(visible));
        var rows =
                skus.selectByExample(query).stream()
                        .collect(Collectors.toMap(PmsSkuStock::getId, s -> s));
        var now = Instant.now();
        return requested.stream()
                .filter(
                        r ->
                                rows.containsKey(r.skuId())
                                        && Objects.equals(
                                                rows.get(r.skuId()).getProductId(), r.productId()))
                .map(r -> offer(rows.get(r.skuId()), r.quantity(), now))
                .toList();
    }

    public List<Summary> summaries(List<Long> ids) {
        var found = visible(ids);
        if (found.isEmpty()) return List.of();
        var keys = found.stream().map(PmsProduct::getId).toList();
        var query = new PmsSkuStockExample();
        query.createCriteria().andProductIdIn(keys);
        query.setOrderByClause("id asc");
        var byProduct =
                skus.selectByExample(query).stream()
                        .collect(Collectors.groupingBy(PmsSkuStock::getProductId));
        var now = Instant.now();
        var params = parameters(keys);
        return found.stream()
                .map(
                        p ->
                                new Summary(
                                        p.getId(),
                                        p.getName(),
                                        p.getPic(),
                                        p.getBrandId(),
                                        p.getBrandName(),
                                        p.getProductCategoryId(),
                                        p.getProductCategoryName(),
                                        p.getSubTitle(),
                                        p.getPrice(),
                                        p.getPromotionType(),
                                        params.getOrDefault(p.getId(), Map.of()),
                                        byProduct.getOrDefault(p.getId(), List.of()).stream()
                                                .map(
                                                        s ->
                                                                new Variant(
                                                                        s.getId(),
                                                                        s.getSpData(),
                                                                        s.getPic(),
                                                                        offer(s, 1, now),
                                                                        promotion(p, s, now)))
                                                .toList()))
                .toList();
    }

    private Map<Long, Map<String, String>> parameters(List<Long> ids) {
        var query = new PmsProductAttributeValueExample();
        query.createCriteria().andProductIdIn(ids);
        var rows = values.selectByExample(query);
        if (rows.isEmpty()) return Map.of();
        var defs = new PmsProductAttributeExample();
        defs.createCriteria()
                .andTypeEqualTo(1)
                .andIdIn(
                        rows.stream()
                                .map(PmsProductAttributeValue::getProductAttributeId)
                                .distinct()
                                .toList());
        var names =
                attributes.selectByExample(defs).stream()
                        .collect(
                                Collectors.toMap(
                                        PmsProductAttribute::getId, PmsProductAttribute::getName));
        Map<Long, Map<String, String>> result = new HashMap<>();
        for (var row : rows) {
            var name = names.get(row.getProductAttributeId());
            if (name != null && row.getValue() != null)
                result.computeIfAbsent(row.getProductId(), k -> new TreeMap<>())
                        .put(name, row.getValue());
        }
        return result;
    }
}
