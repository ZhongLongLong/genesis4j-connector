package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.*;
import java.util.Set;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;

/**
 * 平台派来的一次任务。data 保留原始字段，这里集中解释操作类型、校验任务归属、构造上报信息。
 * taskId 标识整张任务单，attemptNo 区分重派次数，leaseId 表示这一次执行的临时授权。
 */
record Task(ObjectNode data) {
    static final String PREVIEW = "PREVIEW_PCS";
    static final String WRITE = "WRITE_PANEL";

    boolean writePanel() { return WRITE.equals(data.path("operation").asText()); }
    // 原稿可能还没定义正式铜层、板框或钻孔。预览只接受这些输出要求，不能承诺生产资料齐全。
    static final List<String> PREVIEW_OUTPUTS = List.of("DATUM","MATRIX","LAYER_SET");

    boolean preview() {
        return PREVIEW.equals(data.path("operation").asText());
    }

    private static final Set<String> OUTPUTS = Set.of("PROFILE","DATUM","MATRIX","TOP_COPPER",
            "DRILL","LAYER_SET","SOURCE_INSTANCES");

    String path() {
        return "/tasks/" + id(required(data, "taskId"));
    }

    /** 续租、申请上传、报告结果都要带上同一组关联字段。先复制再筛选，避免改掉原任务或携带多余工程信息。 */
    ObjectNode ticket() {
        return data.deepCopy().retain("taskId", "attemptNo", "leaseId", "operation", "connectorId", "stationId",
                "runtimeProfileId", "executionMode", "batchId", "revision", "itemKey", "traceId",
                "planId", "camSnapshotIds", "placementRef");
    }

    boolean review() {
        return "VERIFY_PANEL".equals(required(data, "operation"));
    }

    /**
     * 检查平台发来的任务是否适合本机。新任务用本轮登记的能力，恢复任务使用原记录并另查平台状态。
     * 租约的具体截止时间在 TaskRunner 中核对。
     */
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
        // 复核按拼板方案和工程快照定位坐标。取图则按工程库、Job、Step 定位单板。
        if (writePanel()) {
            id(required(data, "planId"));
            check(station.libraryIds().contains(required(data.path("target"), "libraryId")), "CAM_LIBRARY_FORBIDDEN");
        } else if (review()) {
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
            // 生产需要产品编码作业务关联。Gateway 实际查询仍用 job 和 step。
            if (!preview()) required(target, "productCode");
            var outputs = data.path("requiredOutputs");
            check(outputs.isArray() && !outputs.isEmpty(), "CAM_OUTPUTS_REQUIRED");
            // 这里仅校验请求的输出名是否支持。实际文件是否完整还要经过 CamExport.validate。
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

    /** 恢复前对比任务号、尝试号、租约和任务修订号。即使 Job 相同，也不能替新一轮任务提交旧结果。 */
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

    /** SUCCEEDED 表示拿到了有效的人工复核结论。能否通过看 verdict，工程师驳回时需保留 REJECT 及原因。 */
    ObjectNode reviewResult(ObjectNode result) {
        check(required(data, "planId").equals(required(result, "planId")), "CAM_PLAN_MISMATCH");
        String verdict = required(result, "verdict");
        check(Set.of("PASS","REJECT").contains(verdict), "CAM_REVIEW_PENDING");
        return ticket().put("status", "SUCCEEDED").put("verdict", verdict)
                .put("reviewer", required(result, "reviewer")).put("note", required(result, "note"));
    }
}
