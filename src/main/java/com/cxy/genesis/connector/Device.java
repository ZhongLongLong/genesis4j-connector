package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Crypt32Util;

import java.nio.file.*;
import java.util.Arrays;

import static com.cxy.genesis.connector.Json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Device {
    private final String clientId;
    private final String clientSecret;

    Device(String clientId, String clientSecret) {
        this.clientId = id(clientId);
        check(clientSecret != null && !clientSecret.isBlank(), "EMPTY_CLIENT_SECRET");
        this.clientSecret = clientSecret;
    }

    ObjectNode tokenRequest() {
        return object().put("clientId", clientId).put("clientSecret", clientSecret);
    }

    private static byte[] binding(Station s) {
        check(Platform.isWindows(), "ACTIVATION_REQUIRES_WINDOWS_DPAPI");
        return (s.apiBase() + "|" + s.identity()).getBytes(UTF_8);
    }

    static void activate(Station s) throws Exception {
        byte[] entropy = binding(s);
        var console = System.console();
        check(console != null, "USE_INTERACTIVE_CONSOLE");
        char[] code = console.readPassword("请输入主平台的一次性激活码 > ");
        check(code != null && code.length > 0, "MISSING_ACTIVATION_CODE");
        try {
            ObjectNode credentials = new CamApi(s, null).activate(new String(code)).tokenRequest();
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
