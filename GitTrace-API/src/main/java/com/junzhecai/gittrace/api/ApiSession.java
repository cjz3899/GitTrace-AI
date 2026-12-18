package com.junzhecai.gittrace.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
class ApiSession implements WebMvcConfigurer, HandlerInterceptor {

    private static final String CSRF = ApiSession.class.getName() + ".csrf";
    private final String adminToken;
    private Instant resetAt = Instant.EPOCH;
    private int attempts;

    ApiSession(@Value("${gittrace.api.admin-token:}") String adminToken) {
        this.adminToken = adminToken;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/v1/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if (adminToken.isBlank()) {
            throw new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "ADMIN_NOT_CONFIGURED", "尚未配置管理员凭据");
        }
        String loginPath = request.getContextPath() + "/api/v1/session";
        if ("POST".equals(request.getMethod()) && loginPath.equals(request.getRequestURI())) {
            return true;
        }
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(CSRF) instanceof String token)) {
            throw unauthorized();
        }
        if (!"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                && !equalsToken(token, request.getHeader("X-CSRF-Token"))) {
            throw new ApiFailure(HttpStatus.FORBIDDEN, "CSRF_INVALID", "会话校验令牌无效");
        }
        return true;
    }

    String login(HttpServletRequest request, String token) {
        verifyLogin(token);
        var old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        String csrf = UUID.randomUUID().toString();
        request.getSession(true).setAttribute(CSRF, csrf);
        return csrf;
    }

    private synchronized void verifyLogin(String token) {
        Instant now = Instant.now();
        if (!now.isBefore(resetAt)) {
            resetAt = now.plusSeconds(60);
            attempts = 0;
        }
        if (attempts >= 10) {
            throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_RATE_LIMIT", "登录尝试过多");
        }
        if (!equalsToken(adminToken, token)) {
            attempts++;
            throw unauthorized();
        }
        attempts = 0;
    }

    private static boolean equalsToken(String expected, String supplied) {
        return supplied != null && supplied.length() <= 4096
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static ApiFailure unauthorized() {
        return new ApiFailure(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "需要有效的管理员会话");
    }
}
