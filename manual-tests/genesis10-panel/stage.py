"""受控脚本批次。审查目标、限制命令、独占脚本和回执，并同时检查外层与子命令状态。"""

import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

from lab import (
    BASE,
    DB,
    M1,
    S,
    call,
    catalog,
    check,
    classpath,
    db,
    log,
    models,
    repo,
    sha,
    snap,
    sources,
)

if __name__ == "__main__" and sys.argv[1:2] == ["--script-process"]:
    p = Path(os.environ["LAB_DIR"])
    d = Path.cwd()
    check(d.parent == p and p.parent == BASE and d.name == os.environ["LAB_STAGE"], "paths")
    f = d / "run.csh"
    check(
        sha(f) == os.environ["LAB_DIGEST"] and not f.is_symlink() and not (d / "result").exists(),
        "digest",
    )
    check(sys.argv[2:] == [S, "COM script_run,name=" + f.as_posix() + ",params="], "locked command")
    check(
        snap(p, "check_" + d.name) == json.loads((p / "initial.json").read_bytes())
        or os.environ["LAB_WRITE"] == "no",
        "source drift",
    )
    check(os.environ["LAB_WRITE"] in ("yes", "no"), "invalid mode")
    if os.environ["LAB_WRITE"] == "yes":
        check(
            (p / "enable").is_file()
            and (p / "create_attempt").is_file()
            and os.environ.get("PANEL_AUTHORIZED_RUN") == p.name,
            "write disabled",
        )
    (d / "once").touch(exist_ok=False)
    print(call(p, d.name, sys.argv[3], os.environ["LAB_WRITE"] == "yes"))
    sys.exit()


def inventory(st):
    return {
        key: re.findall("'([^']*)'", s)
        for key, s in re.findall(r"(?m)^set (g\w+)\s*=\s*(.*)", st.replace("\\\n", ""))
    }


def info(f):
    return inventory(f.read_text("latin1"))


def steps(f):
    return [x for x in info(f)["gCOLstep_name"] if x]


def roles(f):
    a = info(f)
    return [
        (
            name,
            *[
                a[k][i]
                for k in (
                    "gROWcontext",
                    "gROWlayer_type",
                    "gROWpolarity",
                    "gROWdrl_start",
                    "gROWdrl_end",
                )
            ],
        )
        for i, name in enumerate(a["gROWname"])
        if name
    ]


ALL = {"cal", "panel_pair", "panel"} | {k + m for k in ("pcs_", "set_") for m in models}


class Guard:
    def __init__(self, j, known, session):
        check(re.fullmatch("aip_[a-f0-9]{6}", j) and j not in known and j not in sources, "existing job")
        self.j = j
        self.session = session
        self.group = None
        self.placed = set()
        self.steps = set()
        self.bound = False
        self.created = False

    def verify(self, j, s, step=None, ctx=None):
        check(j == self.j and s == self.session and j not in sources, "target mismatch")
        if step:
            check(step in ALL, "bad step")
        if ctx is not None:
            check(self.group and self.group == (step, ctx) and step in self.steps, "editor drift")

    def place(self, s, step, ctx, row):
        self.verify(self.j, s, step, ctx)
        key = (step, *row)
        check(key not in self.placed, "duplicate")
        self.placed.add(key)


def scope(j, owner, cmd, init):
    check("\n" not in cmd and "\r" not in cmd and ";" not in cmd, "unexpected input")
    if init:
        check(
            owner == "job"
            and cmd == f"COM create_entity,job=,is_fw=no,type=job,name={j},db={DB},fw_type=form",
            "create",
        )
    elif cmd.startswith("COM copy_entity,"):
        check(owner.startswith("pcs_") and owner in ALL, "copy step")
        src = models[owner[-3:]]["job"]
        check(
            cmd
            == f"COM copy_entity,type=step,source_job={src},source_name=pcs,dest_job={j},dest_name={owner}",
            "copy destination",
        )
    elif cmd.startswith("COM create_entity,"):
        check(
            owner in ALL
            and cmd == f"COM create_entity,job={j},is_fw=no,type=step,name={owner},db={DB},fw_type=form",
            "new step",
        )
    elif cmd.startswith("COM open_entity,"):
        check(
            owner in ALL
            and cmd == f"COM open_entity,job={j},type=step,name={owner},iconic=no"
            or owner == "job"
            and cmd == f"COM open_entity,job={j},type=matrix,name=matrix,iconic=no",
            "open destination",
        )
    elif owner == "job":
        check(
            cmd in ["COM " + k + ",job=" + j for k in ("save_job", "close_job", "open_job")]
            or cmd
            in [
                f"COM matrix_add_layer,job={j},matrix=matrix,layer={layer},row={i},context=board,type={typ},polarity=positive"
                for i, (layer, typ) in enumerate(
                    [("cmp", "signal"), ("sld", "signal"), ("drill", "drill"), ("cutout", "rout")], 1
                )
            ]
            or cmd == f"COM matrix_layer_drill,job={j},matrix=matrix,layer=drill,start=cmp,end=sld",
            "job write",
        )
    else:
        check(
            owner in ALL
            and (
                cmd == "AUX set_group,group=$grp"
                or cmd.split(",")[0]
                in [
                    "COM " + x
                    for x in (
                        "units",
                        "profile_rect",
                        "sr_tab_add",
                        "editor_page_close",
                        "display_layer",
                        "display_sr",
                        "display_profile",
                        "zoom_home",
                        "zoom_area",
                        "sr_popup",
                    )
                ]
            ),
            "unscoped editor action",
        )
        check(
            not any(k in cmd for k in ("job=", "file=", "script_run", "*", "..")), "unexpected parameter"
        )


def dryguard():
    def reject(fn):
        try:
            fn()
        except ValueError:
            return
        raise RuntimeError("negative control not blocked")

    j = "aip_1234ab"
    g = Guard(j, sources, S)
    g.steps.add("cal")
    g.group = ("cal", 9)
    reject(lambda: Guard(sources[0], sources, S))
    reject(lambda: Guard(j, [j], S))
    reject(lambda: g.verify(sources[2], S))
    reject(lambda: g.verify(j, "OTHER"))
    reject(lambda: g.verify(j, S, "cal", 8))
    reject(lambda: g.verify(j, S, "panel", 9))
    g.place(S, "cal", 9, ("pcs_" + M1, 2, 3, 0))
    reject(lambda: g.place(S, "cal", 9, ("pcs_" + M1, 2, 3, 0)))
    reject(lambda: scope(j, "job", "COM save_job,job=" + sources[0], False))
    reject(
        lambda: scope(
            j,
            "pcs_" + M1,
            "COM copy_entity,type=step,source_job="
            + sources[0]
            + ",source_name=pcs,dest_job="
            + sources[1]
            + ",dest_name=pcs_"
            + M1,
            False,
        )
    )
    print("Guards: sources, existing, wrong session, wrong editor/step, duplicate rejected")


class Batch:
    def __init__(self, p, tag, guard=None):
        self.p = p
        self.d = p / tag
        self.d.mkdir()
        self.g = guard
        self.j = p.name
        self.tag = tag
        self.writes = 0
        self.cmds = []
        self.out = self.d / "result"
        check(re.fullmatch(r"[A-Za-z0-9_:/.-]+", self.out.as_posix()), "unsafe wd")
        self.buf = [
            "#!/bin/csh",
            "set report = " + self.out.as_posix(),
            "if ( -e $report ) exit 1",
            "echo BEGIN > $report",
            "VOF",
        ]

    def _line(self, cmd, owner="", expect="", init=False):
        check(re.fullmatch(r"[a-zA-Z0-9_,.=$:/ -]+", cmd), "unsupported command characters")
        if owner:
            g = self.g
            check(g is not None and (g.bound or init), "unbound")
            g.verify(self.j, S, owner if owner != "job" else None)
            scope(self.j, owner, cmd, init)
            if owner != "job" and not cmd.startswith(
                ("COM create_entity,", "COM open_entity,", "COM copy_entity,")
            ):
                g.verify(self.j, S, owner, "$grp")
            self.writes += 1
        else:
            check(
                re.match(
                    r"COM (?:info,|list_open_jobs,|get_version$|is_job_open,|editor_group,|get_units$)",
                    cmd,
                ),
                "not read",
            )
        i = len(self.cmds)
        self.cmds.append((owner, cmd))
        self.buf += [
            "echo start" + str(i) + " >> $report",
            cmd,
            'echo "done' + str(i) + ' $STATUS $READANS" >> $report',
            "if ( $STATUS != 0 ) exit 1",
        ]
        if expect:
            self.buf.append('if ( "$READANS" != "' + expect + '" ) exit 1')

    def query(self, fn, args):
        f = self.d / fn
        check(
            not f.exists()
            and f.parent.is_relative_to(self.d)
            and ".." not in fn
            and re.fullmatch(r"[-a-zA-Z0-9_ ./]+", args),
            "invalid INFO",
        )
        f.parent.mkdir(exist_ok=True, parents=True)
        self._line("COM info,out_file=" + f.as_posix() + ",write_mode=replace,units=mm,args= " + args)
        self.buf += ["if ( ! -e " + f.as_posix() + " ) exit 1"]
        return f

    def go(self):
        """外层退出码 0 仍可能有子命令错误。任何未完成批次都不能自动重发。"""
        f = self.d / "run.csh"
        self.buf += ["VON", "echo OK >> $report"]
        with f.open("xb") as fh:
            fh.write(("\n".join(self.buf) + "\n").encode("ascii"))
        (self.d / "plan.json").write_text(json.dumps(self.cmds, indent=1))
        if self.writes:
            check(os.environ.get("PANEL_AUTHORIZED_RUN") == self.p.name, "write disabled")
            check(
                self.g
                and self.g.session == S
                and self.g.j == self.p.name
                and (self.p / "enable").is_file(),
                "dry mode",
            )
            check(
                catalog()
                == sorted(
                    json.loads((self.p / "catalog.json").read_text())
                    + ([self.j] if self.g.bound else [])
                ),
                "catalog drift",
            )
            if self.g.bound:
                check(
                    (db / self.j).resolve() == db / self.j and not (db / self.j).is_junction(),
                    "job alias",
                )
            check(not (repo / "work/lan-demo/pending.json").exists(), "pending task")
        cmd = [
            "java",
            "-cp",
            classpath,
            "com.cxy.genesis.connector.LabStage",
            self.d,
            sys.executable,
            Path(__file__).resolve().parent / "stage.py",
            S,
        ]
        result = subprocess.run(
            cmd,
            check=False,
            cwd=self.d,
            env=dict(
                os.environ,
                LAB_DIR=str(self.p),
                LAB_STAGE=self.tag,
                LAB_DIGEST=sha(f),
                LAB_WRITE="yes" if self.writes else "no",
            ),
        )
        for _ in range(300):
            if result.returncode or (
                self.out.exists() and self.out.read_bytes().rstrip().endswith(b"OK")
            ):
                break
            time.sleep(0.15)
        lines = self.out.read_text("latin1").splitlines() if self.out.exists() else []
        for i, (st, c) in enumerate(self.cmds):
            if "start" + str(i) not in lines:
                break
            ans = next((l for l in lines if l.startswith("done" + str(i) + " ")), "UNKNOWN")
            log(
                self.p,
                self.tag
                + " "
                + (f"WRITE {DB}/" + self.j + "/" + st if st else "READ")
                + " "
                + c
                + " "
                + ans,
            )
        check(
            not result.returncode
            and lines
            and lines[-1] == "OK"
            and len(lines) == 2 + 2 * len(self.cmds),
            "inspect " + self.tag + " " + str(lines[-4:]),
        )
        for i in range(len(self.cmds)):
            check(
                lines[2 * i + 1] == "start" + str(i)
                and lines[2 * i + 2].split()[:2] == ["done" + str(i), "0"],
                "command failed or incomplete",
            )
        print(self.tag, len(self.cmds), "OK", flush=True)
        return self.d


def probe(p):

    b = Batch(p, "readprobe")
    b._line("COM get_version")
    b._line("COM list_open_jobs,file=" + (b.d / "open.txt").as_posix())
    b._line("COM is_job_open,job=" + sources[0])
    b.query("matrix.info", "-t matrix -e " + sources[0] + "/matrix")
    b.go()
    check(
        (b.d / "matrix.info").read_bytes() == (p / "before" / sources[0] / "matrix.info").read_bytes(),
        "baseline differs",
    )
    print(b.out.read_text())
