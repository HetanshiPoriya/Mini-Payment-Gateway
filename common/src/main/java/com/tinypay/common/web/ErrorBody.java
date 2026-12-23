package com.tinypay.common.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public record ErrorBody(Detail error) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Detail(String code, String reason, String description, String field,
                         @JsonProperty("request_id") String requestId) {}

    public static ErrorBody of(String code, String reason, String description, String field, String requestId) {
        return new ErrorBody(new Detail(code, reason, description, field, requestId));
    }
}
