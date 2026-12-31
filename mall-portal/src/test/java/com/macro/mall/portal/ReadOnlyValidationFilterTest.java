package com.macro.mall.portal;

import com.macro.mall.portal.config.ReadOnlyValidationFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReadOnlyValidationFilterTest {
    @Test
    void previewsOnly() throws Exception {
        check("POST", "/order/agent/cancellation/preview", true);
        check("POST", "/returnApply/agent/preview", true);
        check("GET", "/product/detail/37", true);
        check("POST", "/order/agent/cancellation/execute", false);
        check("POST", "/returnApply/agent/submit", false);
        check("DELETE", "/product/detail/37", false);
        check("POST", "/order/agent/cancellation/preview/../execute", false);
    }

    private void check(String method, String path, boolean allowed) throws Exception {
        var chain = new MockFilterChain();
        var response = new MockHttpServletResponse();
        new ReadOnlyValidationFilter().doFilter(new MockHttpServletRequest(method, path), response, chain);
        assertEquals(allowed ? 200 : 403, response.getStatus(), path);
        assertEquals(allowed, chain.getRequest() != null, path);
    }
}
