package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static com.cxy.genesis.connector.Json.*;
import static java.net.http.HttpRequest.BodyPublishers.*;

/**
 * 连接器访问平台的 HTTP 客户端。业务流程交给 Poller 和 TaskRunner，这里负责请求、令牌和附件传输。
 * 正式环境用设备身份换取短期令牌。局域网演示由 Station 限定地址，走单独的无令牌分支。
 */
final class CamApi {
    private final HttpClient client;
    private final String base;
    private final Station station;
    private final Device device;
    private String token;
    private Instant renewAt = Instant.MIN;

    CamApi(Station station, Device device) {
        // 请求只发给配置中的平台，禁止自动跟随重定向，以免凭据或工程文件被转发到其他地址。
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (station.lanDemo()) builder.proxy(HttpClient.Builder.NO_PROXY);
        client = builder.build();
        this.station = station;
        this.device = device;
        base = station.apiBase().toString().replaceFirst("/$", "");
    }

    /** 用一次性激活码换取长期设备凭据。返回的设备、现场、工作站标识必须与本机配置一致。 */
    Device activate(String activationCode) throws Exception {
        check(!station.lanDemo(), "LAN_DEMO_DISABLED_ACTIVATION");
        var answer = auth("/activate", station.identity().put("activationCode", activationCode));
        station.identity().properties().forEach(e ->
                check(e.getValue().equals(answer.get(e.getKey())), "DEVICE_BINDING_MISMATCH"));
        return new Device(required(answer, "clientId"), required(answer, "clientSecret"));
    }

    /** 激活和换取令牌本身不依赖访问令牌，直接发送，避免取令牌时再次调用取令牌逻辑。 */
    private ObjectNode auth(String path, ObjectNode body) throws IOException, InterruptedException {
        var req = request(path).POST(ofByteArray(JSON.writeValueAsBytes(body))).build();
        return decode(client.send(req, HttpResponse.BodyHandlers.ofByteArray()));
    }

    /**
     * 设备心跳、任务续租和上传线程共用一个内存令牌。同步检查可以避免多个线程同时刷新。
     * rejected 是某次收到 401 时使用的旧令牌。若别的线程已经换过，直接使用新令牌即可。
     */
    private synchronized String bearer(String rejected) throws IOException, InterruptedException {
        Instant now = Instant.now();
        if (token == null || !now.isBefore(renewAt) || token.equals(rejected)) {
            var data = auth("/token", device.tokenRequest());
            int ttl = data.path("expiresIn").asInt();
            check(ttl > 0, "INVALID_TOKEN_TTL");
            token = required(data, "accessToken");
            // 提前量取有效期的四分之一和 300 秒中的较小值。例如有效期 1800 秒，在第 1500 秒后按需刷新。
            renewAt = now.plusSeconds(ttl - Math.min(ttl / 4, 300));
        }
        return token;
    }

    ObjectNode post(String path, ObjectNode data) throws Exception {
        return send(request(path).POST(ofByteArray(JSON.writeValueAsBytes(data))), path.equals("/tasks/claim"));
    }

    ObjectNode get(String path) throws Exception {
        return send(request(path).GET(), false);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(12))
                .header("Content-Type", "application/json");
    }

    /** 只有正式模式遇到 HTTP 401 时才允许再发一次。网络中断时由任务对账流程判断是否需要补交。 */
    private ObjectNode send(HttpRequest.Builder builder, boolean mayBeEmpty) throws Exception {
        String rejected = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (Thread.interrupted()) throw new InterruptedException();
            String current = station.lanDemo() ? null : bearer(rejected);
            if (current != null) builder.setHeader("Authorization", "Bearer " + current);
            var request = builder.build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            // 只有领任务接口把 204 约定为当前无任务。其他接口都需要可解析的 JSON 响应。
            if (response.statusCode() == 204 && mayBeEmpty) return null;
            if (station.lanDemo() || response.statusCode() != 401) return decode(response);
            rejected = current;
        }
        throw new Fault("DEVICE_UNAUTHORIZED");
    }

    private static ObjectNode decode(HttpResponse<byte[]> response) {
        int status = response.statusCode();
        check(status == 200 || status == 201, "CAM_HTTP_" + status);
        return parse(response.body());
    }

    /**
     * 先提交文件名、大小和摘要申请 uploadId，再 PUT 文件内容。服务端回传的摘要一致后，
     * 才把 fileRef 作为平台上的文件引用交给 TaskRunner 记录。
     */
    String upload(String path, ObjectNode ticket, Path file) throws Exception {
        var grant = post(path, ticket);
        String upload = id(required(grant, "uploadId"));
        var reply = send(request(path + "/" + upload).setHeader("Content-Type", "application/octet-stream")
                .timeout(Duration.ofMinutes(3)).PUT(ofFile(file)), false);
        check(required(ticket, "sha256").equals(required(reply, "sha256")), "UPLOAD_CHECKSUM_MISMATCH");
        return id(required(reply, "fileRef"));
    }
}
