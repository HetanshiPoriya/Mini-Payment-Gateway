package com.tinypay.common.web;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> business(ApiException e) {
        return ResponseEntity.status(e.status()).body(e.toBody(requestId()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorBody> badParameter(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest().body(ErrorBody.of("BAD_REQUEST_ERROR", "invalid_parameter",
                "Invalid value for " + e.getName(), e.getName(), requestId()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception e) {
        log.error("Unhandled error", e);
        return ResponseEntity.internalServerError().body(ErrorBody.of("SERVER_ERROR", "internal_error",
                "Something went wrong on our side", null, requestId()));
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        FieldError first = e.getBindingResult().getFieldError();
        String field = first == null ? null
                : ((PropertyNamingStrategies.SnakeCaseStrategy) PropertyNamingStrategies.SNAKE_CASE)
                        .translate(first.getField());
        String message = first == null ? "Invalid request" : field + " " + first.getDefaultMessage();
        return ResponseEntity.badRequest().body(
                ErrorBody.of("BAD_REQUEST_ERROR", "validation_failed", message, field, requestId()));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String code = status.is5xxServerError() ? "SERVER_ERROR"
                : status.value() == 404 ? "NOT_FOUND_ERROR" : "BAD_REQUEST_ERROR";
        String description = status.value() == 404 ? "No such resource" : "The request could not be read";
        return ResponseEntity.status(status).headers(headers).body(
                ErrorBody.of(code, "invalid_request", description, null, requestId()));
    }

    static String requestId() {
        return MDC.get("request_id");
    }
}
