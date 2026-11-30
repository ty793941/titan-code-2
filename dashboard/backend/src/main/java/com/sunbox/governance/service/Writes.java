package com.sunbox.governance.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sunbox.governance.repository.Store;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Writes {
    private final Store store;
    private final ObjectMapper mapper;

    public Writes(Store store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }

    @Transactional
    public Map<String, Object> apply(String auth, String key, String operation, Object payload,
            Function<String, Map<String, Object>> action, Consumer<String> authorizeReplay) {
        String actor = requireActor(auth);
        if (key == null || !key.matches("[!-~]{1,128}")) {
            throw new RuleViolation(422, "invalid_key", "请提供有效幂等键", "Idempotency-Key");
        }

        String requestHash = digest(json(payload));
        store.execute("""
                INSERT INTO request_idempotency (member_id, operation, request_key, request_digest)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, actor, operation, key, requestHash);
        var prior = store.one("""
                SELECT request_digest, response::text AS response FROM request_idempotency
                WHERE member_id = ? AND operation = ? AND request_key = ? FOR UPDATE
                """, actor, operation, key);
        String saved = Store.text(prior, "response");
        if (saved != null) {
            authorizeReplay.accept(actor);
        }
        if (!requestHash.equals(prior.get("request_digest"))) {
            throw new RuleViolation(409, "idempotency_conflict", "幂等键已用于不同请求");
        }
        if (saved != null) {
            return response(saved);
        }
        var result = action.apply(actor);
        store.execute("""
                UPDATE request_idempotency SET response = CAST(? AS jsonb)
                WHERE member_id = ? AND operation = ? AND request_key = ?
                """, json(result), actor, operation, key);
        return result;
    }

    @Transactional
    public Map<String, Object> applyNode(String nodeId, String key, String operation, Object payload,
            Supplier<Map<String, Object>> authenticate, Function<Map<String, Object>, Map<String, Object>> action) {
        var node = authenticate.get();
        if (key == null || !key.matches("[!-~]{1,128}")) {
            throw new RuleViolation(422, "invalid_key", "请提供有效幂等键", "Idempotency-Key");
        }
        String requestHash = digest(json(payload));
        store.execute("""
                INSERT INTO node_request_idempotency (node_id, operation, request_key, request_digest)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, nodeId, operation, key, requestHash);
        var prior = store.one("""
                SELECT request_digest, response::text AS response FROM node_request_idempotency
                WHERE node_id = ? AND operation = ? AND request_key = ? FOR UPDATE
                """, nodeId, operation, key);
        if (!requestHash.equals(prior.get("request_digest"))) {
            throw new RuleViolation(409, "idempotency_conflict", "幂等键已用于不同请求");
        }
        String saved = Store.text(prior, "response");
        if (saved != null) {
            return response(saved);
        }
        var result = action.apply(node);
        store.execute("""
                UPDATE node_request_idempotency SET response = CAST(? AS jsonb)
                WHERE node_id = ? AND operation = ? AND request_key = ?
                """, json(result), nodeId, operation, key);
        return result;
    }

    public String requireActor(String auth) {
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) && auth.length() > 7) {
            var row = store.one("""
                    SELECT m.member_id FROM member_access_token t JOIN member m USING (member_id)
                    WHERE t.token_digest = ? AND m.active AND NOT t.revoked
                      AND (t.expires_at IS NULL OR t.expires_at > now())
                    FOR SHARE OF t, m
                    """, digest(auth.substring(7)));
            if (row != null) {
                return Store.text(row, "member_id");
            }
        }
        throw new RuleViolation(401, "invalid_token", "登录凭证无效");
    }

    public String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法序列化业务记录", error);
        }
    }

    private Map<String, Object> response(String value) {
        try {
            return mapper.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取已登记的响应", error);
        }
    }

    public static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
