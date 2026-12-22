package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;

@ConfigurationProperties("connector")
record Station(String id, String siteId, String stationId, List<String> libraryIds, URI apiBase,
               Path workDir, Duration pollInterval, Genesis genesis) {
    enum Mode { SCRIPT, GATEWAY }
    record Genesis(Mode mode, String entryRef, List<String> command, String session, Duration timeout) {}

    void validate(boolean online) {
        check(genesis != null && genesis.mode != null && genesis.command != null && !genesis.command.isEmpty()
                && Path.of(genesis.command.getFirst()).isAbsolute(), "CONFIGURE_GENESIS_COMMAND");
        check(genesis.timeout != null && genesis.timeout.toSeconds() > 0 && pollInterval != null && pollInterval.toSeconds() >= 1,
                "INVALID_INTERVAL");
        check(libraryIds != null && !libraryIds.isEmpty(), "CONFIGURE_LIBRARY");
        libraryIds.forEach(Json::id);
        if (genesis.mode == Mode.GATEWAY) {
            check(libraryIds.size() == 1, "GATEWAY_ONE_LIBRARY_ONLY");
        }
        if (online) {
            Json.id(id);
            Json.id(siteId);
            Json.id(stationId);
            Json.id(genesis.entryRef);
            check(apiBase != null && "https".equalsIgnoreCase(apiBase.getScheme()) && apiBase.getHost() != null
                    && apiBase.getUserInfo() == null && apiBase.getQuery() == null && apiBase.getFragment() == null
                    && !apiBase.getHost().endsWith(".example.com"), "CONFIGURE_HTTPS_API_BASE");
        }
    }

    ObjectNode identity() {
        return object().put("connectorId", id).put("siteId", siteId).put("stationId", stationId);
    }

    Path root() {
        return workDir.toAbsolutePath().normalize();
    }
}
