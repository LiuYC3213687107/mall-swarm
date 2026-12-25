package com.macro.mall.portal.controller;

import com.macro.mall.model.*;
import com.macro.mall.portal.service.*;
import com.macro.mall.portal.service.MemberOrders.*;
import com.macro.mall.portal.service.OrderGrants.*;
import com.macro.mall.transaction.OrderCloseService.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@RequestMapping("/order")
@ConditionalOnProperty(name = "nova.orders.enabled", havingValue = "true")
public class AgentOrderController {
    @org.springframework.beans.factory.annotation.Autowired
    private com.macro.mall.transaction.OrderCloseService transitions;

    private final OrderGrants grants;
    private final MemberOrders orders;
    private final String agentKey, toolsKey;

    public AgentOrderController(
            OrderGrants grants,
            MemberOrders orders,
            @Value("${NOVA_AGENT_EXCHANGE_KEY}") String agentKey,
            @Value("${NOVA_TOOLS_EXCHANGE_KEY}") String toolsKey) {
        this.grants = grants;
        this.orders = orders;
        this.agentKey = OrderGrants.valid(agentKey);
        this.toolsKey = OrderGrants.valid(toolsKey);
        if (agentKey.equals(toolsKey))
            throw new IllegalStateException("Distinct audiences required");
    }

    private void service(String actual, String expected) {
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8)))
            throw new Rejected(403);
    }

    private Map<String, Object> ok(Object data) {
        return Map.of("code", 200, "data", data);
    }

    @ExceptionHandler(Rejected.class)
    public Map<String, Object> reject(Rejected failure) {
        return Map.of("code", failure.code);
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public Map<String, Object> unavailable() {
        return Map.of("code", 503);
    }

    public record Request(String session, Set<String> scopes) {}

    @PostMapping("/delegate")
    public Object issue(@RequestBody Request request) {
        return ok(Map.of("ticket", grants.issue(request.session, request.scopes)));
    }

    public record Exchange(String ticket, String session) {}

    @PostMapping("/agent/exchange")
    public Object exchange(
            @RequestHeader("X-Nova-Service") String key, @RequestBody Exchange request) {
        service(key, agentKey);
        return ok(grants.exchange(request.ticket, request.session));
    }

    public record AccessRequest(String grant, String session, String task, String scope) {}

    @PostMapping("/agent/access")
    public Object access(
            @RequestHeader("X-Nova-Service") String key, @RequestBody AccessRequest request) {
        service(key, toolsKey);
        return ok(grants.access(request.grant, request.session, request.task, request.scope));
    }

    private static String mask(String value) {
        if (value == null || value.length() <= 4) return "****";
        return "****" + value.substring(value.length() - 4);
    }

    private static String time(Date d) {
        return d == null ? null : d.toInstant().toString();
    }

    private Map<String, Object> project(
            Purchase purchase, String ref, String level, Access access) {
        var o = purchase.order();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_ref", ref);
        out.put("number", mask(o.getOrderSn()));
        out.put("status", o.getStatus());
        out.put("created", time(o.getCreateTime()));
        out.put("pay", o.getPayAmount());
        out.put("count", purchase.items().stream().mapToInt(i -> i.getProductQuantity()).sum());
        if (!level.equals("PAYMENT"))
            out.put(
                    "lines",
                    purchase.items().stream()
                            .map(
                                    i -> {
                                        Map<String, Object> line = new LinkedHashMap<>();
                                        line.put("name", i.getProductName());
                                        line.put("quantity", i.getProductQuantity());
                                        if (!level.equals("SUMMARY")) {
                                            if (i.getProductSkuId() != null && i.getId() != null)
                                                line.put(
                                                        "lineRef",
                                                        grants.line(
                                                                access,
                                                                ref,
                                                                o.getId(),
                                                                i.getId(),
                                                                i.getProductSkuId()));
                                            line.put("product", i.getProductId());
                                            line.put("sku", i.getProductSkuId());
                                            line.put("price", i.getProductPrice());
                                            line.put("spec", i.getProductAttr());
                                        }
                                        return line;
                                    })
                            .toList());
        if (level.equals("PAYMENT") || level.equals("DETAIL")) {
            out.put("total", o.getTotalAmount());
            out.put("freight", o.getFreightAmount());
            out.put("promotion", o.getPromotionAmount());
            out.put("coupon", o.getCouponAmount());
            out.put("integration", o.getIntegrationAmount());
            out.put("discount", o.getDiscountAmount());
            out.put("paidAt", time(o.getPaymentTime()));
            out.put("payType", o.getPayType());
        }
        return out;
    }

    public record Query(String access, Filter filter, String ref, String level) {}

    @PostMapping("/agent/{action:search|detail|logistics}")
    public Object query(
            @RequestHeader("X-Nova-Service") String key,
            @PathVariable String action,
            @RequestBody Query q) {
        service(key, toolsKey);
        boolean logistics = action.equals("logistics");
        Access a = grants.verify(q.access, logistics ? OrderGrants.TRACK : OrderGrants.READ);
        long owner = a.grant().owner();
        if (action.equals("search")) {
            var page = orders.list(owner, q.filter);
            String batch = OrderGrants.random();
            var rows =
                    page.purchases().stream()
                            .map(
                                    p ->
                                            project(
                                                    p,
                                                    grants.reference(a, batch, p.order().getId()),
                                                    "SUMMARY",
                                                    a))
                            .toList();
            return ok(Map.of("batch", batch, "rows", rows, "more", page.more()));
        }
        long id = grants.resolve(a, q.ref);
        var result = orders.read(owner, List.of(id), !logistics);
        if (result.isEmpty()) throw new Rejected(404);
        if (!logistics) {
            if (q.level == null
                    || !Set.of("SUMMARY", "DETAIL", "ITEMS", "PAYMENT").contains(q.level))
                throw new Rejected(403);
            return ok(project(result.get(0), q.ref, q.level, a));
        }
        OmsOrder o = result.get(0).order();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", o.getStatus());
        data.put("carrier", o.getDeliveryCompany());
        data.put("tracking", o.getDeliverySn() == null ? null : mask(o.getDeliverySn()));
        data.put("shipped", time(o.getDeliveryTime()));
        data.put("received", time(o.getReceiveTime()));
        return ok(data);
    }

    @Value("${nova.cancellation.enabled:false}")
    private boolean enabled;

    public record Command(
            String access,
            String ref,
            Reason reason,
            UUID operation,
            Long version,
            String digest) {}

    @PostMapping("/agent/cancellation/{action:preview|execute}")
    public Object cancel(
            @RequestHeader("X-Nova-Service") String key,
            @PathVariable String action,
            @RequestBody Command q) {
        service(key, toolsKey);
        if (!enabled) throw new Rejected(403);
        var auth = grants.verify(q.access, OrderGrants.CANCEL);
        long owner = auth.grant().owner(), id = grants.resolve(auth, q.ref);
        try {
            if (action.equals("preview")) return ok(transitions.preview(id, owner, q.reason));
            return ok(
                    transitions.close(
                            id,
                            owner,
                            Source.AGENT,
                            q.reason,
                            q.operation,
                            q.version,
                            q.digest,
                            "AGENT"));
        } catch (Invisible e) {
            throw new Rejected(404);
        } catch (Conflict e) {
            throw new Rejected(409);
        }
    }

    @PostMapping("/agent/operations/result")
    public Object result(@RequestHeader("X-Nova-Service") String key, @RequestBody Command q) {
        service(key, toolsKey);
        if (q.operation == null) throw new Rejected(403);
        return ok(transitions.result(q.operation, OrderGrants.valid(q.digest)));
    }
}
