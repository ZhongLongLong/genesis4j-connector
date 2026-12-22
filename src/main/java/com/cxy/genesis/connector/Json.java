package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.*;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.DigestInputStream;
import java.io.OutputStream;

class Json {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    static ObjectNode object() {
        return JSON.createObjectNode();
    }

    static class Fault extends RuntimeException {
        Fault(String code) { super(code); }
    }

    static void check(boolean condition, String code) {
        if (!condition) throw new Fault(code);
    }

    static String required(JsonNode node, String key) {
        JsonNode value = node.path(key);
        check(value.isTextual() && !value.textValue().isBlank(), "INVALID_FIELD_" + key);
        return value.textValue();
    }

    static String id(String s) {
        check(s != null && s.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}"), "INVALID_ID");
        return s;
    }

    static ObjectNode parse(byte[] bytes) {
        try {
            ObjectNode data = JSON.readValue(bytes, ObjectNode.class);
            check(data != null, "INVALID_JSON");
            return data;
        } catch (IOException e) {
            throw new Fault("INVALID_JSON");
        }
    }

    static ObjectNode read(Path file) throws IOException {
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 8_388_608, "INVALID_FILE");
        return parse(Files.readAllBytes(file));
    }

    static void save(Path file, byte[] data) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), ".pending-", ".tmp");
        try {
            Files.write(temp, data, StandardOpenOption.SYNC);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static String sha256(Path file) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var in = new DigestInputStream(Files.newInputStream(file), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String reason(Exception e) {
        // 子进程、HTTP 和 JSON 异常原文可能含凭据或工程数据。
        return e instanceof Fault ? e.getMessage() : e.getClass().getSimpleName();
    }
}
