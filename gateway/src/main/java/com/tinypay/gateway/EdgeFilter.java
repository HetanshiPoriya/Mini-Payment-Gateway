package com.tinypay.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tinypay.common.CommonProperties;
import com.tinypay.common.Headers;
import com.tinypay.common.Ids;
import com.tinypay.common.Tokens;
import com.tinypay.common.web.ErrorBody;
import com.tinypay.gateway.GatewayApplication.GatewayProperties;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * The front door. Works out who is calling, limits how often, and passes the result on in headers the
 * services trust. Anything a client sends under those names is dropped first.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class EdgeFilter implements WebFilter {

    private static final Logger log = LoggerFactory.getLogger(EdgeFilter.class);
    private static final URI DASHBOARD = URI.create("/app/index.html");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /**
     * Plain paths only. An encoded path such as /v1/%2e%2e/internal would match a public route here and
     * then be decoded to an internal one by the service behind us.
     */
    private static final Pattern SAFE_PATH = Pattern.compile("(?!.*\\.\\.)(?!.*//)/[A-Za-z0-9/_.\\-]*");

    private final GatewayProperties properties;
    private final String internalToken;
    private final Tokens tokens;
    private final KeyVerifier keys;
    private final RateLimiter limiter;
    private final ObjectMapper json;

    public EdgeFilter(GatewayProperties properties, CommonProperties common, Tokens tokens, KeyVerifier keys,
            RateLimiter limiter, ObjectMapper json) {
        this.properties = properties;
        this.internalToken = common.internalToken();
        this.tokens = tokens;
        this.keys = keys;
        this.limiter = limiter;
        this.json = json;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getURI().getRawPath();
        String given = request.getHeaders().getFirst(Headers.REQUEST_ID);
        String requestId = given != null && REQUEST_ID.matcher(given).matches() ? given : Ids.of("req");
        String ip = request.getRemoteAddress() == null ? "unknown"
                : request.getRemoteAddress().getAddress().getHostAddress();

        ServerWebExchange clean = with(exchange, h -> {
            h.remove(Headers.MERCHANT_ID);
            h.remove(Headers.ROLE);
            h.set(Headers.REQUEST_ID, requestId);
            h.set(Headers.CLIENT_IP, ip);
            h.set(Headers.INTERNAL_TOKEN, internalToken);
        });

        if (path == null || !SAFE_PATH.matcher(path).matches()) {
            return refuse(clean, requestId, 400, "BAD_REQUEST_ERROR", "invalid_path", "The path is not valid");
        }
        if (path.equals("/")) {
            clean.getResponse().setStatusCode(HttpStatus.FOUND);
            clean.getResponse().getHeaders().setLocation(DASHBOARD);
            return clean.getResponse().setComplete();
        }
        Mono<Void> result;
        if (path.startsWith("/v1/")) {
            result = merchantApi(clean, chain, requestId, ip);
        } else if (path.startsWith("/dashboard/auth/")) {
            result = limited(clean, chain, requestId, "login:" + ip, properties.loginRequestsPerMinute());
        } else if (path.startsWith("/dashboard/") || path.startsWith("/admin/")) {
            result = dashboard(clean, chain, requestId, path.startsWith("/admin/"));
        } else if (path.startsWith("/checkout")) {
            result = limited(clean, chain, requestId, "checkout:" + ip, properties.checkoutRequestsPerMinute());
        } else {
            result = chain.filter(clean); // the dashboard's own pages, or no route at all
        }
        return result.onErrorResume(e -> !clean.getResponse().isCommitted()
                && !(e instanceof org.springframework.web.server.ResponseStatusException), e -> {
            log.error("Request {} failed", requestId, e);
            return refuse(clean, requestId, 502, "GATEWAY_ERROR", "service_unavailable",
                    "The service is not available right now. Please try again.");
        });
    }

    private Mono<Void> merchantApi(ServerWebExchange exchange, WebFilterChain chain, String requestId, String ip) {
        String[] credentials = basic(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (credentials == null) {
            return refuseKey(exchange, requestId);
        }
        // The limit is keyed by address too, so nobody can use up another merchant's quota with wrong secrets.
        return limiter.allow(credentials[0] + ":" + ip, properties.keyRequestsPerMinute()).flatMap(ok -> {
            if (!ok) {
                return refuseRate(exchange, requestId);
            }
            return keys.merchantOf(credentials[0], credentials[1]).map(java.util.Optional::of)
                    .defaultIfEmpty(java.util.Optional.empty())
                    .flatMap(merchant -> merchant.isEmpty() ? refuseKey(exchange, requestId)
                            : chain.filter(with(exchange, h -> {
                                h.set(Headers.MERCHANT_ID, merchant.get());
                                h.remove(HttpHeaders.AUTHORIZATION);
                            })));
        });
    }

    private Mono<Void> dashboard(ServerWebExchange exchange, WebFilterChain chain, String requestId, boolean admin) {
        String header = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
        var claims = tokens.verify(Tokens.DASHBOARD, token);
        if (claims.isEmpty()) {
            return refuse(exchange, requestId, 401, "AUTHENTICATION_ERROR", "login_required", "Please log in");
        }
        String role = claims.get().get("role", String.class);
        if (admin && !"ADMIN".equals(role)) {
            return refuse(exchange, requestId, 403, "FORBIDDEN_ERROR", "admin_only", "Only administrators can do this");
        }
        return chain.filter(with(exchange, h -> {
            h.set(Headers.MERCHANT_ID, claims.get().getSubject());
            h.set(Headers.ROLE, role);
            h.remove(HttpHeaders.AUTHORIZATION);
        }));
    }

    private Mono<Void> limited(ServerWebExchange exchange, WebFilterChain chain, String requestId, String who,
            int perMinute) {
        return limiter.allow(who, perMinute)
                .flatMap(ok -> ok ? chain.filter(exchange) : refuseRate(exchange, requestId));
    }

    private Mono<Void> refuseKey(ServerWebExchange exchange, String requestId) {
        return refuse(exchange, requestId, 401, "AUTHENTICATION_ERROR", "invalid_api_key",
                "Send a valid key_id and key_secret with HTTP Basic authentication");
    }

    private Mono<Void> refuseRate(ServerWebExchange exchange, String requestId) {
        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, "60");
        return refuse(exchange, requestId, 429, "RATE_LIMIT_ERROR", "too_many_requests",
                "Too many requests. Wait a minute and try again.");
    }

    private Mono<Void> refuse(ServerWebExchange exchange, String requestId, int status, String code, String reason,
            String description) {
        var response = exchange.getResponse();
        response.setRawStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set(Headers.REQUEST_ID, requestId);
        try {
            byte[] body = json.writeValueAsBytes(ErrorBody.of(code, reason, description, null, requestId));
            return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
        } catch (JsonProcessingException e) {
            return Mono.error(e);
        }
    }

    private static ServerWebExchange with(ServerWebExchange exchange, Consumer<HttpHeaders> headers) {
        return exchange.mutate().request(r -> r.headers(headers)).build();
    }

    private static String[] basic(String header) {
        if (header == null || !header.startsWith("Basic ")) {
            return null;
        }
        try {
            String[] parts = new String(Base64.getDecoder().decode(header.substring(6).trim()),
                    StandardCharsets.UTF_8).split(":", 2);
            return parts.length == 2 && parts[0].matches("[A-Za-z0-9_]{1,40}") && !parts[1].isEmpty() ? parts : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
