package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.*;
import java.util.Set;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;

record Task(ObjectNode data) {
    static final String PREVIEW = "PREVIEW_PCS";
    static final List<String> PREVIEW_OUTPUTS = List.of("DATUM","MATRIX","LAYER_SET");

    boolean preview() {
        return PREVIEW.equals(data.path("operation").asText());
    }

    private static final Set<String> OUTPUTS = Set.of("PROFILE","DATUM","MATRIX","TOP_COPPER",
            "DRILL","LAYER_SET","SOURCE_INSTANCES");

    String path() {
        return "/tasks/" + id(required(data, "taskId"));
    }

    ObjectNode ticket() {
        return data.deepCopy().retain("taskId", "attemptNo", "leaseId", "operation", "connectorId", "stationId",
                "runtimeProfileId", "executionMode", "batchId", "revision", "itemKey", "traceId",
                "planId", "camSnapshotIds", "placementRef");
    }

    boolean review() {
        return "VERIFY_PANEL".equals(required(data, "operation"));
    }

    void validate(Station station, String profile, JsonNode operations) {
        path();
        id(required(data, "leaseId"));
        check(data.path("attemptNo").isInt() && data.path("attemptNo").asInt() > 0
                && data.path("revision").asInt() > 0, "CAM_INVALID_ATTEMPT");
        for (String key : Set.of("batchId","itemKey","traceId")) required(data, key);
        check(station.id().equals(required(data, "connectorId")) && station.stationId().equals(required(data, "stationId"))
                && (!data.has("siteId") || station.siteId().equals(required(data, "siteId")))
                && profile.equals(required(data, "runtimeProfileId"))
                && station.genesis().mode().name().equals(required(data, "executionMode")), "CAM_WRONG_STATION");
        check(operations.isArray() && operations.valueStream().anyMatch(data.path("operation")::equals),
                "CAM_OPERATION_NOT_SUPPORTED");
        if (review()) {
            id(required(data, "planId"));
            id(required(data, "placementRef"));
            check(data.path("camSnapshotIds").isArray() && !data.path("camSnapshotIds").isEmpty(), "CAM_NO_SNAPSHOTS");
            data.path("camSnapshotIds").forEach(ref -> id(ref.asText()));
        } else {
            check(preview() ? station.genesis().mode() == Station.Mode.GATEWAY
                    : "READ_PCS".equals(required(data, "operation")), "CAM_OPERATION_NOT_SUPPORTED");
            var target = data.path("target");
            check(station.libraryIds().contains(required(target, "libraryId")), "CAM_LIBRARY_FORBIDDEN");
            id(required(target, "job"));
            id(required(target, "step"));
            if (!preview()) required(target, "productCode");
            var outputs = data.path("requiredOutputs");
            check(outputs.isArray() && !outputs.isEmpty(), "CAM_OUTPUTS_REQUIRED");
            outputs.forEach(out -> check(preview() ? PREVIEW_OUTPUTS.contains(out.asText()) :
                    OUTPUTS.contains(out.asText()), "CAM_UNSUPPORTED_OUTPUT"));
        }
    }

    boolean needs(String role) {
        return data.path("requiredOutputs").valueStream().anyMatch(n -> role.equals(n.asText()));
    }

    static Instant expiry(JsonNode input) {
        return OffsetDateTime.parse(required(input, "leaseExpiresAt")).toInstant();
    }

    boolean current(JsonNode remote) {
        if (Set.of("LEASED", "RUNNING").contains(required(remote, "status"))) {
            required(remote, "leaseId");
            check(remote.path("revision").isInt(), "CAM_MISSING_REVISION");
        }
        for (String key : Set.of("taskId","attemptNo","leaseId","revision")) {
            if (!data.path(key).equals(remote.path(key))) return false;
        }
        return Set.of("LEASED","RUNNING").contains(required(remote, "status"));
    }

    ObjectNode reviewResult(ObjectNode result) {
        check(required(data, "planId").equals(required(result, "planId")), "CAM_PLAN_MISMATCH");
        String verdict = required(result, "verdict");
        check(Set.of("PASS","REJECT").contains(verdict), "CAM_REVIEW_PENDING");
        return ticket().put("status", "SUCCEEDED").put("verdict", verdict)
                .put("reviewer", required(result, "reviewer")).put("note", required(result, "note"));
    }
}
