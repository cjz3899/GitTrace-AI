package com.junzhecai.gittrace.api;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class PageCursor {

    private final SecretKeySpec key;

    PageCursor(@Value("${gittrace.api.admin-token:}") String secret) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("gittrace-cursor\n" + secret).getBytes(StandardCharsets.UTF_8));
            key = new SecretKeySpec(hash, "HmacSHA256");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String encode(String scope, String... values) {
        String payload = scope + "\n" + Instant.now().plusSeconds(900).getEpochSecond() + "\n"
                + String.join("\n", values);
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(body) + "." + encoder.encodeToString(sign(body));
    }

    String[] decode(String scope, String cursor, int fields) {
        if (cursor == null) {
            return null;
        }
        if (cursor.length() > 4096) {
            throw invalid();
        }
        try {
            String[] parts = cursor.split("\\.", -1);
            if (parts.length != 2) {
                throw invalid();
            }
            var decoder = Base64.getUrlDecoder();
            byte[] payload = decoder.decode(parts[0]);
            if (!MessageDigest.isEqual(sign(payload), decoder.decode(parts[1]))) {
                throw invalid();
            }
            String[] claims = new String(payload, StandardCharsets.UTF_8).split("\n", -1);
            if (claims.length != fields + 2 || !scope.equals(claims[0])) {
                throw invalid();
            }
            if (Instant.now().getEpochSecond() >= Long.parseLong(claims[1])) {
                throw new ApiFailure(HttpStatus.GONE, "CURSOR_EXPIRED", "分页游标已过期");
            }
            return java.util.Arrays.copyOfRange(claims, 2, claims.length);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private byte[] sign(byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private ApiFailure invalid() {
        return new ApiFailure(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "分页游标无效");
    }
}
