package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Crypt32Util;

import java.nio.file.*;
import java.util.Arrays;

import static com.cxy.genesis.connector.Json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 正式接入时使用的长期设备凭据。激活码只用来领取凭据，凭据用于换取短期令牌。
 * 本机持久化使用 Windows 当前用户的数据保护服务 DPAPI，访问令牌只保存在 CamApi 内存中。
 */
final class Device {
    private final String clientId;
    private final String clientSecret;

    Device(String clientId, String clientSecret) {
        this.clientId = id(clientId);
        check(clientSecret != null && !clientSecret.isBlank(), "EMPTY_CLIENT_SECRET");
        this.clientSecret = clientSecret;
    }

    /** 构造换取令牌所需的敏感字段。调用方不要打印这个对象，也不要写进任务目录。 */
    ObjectNode tokenRequest() {
        return object().put("clientId", clientId).put("clientSecret", clientSecret);
    }

    /** 把平台地址和三项身份作为额外的保护参数。解密时必须提供相同的值，避免跨环境误用凭据。 */
    private static byte[] binding(Station s) {
        check(Platform.isWindows(), "ACTIVATION_REQUIRES_WINDOWS_DPAPI");
        return (s.apiBase() + "|" + s.identity()).getBytes(UTF_8);
    }

    /** 首次激活应在将来运行连接器的 Windows 账户下，从交互式终端输入一次性码。 */
    static void activate(Station s) throws Exception {
        var console = System.console();
        check(console != null, "USE_INTERACTIVE_CONSOLE");
        activate(s, console.readPassword("请输入拼板助手的一次性激活码 > "));
    }

    // 桌面版不经命令行、配置文件或日志传递激活码。
    static void activate(Station s, char[] code) throws Exception {
        check(code != null && code.length > 0, "MISSING_ACTIVATION_CODE");
        try {
            check(!s.lanDemo(), "LAN_DEMO_DISABLED_ACTIVATION");
            byte[] entropy = binding(s);
            ObjectNode credentials = new CamApi(s, null).activate(new String(code)).tokenRequest();
            // 临时明文字节仅用于交给 DPAPI 加密。无论写入是否成功，finally 都会清空这块缓冲区。
            byte[] clear = JSON.writeValueAsBytes(credentials);
            try {
                save(s.root().resolve("device.dpapi"), Crypt32Util.cryptProtectData(clear, entropy, 1, null, null));
            } finally {
                Arrays.fill(clear, (byte) 0);
            }
        } finally {
            Arrays.fill(code, '\0');
        }
    }

    /** 在线运行前解封本地凭据。若更换工作目录或 Windows 账户，先核对现场激活配置。 */
    static Device load(Station s) throws Exception {
        byte[] entropy = binding(s);
        Path file = s.root().resolve("device.dpapi");
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "RUN_ACTIVATE_FIRST");
        byte[] clear = Crypt32Util.cryptUnprotectData(Files.readAllBytes(file), entropy, 1, null);
        try {
            var data = parse(clear);
            return new Device(required(data, "clientId"), required(data, "clientSecret"));
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }
}
