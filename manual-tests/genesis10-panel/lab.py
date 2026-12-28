"""现场环境、源工程只读指纹、Gateway 进程记录和 Java READ_PCS 桥接。"""

import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

CODE = Path(__file__).resolve().parent
repo = CODE.parents[1]
BASE = repo / "target" / "panel-lab"
root = Path(os.environ.get("GENESIS_ROOT", ""))
db = root / "fw/jobs"
gw = (root / "e100/misc/gateway.exe").as_posix()
S = os.environ.get("GENESIS_SESSION", "offline")
DB = os.environ.get("GENESIS_DB", "offline")
fixture = Path(os.environ.get("PANEL_FIXTURE", CODE / "example.json")).resolve()
lib = BASE / "lib"
cl = BASE / "classes"
classpath = os.pathsep.join((str(cl), str(lib / "*")))


def live_settings():
    check(sys.platform == "win32" and root.is_absolute() and Path(gw).is_file(), "set GENESIS_ROOT")
    check(
        re.fullmatch(r"[\w.-]+@[\w.-]+", S, re.ASCII) and DB != "offline",
        "set GENESIS_SESSION / GENESIS_DB",
    )
    check(
        "PANEL_FIXTURE" in os.environ
        and Path(os.environ["PANEL_FIXTURE"]).is_absolute()
        and not fixture.is_relative_to(repo)
        and sha(fixture) != sha(CODE / "example.json"),
        "private input required outside repository",
    )
    check(
        re.fullmatch(r"[A-Za-z]:/[A-Za-z0-9_./-]+", BASE.as_posix()),
        "Gateway requires a simple ASCII path",
    )
    check(not (repo / "work/lan-demo/pending.json").exists(), "pending task")
    catalog()


def check(b, msg):
    if not b:
        raise ValueError(msg)


def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()


def log(p, msg):
    with (p / "commands.log").open("a", encoding="utf8") as f:
        f.write(
            datetime.datetime.now().isoformat(timespec="seconds")
            + " "
            + msg.replace(S, "SESSION").replace(p.as_posix(), "RUN")
            + "\n"
        )


def call(p, stage, msg, write=False):
    live_settings()
    check(p.parent == BASE and p.resolve() == p and re.fullmatch("aip_[0-9a-f]{6}", p.name), "run path")
    check(json.loads((p / "identity.json").read_bytes()) == identity(), "changed fixture or session")
    d = p / "trace"
    d.mkdir(exist_ok=True)
    key = stage + "-" + str(time.time_ns())
    t = time.monotonic()
    log(p, key + " " + (f"WRITE db={DB} " + (p.name) + " " if write else "READ ") + msg)
    try:
        r = subprocess.run(
            [gw] + (["WHO"] if msg == "WHO" else [S, msg]),
            capture_output=True,
            check=False,
            timeout=145,
            cwd=d,
        )
    except Exception as ex:
        log(p, key + " STOP " + type(ex).__name__)
        raise
    (d / (key + ".out")).write_bytes(r.stdout)
    (d / (key + ".err")).write_bytes(r.stderr)
    s = r.stdout.decode("latin1").strip()
    log(
        p,
        f"{key} exit={r.returncode} {time.monotonic() - t:.3f}s stderr={len(r.stderr)} result={s[:180]!r}",
    )
    check(r.returncode == 0 and not r.stderr and s, "gateway process " + key)
    if msg == "WHO":
        check(s.split() == [S], "not exclusive")
    else:
        check(s.split()[0] == "0", "gateway " + s[:80])
    return s


def bridge():
    p = Path(os.environ["LAB_DIR"])
    a = sys.argv[2:]
    if a == ["WHO"]:
        msg = "WHO"
    else:
        check(len(a) == 2 and a[0] == S and a[1].startswith("COM info,out_file="), "read only")
        msg = a[1]
        out = Path(msg.split(",")[1].split("=")[1])
        check(
            out.resolve().parent == Path.cwd().resolve()
            and Path.cwd().is_relative_to(p)
            and not out.exists(),
            "new output",
        )
    if "LAB_FRESH" in os.environ and msg != "WHO":
        # Only accept a completed single-batch read with the same entity, units and exact argument string.
        batch = Path(os.environ["LAB_FRESH"])
        src = batch / Path.cwd().name / out.name
        check(batch.parent == p and (batch / "result").read_text().splitlines()[-1] == "OK", "bad batch")
        recorded = msg.replace(out.as_posix(), src.as_posix())
        check(
            ["", recorded] in json.loads((batch / "plan.json").read_bytes()),
            "unmatched query " + recorded,
        )
        check(src.stat().st_size > 0, "empty")
        with out.open("xb") as dst:
            dst.write(src.read_bytes())
        log(p, "READ_PCS verified fresh " + recorded + " sha256=" + sha(src))
        print(0)
    else:
        print(call(p, os.environ["LAB_STAGE"], msg))


check(re.fullmatch("[a-z0-9_]+", DB), "invalid db name")
cfg = json.loads(fixture.read_bytes())
models = {a["model"]: a for a in cfg["sets"]}
sources = [a["job"] for a in models.values()]
check(len(models) == len(cfg["sets"]) == len(set(sources)) == 5, "need five unique models and sources")
check(all(re.fullmatch("[0-9]{3}", m) for m in models), "model code")
check(
    all(re.fullmatch("[a-z0-9][a-z0-9_]{0,30}", j) and not j.startswith("aip_") for j in sources),
    "unsafe source",
)
M1, M2, M3, M4, M5 = models


def build():
    # Only the dependency JARs are needed. Compile the current checkout, not a previous test binary.
    import zipfile

    jars = list((repo / "target").glob("genesis4j-connector-*.jar"))
    check(len(jars) == 1, "build executable JAR with mvn package first")
    with zipfile.ZipFile(jars[0]) as z:
        deps = [n for n in z.namelist() if re.fullmatch("BOOT-INF/lib/[^/]+[.]jar", n)]
        check(deps, "missing BOOT-INF/lib")
        lib.mkdir(exist_ok=True, parents=True)
        check(
            {p.name for p in lib.glob("*.jar")} <= {Path(n).name for n in deps},
            "use clean build directory",
        )
        for n in deps:
            (lib / Path(n).name).write_bytes(z.read(n))
    cl.mkdir(exist_ok=True)
    files = list((repo / "src/main/java/com/cxy/genesis/connector").glob("*.java"))
    subprocess.run(
        [
            "javac",
            "-encoding",
            "UTF-8",
            "-proc:none",
            "-cp",
            str(lib / "*"),
            "-d",
            str(cl),
            *files,
            CODE / "ReadPcs.java",
            CODE / "LabStage.java",
        ],
        check=True,
    )


def rd(p, stage, j=None, step="pcs", fresh=None):
    """fresh 仅用于匹配本批已执行的 INFO 请求，防止把其他阶段的文件当成新回读。"""
    d = p / stage / (j if step == "pcs" else step) if j else p / stage
    d.mkdir(parents=True, exist_ok=False)
    cmd = [
        "java",
        "-cp",
        classpath,
        "com.cxy.genesis.connector.ReadPcs",
        d,
        sys.executable,
        Path(__file__).resolve(),
        S,
    ]
    if j:
        cmd.extend([j, step])
    subprocess.run(
        cmd,
        env=dict(
            {k: v for k, v in os.environ.items() if k != "LAB_FRESH"},
            LAB_DIR=str(p),
            LAB_STAGE=stage,
            **({"LAB_FRESH": str(fresh)} if fresh else {}),
        ),
        check=True,
        cwd=d,
    )
    print(stage, j, step, "OK", flush=True)
    return d


def catalog():
    txt = (root / "sys/dblist").read_text().lower()
    expected = "dbs{name=" + DB + "path=" + db.parent.as_posix().lower() + "access=}"
    check(re.sub(r"\s", "", txt) == expected and db.resolve() == db, "single database mismatch")
    return sorted(x.name for x in db.iterdir() if x.is_dir())


def snap(p, name):
    rec = {}
    for j in sources:
        folder = db / j
        check(folder.is_dir() and folder.resolve() == folder and not folder.is_junction(), "alias")
        for f in sorted(folder.rglob("*")):
            check(not f.is_junction() and not f.is_symlink(), "linked source file")
            if f.is_file():
                rec[f.relative_to(db).as_posix()] = [sha(f), f.stat().st_size, f.stat().st_mtime_ns]
    (p / (name + ".json")).write_text(json.dumps(rec, indent=1))
    return rec


def identity():
    return [sha(fixture), str(db.resolve()), DB, hashlib.sha256(S.encode()).hexdigest()]


def before(p):
    build()
    p.mkdir()
    (p / "identity.json").write_text(json.dumps(identity()))
    shutil.copyfile(fixture, p / "fixture.json")
    c = catalog()
    check(p.name not in c and set(sources) <= set(c), "identity")
    (p / "catalog.json").write_text(json.dumps(c))
    snap(p, "initial")
    with (p / "versions.txt").open("w") as f:
        for args in [
            ["git", "status", "--short", "--branch"],
            ["git", "log", "-1", "--oneline"],
            ["java", "-version"],
        ]:
            subprocess.run(args, cwd=repo, stdout=f, stderr=f, check=True)
    rd(p, "probe")
    print(call(p, "A", "COM get_version"))
    out = p / "open.txt"
    call(p, "A", "COM list_open_jobs,file=" + out.as_posix())
    check(out.exists() and not out.read_bytes().strip(), "check open.txt")
    call(
        p,
        "A",
        "COM info,out_file="
        + (p / "jobs.info").as_posix()
        + ",write_mode=replace,units=mm,args= -t root -d JOBS_LIST -m SCRIPT",
    )
    check(sorted(re.findall("'([^']+)'", (p / "jobs.info").read_text())) == c, "job list")
    for j in sources:
        rd(p, "before", j)
    check(snap(p, "baseline") == json.loads((p / "initial.json").read_bytes()), "source change")
    (p / "ready").touch()


if __name__ == "__main__" and sys.argv[1:2] == ["--read-process"]:
    bridge()
