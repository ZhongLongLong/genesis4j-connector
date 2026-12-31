package com.cxy.genesis.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

import static com.cxy.genesis.connector.Json.*;
import static com.cxy.genesis.connector.PanelLayout.*;
import static java.nio.charset.StandardCharsets.ISO_8859_1;

/** 仅适配 Windows 实测的 Genesis 10 单库、双面板和零基准 PCS。原工程仅作 INFO 查询或复制来源。 */
final class PanelWriter {
    private static final String DATABASE = "CAM_DATABASE_MISMATCH", MATRIX = "CAM_MATRIX_UNSUPPORTED",
            DRIFT = "CAM_SOURCE_CHANGED", VERIFY = "CAM_PANEL_VERIFY";
    private static final List<String> LAYERS = List.of("cmp","sld","drill","cutout");
    private static final List<String> TYPES = List.of("signal","signal","drill","rout");
    static final List<String> FILES = List.of("matrix","step","profile","layer-0","layer-1","layer-2","tools-2","layer-3");
    private static final List<String> ROLES = List.of("MATRIX","STEP","PROFILE","TOP_COPPER","BOTTOM_COPPER","DRILL","TOOL","ROUT");
    private final Station station;
    private final Cam cam;
    private final Path dir, root, jobs, target;
    private final String session, database, job;
    private final PanelLayout plan;
    private final List<String> sources;
    private final Map<String,Source> excludedReads = new HashMap<>();
    private final Map<String,PanelHistory> history = new LinkedHashMap<>();
    private final List<Map<String,String>> snapshots = new ArrayList<>();
    private final Set<String> created = new LinkedHashSet<>();
    // 仅在本次创建至首次重开之间有效。Genesis 10 关页后可能仍保留组号（包括 0）。
    private record Residual(String group, String savedStepHash) {}
    private final Map<String,Residual> residuals = new LinkedHashMap<>();
    private final Set<String> catalog = new TreeSet<>();
    private Map<Path,String> baseline;
    private Object identity;
    private int layerCount = 3;

    PanelWriter(Station station, Cam cam, Path dir, ObjectNode task) {
        this.station = station;
        this.cam = cam;
        this.dir = dir;
        var config = station.genesis();
        this.session = config.session();
        this.database = config.panelDatabase();
        var dest = task.path("target");
        job = required(dest,"job");
        check(config.panelEnabled() && config.command().size() == 1 && session != null
                && station.libraryIds().equals(List.of(required(dest,"libraryId")))
                && job.equals("aip_" + UUID.fromString(required(task,"taskId")).toString().substring(0,8))
                && "panel".equals(required(dest,"step")), "CAM_INVALID_TARGET");
        var executable = Path.of(config.command().getFirst()).normalize();
        root = executable.getParent().getParent().getParent();
        check(executable.equals(root.resolve("e100/misc/gateway.exe")), DATABASE);
        jobs = root.resolve("fw/jobs");
        target = jobs.resolve(job);
        plan = PanelLayout.parse(task.path("layout"));
        sources = plan.sets().stream().map(s -> s.source().job()).toList();
        if (task.has("excludedReads")) {
            var excluded = task.path("excludedReads");
            check(excluded.isArray() && sources.size() + excluded.size() <= 20, "CAM_LAYOUT_INVALID");
            for (var node : excluded) {
                var src = JSON.convertValue(node,Source.class);
                check(src != null && !sources.contains(src.job()) && excludedReads.put(src.job(),src) == null,
                        "CAM_LAYOUT_INVALID");
            }
        }
    }

    ObjectNode execute() throws Exception {
        Path lock = station.panelLock();
        check(Files.notExists(lock), "CAM_PANEL_LOCKED");
        catalog.addAll(library());
        check(!catalog.contains(job) && Files.notExists(target) && catalog.containsAll(sources), DATABASE);
        for (var set : plan.sets()) {
            var files = snapshot(set.source());
            if (files.containsKey("layer-3")) layerCount = 4;
            snapshots.add(files);
        }
        baseline = inventory();
        save(dir.resolve("source-before.json"), JSON.writeValueAsBytes(baseline));
        prepareSources();
        var before = readSources("before");
        var profiles = new ArrayList<Size>();
        for (String src : sources) {
            var st = Gateway.fields(before.resolve(src + "/step.info"));
            for (String key : List.of("NUM_SR","DATUMx","DATUMy","PROF_LIMITSxmin","PROF_LIMITSymin"))
                check(number(st,key,0) == 0, "CAM_UNSUPPORTED_DATUM");
            profiles.add(new Size(number(st,"PROF_LIMITSxmax",0), number(st,"PROF_LIMITSymax",0)));
        }
        var steps = plan.steps(profiles);
        save(dir.resolve("layout.json"), JSON.writeValueAsBytes(steps));
        // 从此处起，即使进程异常退出也不能自动重试。仅在全部复核成功后移除本地写保护。
        guard();
        Files.createFile(dir.resolve("create.attempt"));
        Files.writeString(lock,job,StandardOpenOption.CREATE_NEW);
        create();
        for (int i = 0; i < sources.size(); i++) copy(i, before);
        for (var entry : steps.entrySet()) build(entry.getKey(),entry.getValue());
        reopen(steps,before);
        readSources("after");
        closeVerifiedTarget();
        guard();
        Files.delete(lock);
        return object().put("job",job).put("step","panel").put("libraryId",station.libraryIds().getFirst())
                .put("setCount",plan.placements().size()).put("pcsCount",plan.pcsCount())
                .put("reopened",true).put("sourcesUnchanged",true);
    }

    // 用原取图任务在本机的回执和清单锁定源。只凭同名 Job 无法判定当前工程就是预览时的那份。
    private Map<String,String> snapshot(Source src) throws Exception {
        Path folder = station.root().resolve("task-" + src.readId() + "-1");
        check(Files.isRegularFile(folder.resolve("receipt.json")) && Files.isRegularFile(folder.resolve("manifest.json")),
                "CAM_SNAPSHOT_MISSING");
        var receipt = read(folder.resolve("receipt.json"));
        var manifest = read(folder.resolve("manifest.json"));
        var actual = manifest.path("actual");
        check(src.readId().toString().equals(receipt.path("taskId").asText())
                && "READ_PCS".equals(receipt.path("operation").asText()) && "SUCCEEDED".equals(receipt.path("status").asText())
                && !manifest.path("previewOnly").asBoolean() && src.job().equals(actual.path("job").asText())
                && "pcs".equals(actual.path("step").asText())
                && station.libraryIds().getFirst().equals(actual.path("libraryId").asText()), DRIFT);
        var hashes = new HashMap<String,String>();
        for (var file : manifest.path("files")) {
            int index = ROLES.indexOf(required(file,"role"));
            check(index >= 0 && hashes.put(FILES.get(index),required(file,"sha256")) == null, MATRIX);
        }
        boolean cutout = hashes.containsKey("layer-3");
        check(hashes.size() == (cutout ? 8 : 7), MATRIX);
        return hashes;
    }

    // 安装向导仅展示与写入前检查相同的单库。识别库名不代表用户授权写入。
    static String databaseName(Path root) throws Exception {
        Path jobs = root.resolve("fw/jobs");
        var text = Files.readString(root.resolve("sys/dblist"),ISO_8859_1).toLowerCase(Locale.ROOT).replaceAll("\\s","");
        String path = jobs.getParent().toString().replace('\\','/').toLowerCase(Locale.ROOT);
        var match = java.util.regex.Pattern.compile("dbs\\{name=([a-z0-9_]{1,31})path=" +
                java.util.regex.Pattern.quote(path) + "access=\\}").matcher(text);
        check(match.matches() && Files.isDirectory(jobs) && jobs.toRealPath().equals(jobs), DATABASE);
        return match.group(1);
    }

    private Set<String> library() throws Exception {
        check(database.equals(databaseName(root)), DATABASE);
        var names = new TreeSet<String>();
        try (var dirs = Files.list(jobs)) {
            dirs.filter(Files::isDirectory).forEach(p -> names.add(p.getFileName().toString()));
        }
        return names;
    }

    private Map<Path,String> inventory() throws Exception {
        var files = new TreeMap<Path,String>();
        for (var src : sources) {
            Path folder = jobs.resolve(src);
            check(Files.isDirectory(folder) && folder.toRealPath().equals(folder), DATABASE);
            try (var paths = Files.walk(folder)) {
                for (var p : paths.toList()) {
                    check(!Files.isSymbolicLink(p) && p.toRealPath().equals(p) && !p.toString().endsWith(".lnk")
                            && !folder.resolve("symbols").equals(p.getParent()), "CAM_SOURCE_DEPENDENCY");
                    if (Files.isRegularFile(p)) files.put(jobs.relativize(p),sha256(p) + "/" + Files.getLastModifiedTime(p));
                }
            }
        }
        return files;
    }

    private Object fileKey() throws Exception {
        check(target.toRealPath().equals(target) && Files.isDirectory(target,LinkOption.NOFOLLOW_LINKS), DATABASE);
        // Windows 默认文件系统可能不提供 fileKey。此时将创建时间与每轮核对的真实路径、矩阵一起使用。
        var attrs = Files.readAttributes(target,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        return attrs.fileKey() != null ? attrs.fileKey() : attrs.creationTime();
    }

    private void guard() throws Exception {
        check(catalog.equals(library()) && (identity == null ? Files.notExists(target) : identity.equals(fileKey())), DATABASE);
        check(baseline.equals(inventory()), DRIFT);
        for (var old : history.values()) old.guard();
    }

    private void listJobs(PanelBatch batch) throws Exception {
        batch.query("jobs","-t root -d JOBS_LIST -m SCRIPT");
        batch.command("COM list_open_jobs,file=" + PanelBatch.path(batch.dir.resolve("open.txt")));
    }

    private Opened inspect(PanelBatch batch, boolean initial) throws Exception {
        var names = Gateway.fields(batch.dir.resolve("jobs.info")).get("gJOBS_LIST");
        check(names != null && catalog.equals(new TreeSet<>(names)),DATABASE);
        var lines = Files.readAllLines(batch.dir.resolve("open.txt"),ISO_8859_1);
        // 仅初次扫描可发现历史候选。核实本地回执后固定集合，后续不接受临时打开的其他 Job。
        var candidates = new LinkedHashSet<>(history.keySet());
        if (initial) {
            for (String line : lines) {
                String name = line.strip().split("\\s+",2)[0];
                if (name.matches("aip_[0-9a-f]{8}") && !name.equals(job) && catalog.contains(name)) candidates.add(name);
            }
        }
        var opened = checkOpened(lines,session,sources,identity == null ? null : job,excludedReads.keySet(),candidates);
        if (initial) {
            for (String name : candidates)
                history.put(name,PanelHistory.resolve(station.root(),jobs,name,database));
        }
        return opened;
    }

    // Genesis 10 对未加载 Job 查询 editor_group 返回 112002。仅在首次写前通过只读 INFO 加载入选源。
    private void prepareSources() throws Exception {
        guard();
        var scan = new PanelBatch(dir,"before-scan");
        listJobs(scan);
        scan.run(cam,session);
        var opened = inspect(scan,true);
        excludedReads.keySet().retainAll(opened.idle());
        var missing = sources.stream().filter(src -> !opened.loaded().contains(src)).toList();
        if (missing.isEmpty()) return;

        guard();
        var load = new PanelBatch(dir,"before-load");
        for (String src : missing) load.query(src + "/matrix","-t matrix -e " + src + "/matrix");
        listJobs(load);
        load.run(cam,session);
        check(inspect(load,false).loaded().containsAll(sources), "CAM_JOB_NOT_OPEN");
        for (String src : missing) {
            String expected = snapshots.get(sources.indexOf(src)).get("matrix");
            check(sha256(load.dir.resolve(src + "/matrix.info")).equals(expected), DRIFT);
        }
    }

    private void gate(String stage) throws Exception {
        guard();
        var batch = new PanelBatch(dir,stage);
        listJobs(batch);
        for (String src : sources) batch.command("COM editor_group,job=" + src + ",is_step=yes,name=pcs");
        if (identity != null) {
            batch.expect("COM is_job_open,job=" + job,"yes");
            matrix(batch);
        }
        var groupQueries = new HashMap<String,Integer>();
        for (String step : residuals.keySet()) {
            batch.query(step,"-t step -e " + job + "/" + step);
            groupQueries.put(step,batch.command(editorGroup(step)));
        }
        var answers = batch.run(cam,session);
        for (var it = residuals.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            var info = batch.dir.resolve(entry.getKey()+".info");
            check(sha256(info).equals(entry.getValue().savedStepHash()), "CAM_TARGET_EDITOR_BUSY");
            String current = answers.get(groupQueries.get(entry.getKey()));
            if ("-1".equals(current)) it.remove();
            else check(current.equals(entry.getValue().group()), "CAM_TARGET_EDITOR_BUSY");
        }
        for (int i = 0; i < sources.size(); i++) checkIdle(answers.get(i + 2));
        var opened = inspect(batch,false);
        check(opened.loaded().containsAll(sources), "CAM_JOB_NOT_OPEN");
        if (identity != null) check(opened.targetOpen(), "CAM_JOB_NOT_OPEN");
        var idle = opened.idle();
        if (identity == null) excludedReads.keySet().retainAll(idle);
        if (!idle.isEmpty() || !history.isEmpty()) verifyOtherJobs(stage,idle);
        if (identity != null) verifyMatrix(batch.dir,created,layerCount);
    }

    record Opened(Set<String> loaded, Set<String> idle, boolean targetOpen) {}

    static Opened checkOpened(List<String> lines, String session, List<String> sources,
                                   String target, Set<String> excluded) {
        return checkOpened(lines,session,sources,target,excluded,Set.of());
    }

    private static Opened checkOpened(List<String> lines, String session, List<String> sources,
                                      String target, Set<String> excluded, Set<String> history) {
        var remaining = new HashSet<>(history);
        var loaded = new HashSet<String>();
        var idle = new LinkedHashSet<String>();
        boolean targetOpen = false;
        for (String line : lines) {
            if (line.isBlank()) continue;
            var fields = line.strip().split("\\s+");
            check(fields.length == 2, "CAM_OPEN_LIST_INVALID");
            check(fields[1].equals(session), "CAM_JOB_OTHER_SESSION");
            if (sources.contains(fields[0])) {
                loaded.add(fields[0]);
                continue;
            }
            if (fields[0].equals(target)) {
                check(!targetOpen, "CAM_OPEN_LIST_INVALID");
                targetOpen = true;
                continue;
            }
            if (history.contains(fields[0])) {
                check(remaining.remove(fields[0]),"CAM_OPEN_LIST_INVALID");
                continue;
            }
            check(excluded.contains(fields[0]), "CAM_UNRELATED_JOB_OPEN");
            idle.add(fields[0]);
        }
        check(remaining.isEmpty(),"CAM_HISTORY_CHANGED");
        return new Opened(loaded,idle,targetOpen);
    }

    static void checkIdle(String group) {
        check("-1".equals(group), "CAM_PCS_EDITOR_BUSY");
    }

    // 只读复核落选单板和历史拼板。两类工程都不参与复制、建层、保存或关闭。
    private void verifyOtherJobs(String stage, Set<String> idle) throws Exception {
        var b = new PanelBatch(dir,stage + "-excluded");
        var files = new HashMap<String,Map<String,String>>();
        for (String name : idle) {
            check(catalog.contains(name), DATABASE);
            files.put(name,snapshot(excludedReads.get(name)));
            b.command("COM editor_group,job=" + name + ",is_step=yes,name=pcs");
            b.query(name + "/matrix","-t matrix -e " + name + "/matrix");
        }
        boolean full = stage.equals("before-gate") || stage.equals("close-gate");
        for (var old : history.values()) old.query(b,full);
        var answers = b.run(cam,session);
        for (var old : history.values()) old.compare(b,full);
        int i = 0;
        for (String name : idle) {
            checkIdle(answers.get(i));
            i += 2;
            var folder = b.dir.resolve(name);
            var hashes = files.get(name);
            check(sha256(folder.resolve("matrix.info")).equals(hashes.get("matrix")), DRIFT);
            verifyMatrix(folder, Set.of("pcs"), hashes.size()-4);
        }
    }

    private Path readSources(String stage) throws Exception {
        gate(stage + "-gate");
        var batch = new PanelBatch(dir,stage);
        for (int i = 0; i < sources.size(); i++)
            capture(batch,sources.get(i),"pcs",sources.get(i),snapshots.get(i).size()-4);
        batch.run(cam,session);
        for (int i = 0; i < sources.size(); i++) {
            var folder = batch.dir.resolve(sources.get(i));
            var snapshot = snapshots.get(i);
            verifyMatrix(folder,Set.of("pcs"),snapshot.size()-4);
            for (var e : snapshot.entrySet()) check(sha256(folder.resolve(e.getKey()+".info")).equals(e.getValue()), DRIFT);
        }
        return batch.dir;
    }

    private void matrix(PanelBatch b) throws Exception {
        b.query("matrix","-t matrix -e " + job + "/matrix");
    }

    static void verifyMatrix(Path folder, Set<String> steps, int layers) throws Exception {
        var matrix = Gateway.fields(folder.resolve("matrix.info"));
        var names = matrix.get("gCOLstep_name").stream().filter(s -> !s.isEmpty()).toList();
        check(names.size() == steps.size() && new HashSet<>(names).equals(steps), MATRIX);
        var rows = matrix.get("gROWname");
        check(rows.stream().filter(s -> !s.isBlank()).count() == layers, MATRIX);
        for (int i = 0; i < layers; i++) {
            check(LAYERS.get(i).equals(rows.get(i)) && "board".equals(matrix.get("gROWcontext").get(i))
                    && TYPES.get(i).equals(matrix.get("gROWlayer_type").get(i))
                    && "positive".equals(matrix.get("gROWpolarity").get(i))
                    && (i < 2 ? "" : "cmp").equals(matrix.get("gROWdrl_start").get(i))
                    && (i < 2 ? "" : "sld").equals(matrix.get("gROWdrl_end").get(i)), MATRIX);
        }
    }

    // 在写入脚本内部再查一次历史工程占用，避免在预检后有人打开编辑器时继续写。
    private PanelBatch writeBatch(String stage) throws Exception {
        var b = new PanelBatch(dir,stage);
        for (var old : history.values()) old.expectIdle(b);
        return b;
    }

    private void create() throws Exception {
        var b = writeBatch("create");
        b.command("COM create_entity,job=,is_fw=no,type=job,name=" + job + ",db=" + database + ",fw_type=form");
        int open = b.command("COM is_job_open,job=" + job);
        matrix(b);
        guard();
        var answers = b.run(cam,session);
        check(Set.of("yes","no").contains(answers.get(open)), VERIFY);
        verifyMatrix(b.dir,Set.of(),0);
        catalog.add(job);
        identity = fileKey();
        guard();
        b = writeBatch("layers");
        if ("no".equals(answers.get(open))) b.command("COM open_job,job=" + job);
        b.expect("COM is_job_open,job=" + job,"yes");
        for (int i = 0; i < layerCount; i++)
            b.command("COM matrix_add_layer,job=" + job + ",matrix=matrix,layer=" + LAYERS.get(i)
                    + ",row=" + (i+1) + ",context=board,type=" + TYPES.get(i) + ",polarity=positive");
        b.command("COM matrix_layer_drill,job=" + job + ",matrix=matrix,layer=drill,start=cmp,end=sld");
        matrix(b);
        b.run(cam,session);
        verifyMatrix(b.dir,created,layerCount);
    }

    private void fresh(String name) throws Exception {
        gate("gate-" + name);
        check(!created.contains(name) && Files.notExists(target.resolve("steps").resolve(name)), "CAM_STEP_OCCUPIED");
    }

    private void copy(int i, Path before) throws Exception {
        String step = pcs(i);
        fresh(step);
        var b = writeBatch("copy-" + step);
        b.command("COM copy_entity,type=step,source_job=" + sources.get(i) + ",source_name=pcs,dest_job="
                + job + ",dest_name=" + step);
        b.command("COM save_job,job=" + job);
        for (int j = 0; j <= i; j++) capture(b,job,pcs(j),pcs(j),layerCount);
        b.run(cam,session);
        created.add(step);
        for (int j = 0; j <= i; j++) compare(before,b.dir,j);
    }

    private void build(String name, Step step) throws Exception {
        fresh(name);
        var b = writeBatch("add-" + name);
        b.command("COM create_entity,job=" + job + ",is_fw=no,type=step,name=" + name + ",db=" + database + ",fw_type=form");
        int afterClose = b.edit(job,name,step);
        b.command("COM save_job,job=" + job);
        b.query("step","-t step -e " + job + "/" + name);
        var answers = b.run(cam,session);
        var info = b.dir.resolve("step.info");
        var fields = Gateway.fields(info);
        verify(step,fields);
        String group = answers.get(afterClose);
        if (!"-1".equals(group)) {
            check(List.of("no").equals(fields.get("gIS_CHANGED"))
                    && residuals.values().stream().noneMatch(r -> group.equals(r.group())), "CAM_TARGET_EDITOR_BUSY");
            residuals.put(name,new Residual(group,sha256(info)));
        }
        created.add(name);
    }

    private String editorGroup(String step) {
        return "COM editor_group,job=" + job + ",is_step=yes,name=" + step;
    }

    // 两次关闭都只针对本次新建且已保存的目标。关前在同一脚本中再次核对，PCS 和重开后的所有 Step 必须空闲。
    private void appendTargetClose(PanelBatch b) throws Exception {
        guard();
        check(identity != null && created.contains("panel") && Files.isRegularFile(dir.resolve("create.attempt"),
                LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(station.panelLock(), LinkOption.NOFOLLOW_LINKS)
                && job.equals(Files.readString(station.panelLock())), "CAM_PANEL_LOCKED");
        b.expect("COM is_job_open,job=" + job,"yes","CAM_JOB_NOT_OPEN");
        for (String step : created) {
            var own = residuals.get(step);
            b.expect(editorGroup(step),own == null ? "-1" : own.group(),"CAM_TARGET_EDITOR_BUSY");
        }
        b.command("COM close_job,job=" + job);
        b.expect("COM is_job_open,job=" + job,"no","CAM_TARGET_CLOSE_FAILED");
    }

    // 只在重开回读和源复核全部成功后执行。关闭后不再对目标查询 INFO，以免将它重新加载。
    private void closeVerifiedTarget() throws Exception {
        gate("close-gate");
        var b = writeBatch("close");
        appendTargetClose(b);
        var file = b.dir.resolve("open.txt");
        b.command("COM list_open_jobs,file=" + PanelBatch.path(file));
        b.run(cam,session);
        var opened = checkOpened(Files.readAllLines(file,ISO_8859_1),session,sources,job,excludedReads.keySet(),history.keySet());
        check(!opened.targetOpen() && opened.loaded().containsAll(sources), "CAM_TARGET_CLOSE_FAILED");
    }

    private void reopen(Map<String,Step> steps, Path before) throws Exception {
        gate("reopen-gate");
        var b = writeBatch("reopen");
        appendTargetClose(b);
        residuals.clear();
        b.command("COM open_job,job=" + job);
        b.expect("COM is_job_open,job=" + job,"yes");
        for (int i = 0; i < sources.size(); i++) capture(b,job,pcs(i),pcs(i),layerCount);
        for (String name : steps.keySet()) b.query(name,"-t step -e " + job + "/" + name);
        b.run(cam,session);
        for (int i = 0; i < sources.size(); i++) compare(before,b.dir,i);
        for (var e : steps.entrySet()) verify(e.getValue(),Gateway.fields(b.dir.resolve(e.getKey()+".info")));
    }

    static void capture(PanelBatch b, String job, String step, String folder, int layers) throws Exception {
        String entity = job + "/" + step;
        b.query(folder + "/matrix","-t matrix -e " + job + "/matrix");
        b.query(folder + "/step","-t step -e " + entity);
        b.query(folder + "/profile","-t step -e " + entity + " -d PROF");
        for (int i = 0; i < layers; i++) {
            String q = "-t layer -e " + entity + "/" + LAYERS.get(i);
            b.query(folder + "/layer-" + i,q + " -d FEATURES");
            if (i == 2) b.query(folder + "/tools-2",q + " -d TOOL");
        }
    }

    private static List<String> payload(Path path) throws Exception {
        return Files.readAllLines(path,ISO_8859_1).stream().map(String::strip)
                .filter(s -> !s.isEmpty() && !s.startsWith("###")).toList();
    }

    private void compare(Path before, Path after, int i) throws Exception {
        Path src = before.resolve(sources.get(i)), dest = after.resolve(pcs(i));
        verifyMatrix(dest,created,layerCount);
        for (int k = 2; k < layerCount + 4; k++) {
            String file = FILES.get(k) + ".info";
            var original = snapshots.get(i).containsKey(FILES.get(k)) ? payload(src.resolve(file)) : List.of();
            check(original.equals(payload(dest.resolve(file))),VERIFY);
        }
        var a = Gateway.fields(src.resolve("step.info"));
        var b = Gateway.fields(dest.resolve("step.info"));
        for (var field : List.of("gDATUMx","gDATUMy","gNUM_SR","gATTRname","gATTRval","gPROF_LENGTH"))
            check(a.containsKey(field) && a.get(field).equals(b.get(field)),VERIFY);
    }
}
