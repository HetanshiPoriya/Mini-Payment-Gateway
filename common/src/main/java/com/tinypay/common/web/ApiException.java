package com.tinypay.common.web;

/** An expected business error with a stable code and reason that clients can act on. */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final String reason;
    private final String field;

    public ApiException(int status, String code, String reason, String description, String field) {
        super(description);
        this.status = status;
        this.code = code;
        this.reason = reason;
        this.field = field;
    }

    public static ApiException badRequest(String reason, String description, String field) {
        return new ApiException(400, "BAD_REQUEST_ERROR", reason, description, field);
    }

    public static ApiException unauthorized(String reason, String description) {
        return new ApiException(401, "AUTHENTICATION_ERROR", reason, description, null);
    }

    public static ApiException forbidden(String reason, String description) {
        return new ApiException(403, "FORBIDDEN_ERROR", reason, description, null);
    }

    public static ApiException notFound(String what) {
        return new ApiException(404, "NOT_FOUND_ERROR", what + "_not_found", "No such " + what, null);
    }

    public static ApiException conflict(String reason, String description) {
        return new ApiException(409, "CONFLICT_ERROR", reason, description, null);
    }

    public int status() { return status; }

    public String code() { return code; }

    public String reason() { return reason; }

    public String field() { return field; }

    public ErrorBody toBody(String requestId) {
        return ErrorBody.of(code, reason, getMessage(), field, requestId);
    }
}
