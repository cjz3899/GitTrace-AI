package com.junzhecai.gittrace.api;

import org.springframework.http.HttpStatus;

final class ApiFailure extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    ApiFailure(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    static ApiFailure missing() {
        return new ApiFailure(HttpStatus.NOT_FOUND, "NOT_FOUND", "找不到指定资源");
    }

    static ApiFailure conflict(String code, String message) {
        return new ApiFailure(HttpStatus.CONFLICT, code, message);
    }
}
