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

final class CamApi {
    private final HttpClient client;
    private final String base;
    private final Station station;
    private final Device device;
    private String token;
    private Instant renewAt = Instant.MIN;

    CamApi(Station station, Device device) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (station.lanDemo()) builder.proxy(HttpClient.Builder.NO_PROXY);
        client = builder.build();
        this.station = station;
        this.device = device;
        base = station.apiBase().toString().replaceFirst("/$", "");
    }

    Device activate(String activationCode) throws Exception {
        check(!station.lanDemo(), "LAN_DEMO_DISABLED_ACTIVATION");
        var answer = auth("/activate", station.identity().put("activationCode", activationCode));
        station.identity().properties().forEach(e ->
                check(e.getValue().equals(answer.get(e.getKey())), "DEVICE_BINDING_MISMATCH"));
        return new Device(required(answer, "clientId"), required(answer, "clientSecret"));
    }

    private ObjectNode auth(String path, ObjectNode body) throws IOException, InterruptedException {
        var req = request(path).POST(ofByteArray(JSON.writeValueAsBytes(body))).build();
        return decode(client.send(req, HttpResponse.BodyHandlers.ofByteArray()));
    }

    private synchronized String bearer(String rejected) throws IOException, InterruptedException {
        Instant now = Instant.now();
        if (token == null || !now.isBefore(renewAt) || token.equals(rejected)) {
            var data = auth("/token", device.tokenRequest());
            int ttl = data.path("expiresIn").asInt();
            check(ttl > 0, "INVALID_TOKEN_TTL");
            token = required(data, "accessToken");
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

    private ObjectNode send(HttpRequest.Builder builder, boolean mayBeEmpty) throws Exception {
        String rejected = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (Thread.interrupted()) throw new InterruptedException();
            String current = station.lanDemo() ? null : bearer(rejected);
            if (current != null) builder.setHeader("Authorization", "Bearer " + current);
            var request = builder.build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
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

    String upload(String path, ObjectNode ticket, Path file) throws Exception {
        var grant = post(path, ticket);
        String upload = id(required(grant, "uploadId"));
        var reply = send(request(path + "/" + upload).setHeader("Content-Type", "application/octet-stream")
                .timeout(Duration.ofMinutes(3)).PUT(ofFile(file)), false);
        check(required(ticket, "sha256").equals(required(reply, "sha256")), "UPLOAD_CHECKSUM_MISMATCH");
        return id(required(reply, "fileRef"));
    }
}
