package com.tinypay.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.Headers;
import com.tinypay.common.Hmac;
import com.tinypay.common.Ids;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the request ID and merchant into the log context, and rejects any call to a protected path
 * that did not come through the gateway or from another TinyPay service.
 */
public class GatewayTrustFilter extends OncePerRequestFilter {

    private final String internalToken;
    private final ObjectMapper json;

    public GatewayTrustFilter(String internalToken, ObjectMapper json) {
        this.internalToken = internalToken;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = request.getHeader(Headers.REQUEST_ID);
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,64}")) {
            requestId = Ids.of("req");
        }
        MDC.put("request_id", requestId);
        response.setHeader(Headers.REQUEST_ID, requestId);
        String merchantId = request.getHeader(Headers.MERCHANT_ID);
        if (merchantId != null) {
            MDC.put("merchant_id", merchantId);
        }
        try {
            String token = request.getHeader(Headers.INTERNAL_TOKEN);
            boolean trusted = token != null && Hmac.constantTimeEquals(internalToken, token);
            if (!trusted && !isOpen(request.getRequestURI())) {
                response.setStatus(403);
                response.setContentType("application/json");
                json.writeValue(response.getOutputStream(), ErrorBody.of("FORBIDDEN_ERROR", "not_via_gateway",
                        "Call TinyPay through the API gateway", null, requestId));
                return;
            }
            chain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }

    /** Health and metrics are read inside the network; the bank callback carries its own signature. */
    private static boolean isOpen(String path) {
        return path.startsWith("/actuator/") || path.equals("/internal/bank/upi-callback");
    }
}
