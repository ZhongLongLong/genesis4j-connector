package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.*;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.DigestInputStream;
import java.io.OutputStream;

/** 各模块共用的 JSON、标识和文件操作。平台响应、本地进度和适配程序输出使用相同的读取规则。 */
class Json {
    // 拒绝重复字段或同一段数据中多出的 JSON，避免同一份任务出现两种解释。
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    static ObjectNode object() {
        return JSON.createObjectNode();
    }

    /** 约定好的业务错误只带短错误码。界面和日志可依此定位环节，无需暴露原始报文。 */
    static class Fault extends RuntimeException {
        Fault(String code) { super(code); }
    }

    static void check(boolean condition, String code) {
        if (!condition) throw new Fault(code);
    }

    /** 要求字段确实是非空字符串，避免把缺失字段或数字自动转成一个看似合法的标识。 */
    static String required(JsonNode node, String key) {
        JsonNode value = node.path(key);
        check(value.isTextual() && !value.textValue().isBlank(), "INVALID_FIELD_" + key);
        return value.textValue();
    }

    /** 用于会进入接口路径、文件名或 Gateway 查询的标识。保留大小写和前导零，不接受路径分隔符等字符。 */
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

    /** 读取落盘的 JSON 时限制为不超过 8 MiB 的普通文件。这个上限不用于逐行读取的图层文件。 */
    static ObjectNode read(Path file) throws IOException {
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 8_388_608, "INVALID_FILE");
        return parse(Files.readAllBytes(file));
    }

    /**
     * 先在目标目录完整写好临时文件，再原子替换目标文件。这样中途退出时，
     * 恢复逻辑不会把写到一半的 pending.json 当成有效进度。
     */
    static void save(Path file, byte[] data) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), ".pending-", ".tmp");
        try {
            Files.write(temp, data, StandardOpenOption.SYNC);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** 逐块读文件计算内容摘要，便于上传前后核对同一份数据，无需把整层图形装进内存。 */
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
