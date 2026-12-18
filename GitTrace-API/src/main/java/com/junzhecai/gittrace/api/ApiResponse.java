package com.junzhecai.gittrace.api;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import com.junzhecai.gittrace.repository.GitRepositoryReader.ContentUnavailable;
import com.junzhecai.gittrace.task.JobQueue.QueueFull;

@RestControllerAdvice
class ApiResponse {

    private static final Logger log = LoggerFactory.getLogger(ApiResponse.class);
    private static final String REQUEST_ID = ApiResponse.class.getName();

    static <T> Success<T> ok(HttpServletRequest request, T data) {
        return new Success<>(data, requestId(request));
    }

    @ExceptionHandler(ApiFailure.class)
    ResponseEntity<Failure> known(HttpServletRequest request, ApiFailure failure) {
        return error(request, failure.status(), failure.code(), failure.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class, ServletRequestBindingException.class})
    ResponseEntity<Failure> invalid(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请求参数无效");
    }

    @ExceptionHandler(ContentUnavailable.class)
    ResponseEntity<Failure> unavailable(HttpServletRequest request, ContentUnavailable failure) {
        HttpStatus status = switch (failure.status()) {
            case SENSITIVE_CONTENT -> HttpStatus.FORBIDDEN;
            case FILE_TOO_LARGE, PATCH_TOO_LARGE -> HttpStatus.PAYLOAD_TOO_LARGE;
            default -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        return error(request, status, failure.status().name(), "源码内容无法读取");
    }

    @ExceptionHandler(QueueFull.class)
    ResponseEntity<Failure> full(HttpServletRequest request) {
        return error(request, HttpStatus.TOO_MANY_REQUESTS, "JOB_QUEUE_FULL", "后台任务队列已满");
    }

    @ExceptionHandler(IOException.class)
    ResponseEntity<Failure> io(HttpServletRequest request) {
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "GIT_READ_FAILED", "暂时无法读取 Git 数据");
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<Failure> database(HttpServletRequest request, Exception failure) {
        log.warn("请求 {} 的数据库操作失败，异常类型为 {}", requestId(request), failure.getClass().getSimpleName());
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "DATASTORE_UNAVAILABLE", "暂时无法访问数据存储");
    }

    private ResponseEntity<Failure> error(HttpServletRequest request, HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new Failure(new ErrorBody(code, message), requestId(request)));
    }

    private static String requestId(HttpServletRequest request) {
        if (request.getAttribute(REQUEST_ID) instanceof String id) {
            return id;
        }
        String id = UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID, id);
        return id;
    }

    record Success<T>(T data, String requestId) {
    }

    record Failure(ErrorBody error, String requestId) {
    }

    record ErrorBody(String code, String message) {
    }
}
