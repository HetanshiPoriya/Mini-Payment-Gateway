package com.tinypay.common.web;

import com.tinypay.common.Headers;
import java.net.http.HttpClient;
import java.time.Duration;
import org.slf4j.MDC;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** Builds HTTP clients for service-to-service calls: short timeouts, internal token, request ID. */
public class InternalClients {

    private final RestClient.Builder builder;
    private final String internalToken;

    public InternalClients(RestClient.Builder builder, String internalToken) {
        this.builder = builder;
        this.internalToken = internalToken;
    }

    public RestClient create(String baseUrl) {
        return create(baseUrl, internalToken, Duration.ofSeconds(5));
    }

    public RestClient create(String baseUrl, String token, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(readTimeout);
        return builder.clone().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeader(Headers.INTERNAL_TOKEN, token)
                .requestInterceptor((request, body, execution) -> {
                    String requestId = MDC.get("request_id");
                    if (requestId != null) {
                        request.getHeaders().set(Headers.REQUEST_ID, requestId);
                    }
                    return execution.execute(request, body);
                })
                .build();
    }
}
