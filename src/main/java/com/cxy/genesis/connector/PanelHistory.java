package com.cxy.genesis.connector;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static com.cxy.genesis.connector.PanelLayout.*;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

/** 仅凭本机成功任务的回读记录核验已加载的旧拼板。历史脚本只按文本核对，绝不执行。 */
final class PanelHistory {
    private static final String UNKNOWN = "CAM_UNRELATED_JOB_OPEN", CHANGED = "CAM_HISTORY_CHANGED";
    private final String job;
    private final Path folder, receipt;
    private final String receiptHash;
    private final FileTime created, verified;
    private final int layers;
    private final Map<String,String> steps = new LinkedHashMap<>();
    private final Map<String,String> hashes = new LinkedHashMap<>();
    private final Map<Path,String> files;

    static PanelHistory resolve(Path work, Path jobs, String job, String database) {
        try {
            check(job.matches("aip_[0-9a-f]{8}"), UNKNOWN);
            // 短名可能碰撞。不能在多个写入尝试中任选一份成功回执。
            try (var dirs = Files.newDirectoryStream(work,"task-" + job.substring(4) + "-*")) {
                Path match = null;
                for (Path dir : dirs) {
                    if (Files.notExists(dir.resolve("create.attempt"))) continue;
                    check(match == null && dir.toRealPath().equals(dir), UNKNOWN);
                    match = dir;
                }
                check(match != null, UNKNOWN);
                return new PanelHistory(match,jobs.resolve(job),job,database);
            }
        } catch (Exception e) {
            throw new Fault(UNKNOWN);
        }
    }

    private static Path evidence(Path root, String name) throws Exception {
        Path path = root.resolve(name);
        check(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && path.toRealPath().equals(path),UNKNOWN);
        return path;
    }

    private PanelHistory(Path dir, Path folder, String job, String database) throws Exception {
        this.job = job;
        this.folder = folder;
        receipt = evidence(dir,"receipt.json");
        var r = read(receipt);
        String id = required(r,"taskId");
        int attempt = r.path("attemptNo").asInt();
        check(UUID.fromString(id).toString().equals(id) && job.equals("aip_" + id.substring(0,8))
                && r.path("attemptNo").isInt() && attempt > 0
                && dir.getFileName().toString().equals("task-" + id + "-" + attempt)
                && "WRITE_PANEL".equals(required(r,"operation")) && "SUCCEEDED".equals(required(r,"status")),UNKNOWN);
        Json.id(required(r,"receiptId"));
        receiptHash = sha256(receipt);
        String create = "COM create_entity,job=,is_fw=no,type=job,name=" + job + ",db=" + database + ",fw_type=form";
        check(Files.readAllLines(evidence(dir,"create/run.csh"),ISO_8859_1).contains(create),UNKNOWN);
        Path result = evidence(dir,"reopen/result");
        check(Files.readAllLines(result,ISO_8859_1).getLast().equals("OK"),UNKNOWN);
        created = Files.readAttributes(folder,BasicFileAttributes.class).creationTime();
        verified = Files.getLastModifiedTime(result);
        check(created.compareTo(Files.getLastModifiedTime(evidence(dir,"create.attempt"))) >= 0
                && created.compareTo(verified) <= 0 && verified.compareTo(Files.getLastModifiedTime(receipt)) <= 0,UNKNOWN);

        var layout = read(evidence(dir,"layout.json"));
        int count = layout.size() - 1;
        check(count >= 1 && count <= 20 && layout.has("panel"),UNKNOWN);
        var saved = dir.resolve("reopen");
        layers = Files.exists(saved.resolve("pcs_1/layer-3.info")) ? 4 : 3;
        for (int i = 0; i < count; i++) steps.put(pcs(i),pcs(i) + "/step");
        for (int i = 0; i < count; i++) steps.put(set(i),set(i));
        steps.put("panel","panel");
        for (var entry : steps.entrySet()) {
            String step = entry.getKey();
            var fields = Gateway.fields(evidence(saved,entry.getValue() + ".info"));
            check(List.of("no").equals(fields.get("gIS_CHANGED")),UNKNOWN);
            if (step.startsWith("pcs_")) {
                check(number(fields,"NUM_SR",0) == 0,UNKNOWN);
                PanelWriter.verifyMatrix(saved.resolve(step),steps.keySet(),layers);
                for (var key : PanelWriter.FILES.subList(0,layers+4)) remember(saved,step + "/" + key);
            } else {
                verify(JSON.treeToValue(layout.required(step),Step.class),fields);
                remember(saved,step);
            }
        }
        files = inventory();
    }

    private void remember(Path saved, String key) throws Exception {
        hashes.put(key,sha256(evidence(saved,key + ".info")));
    }

    private Map<Path,String> inventory() throws Exception {
        check(folder.toRealPath().equals(folder) && Files.isDirectory(folder,LinkOption.NOFOLLOW_LINKS)
                && created.equals(Files.readAttributes(folder,BasicFileAttributes.class).creationTime()),CHANGED);
        var actual = new HashMap<Path,String>();
        try (var paths = Files.walk(folder)) {
            for (Path p : paths.toList()) {
                check(!Files.isSymbolicLink(p) && p.toRealPath().equals(p) && !p.toString().endsWith(".lnk"),CHANGED);
                if (!Files.isRegularFile(p)) continue;
                var time = Files.getLastModifiedTime(p);
                check(time.compareTo(verified) <= 0,CHANGED);
                actual.put(p,sha256(p) + "/" + time);
            }
        }
        check(actual.containsKey(folder.resolve("matrix/matrix")),CHANGED);
        for (String step : steps.keySet())
            check(actual.containsKey(folder.resolve("steps/" + step + "/stephdr")),CHANGED);
        return actual;
    }

    void guard() throws Exception {
        check(receiptHash.equals(sha256(receipt)) && files.equals(inventory()),CHANGED);
    }

    // 在 INFO 前确认仍处于加载状态，防止 INFO 重新加载用户刚关闭的 Job。
    void expectIdle(PanelBatch b) {
        b.expect("COM is_job_open,job=" + job,"yes",CHANGED);
        for (String step : steps.keySet())
            b.expect("COM editor_group,job=" + job + ",is_step=yes,name=" + step,"-1","CAM_HISTORY_EDITOR_BUSY");
    }

    void query(PanelBatch b, boolean full) throws Exception {
        expectIdle(b);
        b.query(job + "/job","-t job -e " + job);
        for (var entry : steps.entrySet()) {
            String step = entry.getKey();
            if (full && step.startsWith("pcs_")) {
                PanelWriter.capture(b,job,step,job + "/" + step,layers);
            } else {
                b.query(job + "/" + entry.getValue(),"-t step -e " + job + "/" + step);
            }
        }
        if (!full) b.query(job + "/pcs_1/matrix","-t matrix -e " + job + "/matrix");
    }

    void compare(PanelBatch b, boolean full) throws Exception {
        Path live = b.dir.resolve(job);
        var fields = Gateway.fields(live.resolve("job.info"));
        var names = fields.getOrDefault("gSTEPS_LIST",List.of());
        check(List.of("no").equals(fields.get("gIS_CHANGED")) && names.size() == steps.size()
                && new HashSet<>(names).equals(steps.keySet()),CHANGED);
        // 每个保存的 Step 已确认 gIS_CHANGED=no。实时摘要必须连同这个字段一起完全匹配。
        for (var e : hashes.entrySet()) {
            String key = e.getKey();
            if (full || steps.containsValue(key) || key.equals("pcs_1/matrix"))
                check(e.getValue().equals(sha256(live.resolve(key + ".info"))),CHANGED);
        }
    }
}
