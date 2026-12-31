package com.macro.mall.portal.config;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Explicit route allowlist for isolated L1 checks. Also require a SELECT-only DB user. */
@Component
@Order(Integer.MIN_VALUE + 1)
@ConditionalOnProperty(name = "nova.l1.read.only", havingValue = "true")
public class ReadOnlyValidationFilter extends OncePerRequestFilter {
    private static final Set<String> POST = Set.of(
            "/sso/login", "/order/delegate", "/order/agent/exchange", "/order/agent/access",
            "/order/agent/search", "/order/agent/detail", "/order/agent/logistics",
            "/order/agent/cancellation/preview", "/returnApply/agent/preview",
            "/returnApply/agent/search", "/returnApply/agent/detail",
            "/product/batchSummary", "/product/skuAvailability");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean allowed = switch (request.getMethod()) {
            case "POST" -> POST.contains(path);
            case "GET" -> path.equals("/actuator/health") || path.equals("/product/dictionary")
                    || path.matches("/product/detail/[1-9][0-9]{0,17}");
            default -> false;
        };
        if (!allowed) {
            response.setStatus(403);
            return;
        }
        chain.doFilter(request, response);
    }
}
