package com.macro.mall.portal.controller;

import com.macro.mall.portal.service.*;
import com.macro.mall.portal.service.OrderGrants.*;
import com.macro.mall.portal.service.ReturnApplications.*;
import com.macro.mall.portal.util.StpMemberUtil;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@RequestMapping("/returnApply")
@ConditionalOnProperty(name = "nova.orders.enabled", havingValue = "true")
public class AgentReturnController {
    final ReturnApplications returns;
    final OrderGrants grants;
    final ReturnProofs proofs;
    final String key;

    @Value("${nova.returns.enabled:false}")
    boolean enabled;

    public AgentReturnController(
            ReturnApplications returns,
            OrderGrants grants,
            ReturnProofs proofs,
            @Value("${NOVA_TOOLS_EXCHANGE_KEY}") String key) {
        this.returns = returns;
        this.grants = grants;
        this.proofs = proofs;
        this.key = OrderGrants.valid(key);
    }

    public record Command(
            String access,
            String ref,
            Integer quantity,
            Long reason_id,
            String form_ref,
            UUID operation,
            String digest,
            String order_ref,
            String return_ref,
            Integer status,
            Integer page,
            Integer page_size) {}

    @ExceptionHandler(Rejected.class)
    public Object fail(Rejected e) {
        return Map.of("code", e.code);
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public Object unavailable(org.springframework.dao.DataAccessException e) {
        org.slf4j.LoggerFactory.getLogger(AgentReturnController.class)
                .warn(
                        "Return store unavailable: {} {}",
                        e.getClass().getSimpleName(),
                        e.getMostSpecificCause().getClass().getSimpleName());
        return Map.of("code", 503);
    }

    private Object ok(Object data) {
        return Map.of("code", 200, "data", data);
    }

    private void service(String token) {
        if (!MessageDigest.isEqual(
                key.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8)))
            throw new Rejected(403);
    }

    @PostMapping(
            value = "/draft",
            consumes = {"application/x-www-form-urlencoded", "multipart/form-data"})
    public Object draft(
            jakarta.servlet.http.HttpServletRequest request,
            @RequestParam String line_ref,
            @RequestParam String name,
            @RequestParam String phone,
            @RequestParam(required = false) String description,
            @RequestParam(required = false) List<MultipartFile> files) {
        if (!enabled) throw new Rejected(403);
        if (request.getQueryString() != null) throw new Rejected(400);
        var line = grants.memberLine(line_ref);
        new Form(name, phone, description, "");
        var objects = proofs.store(files);
        try {
            return ok(
                    Map.of(
                            "form_ref",
                            returns.draft(line, new Form(name, phone, description, objects))));
        } catch (RuntimeException e) {
            proofs.remove(objects);
            throw e;
        }
    }

    @PostMapping("/mine")
    public Object mine(@RequestBody Command q) {
        if (!enabled) throw new Rejected(403);
        return ok(
                returns.query(
                        StpMemberUtil.getLoginIdAsLong(),
                        null,
                        q.return_ref,
                        q.status,
                        q.page == null ? 1 : q.page,
                        q.page_size == null ? 10 : q.page_size));
    }

    @PostMapping("/agent/operations/result")
    public Object result(@RequestHeader("X-Nova-Service") String token, @RequestBody Command q) {
        service(token);
        if (q.operation == null) throw new Rejected(400);
        return ok(returns.result(q.operation, OrderGrants.valid(q.digest)));
    }

    @PostMapping("/agent/{action:preview|submit|search|detail}")
    public Object invoke(
            @RequestHeader("X-Nova-Service") String token,
            @PathVariable String action,
            @RequestBody Command q) {
        service(token);
        if (!enabled) throw new Rejected(403);
        boolean read = action.equals("search") || action.equals("detail");
        var a = grants.verify(q.access, read ? OrderGrants.STATUS : OrderGrants.CREATE);
        if (read) {
            if (action.equals("detail") != (q.return_ref != null)) throw new Rejected(400);
            return ok(
                    returns.query(
                            a.grant().owner(),
                            q.order_ref == null ? null : grants.resolve(a, q.order_ref),
                            q.return_ref,
                            q.status,
                            q.page == null ? 1 : q.page,
                            q.page_size == null ? 10 : q.page_size));
        }
        if (!a.grant().scopes().contains(OrderGrants.READ)) throw new Rejected(403);
        var l = grants.resolveLine(a, q.ref);
        var request = new Request(q.quantity, q.reason_id, q.form_ref);
        if (action.equals("submit"))
            return ok(
                    returns.submit(l, request, q.operation, OrderGrants.valid(q.digest), "AGENT"));
        var v = returns.preview(l, request);
        return ok(
                Map.of(
                        "view",
                        v.data(),
                        "digest",
                        Objects.toString(v.digest(), ""),
                        "expires",
                        Math.min(a.grant().expires(), v.expires())));
    }
}
