package com.sunbox.governance.api;

import java.util.Map;
import com.sunbox.governance.service.RuleViolation;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class Errors {
    @ExceptionHandler(RuleViolation.class)
    ResponseEntity<?> rule(RuleViolation error) {
        var response = ResponseEntity.status(error.status());
        if (error.status() == 401) {
            response.header("WWW-Authenticate", "Bearer");
        }
        return response.body(Map.of("detail", error.detail()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> invalidFields(MethodArgumentNotValidException error) {
        var issue = error.getBindingResult().getFieldError();
        String field = issue == null ? "body" : issue.getField().replaceAll("([A-Z])", "_$1").toLowerCase();
        return invalid(field);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class})
    ResponseEntity<?> invalidRequest(Exception error) {
        return invalid(error instanceof MissingRequestHeaderException header ? header.getHeaderName() : "body");
    }

    private ResponseEntity<?> invalid(String field) {
        return ResponseEntity.unprocessableEntity().body(Map.of("detail",
                Map.of("code", "invalid_request", "message", "请检查请求字段", "field", field)));
    }
}
