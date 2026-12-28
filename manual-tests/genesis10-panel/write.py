"""仅操作本轮新 Job。复制指定完整源 Step，编辑器写操作每次重新校验组号。"""

import hashlib
import json

from lab import DB, M4, S, catalog, check, db, models, rd, snap, sources
from layout import layout, validate_before
from stage import ALL, Batch, Guard, info, roles, steps


def result(b, cmd):
    i = [x for x, (_, q) in enumerate(b.cmds) if q.startswith(cmd)][-1]
    return next(
        line.split(" ", 2)[-1].strip()
        for line in b.out.read_text().splitlines()
        if line.startswith("done" + str(i) + " ")
    )


def rootquery(b):
    b.query("all.info", "-t root -d JOBS_LIST -m SCRIPT")
    b._line("COM list_open_jobs,file=" + (b.d / "open.txt").as_posix())
    for j in sources:
        b._line("COM editor_group,job=" + j + ",is_step=yes,name=pcs")


def checkroot(p, b, expect):
    jobs = sorted(info(b.d / "all.info")["gJOBS_LIST"])
    check(jobs == catalog() and (p.name in jobs) == expect, "library mismatch")
    opened = [l.split()[0] for l in (b.d / "open.txt").read_text().splitlines() if l.strip()]
    sessions = (b.d / "open.txt").read_text().splitlines()
    check(all(l.split()[1:] == [S] for l in sessions if l.strip()), "unexpected session")
    check(set(opened) <= set(sources + ([p.name] if expect else [])), "unexpected job")
    check(
        all(result(b, "COM editor_group,job=" + j + ",") == "-1" for j in sources), "open source editor"
    )


def new(p):
    validate_before(p)
    check((p / "readprobe/result").read_text().splitlines()[-1] == "OK", "no script probe")
    g = Guard(p.name, json.loads((p / "catalog.json").read_text()), S)
    rd(p, "bind_probe")
    b = Batch(p, "before_create")
    rootquery(b)
    b.go()
    checkroot(p, b, False)
    check(not (db / p.name).exists() and not g.created, "target collision")
    (p / "create_attempt").touch(exist_ok=False)
    b = Batch(p, "create", g)
    b._line(
        f"COM create_entity,job=,is_fw=no,type=job,name={p.name},db={DB},fw_type=form", "job", init=True
    )
    g.created = True
    rootquery(b)
    b._line("COM is_job_open,job=" + p.name)
    b.query("matrix.info", "-t matrix -e " + p.name + "/matrix")
    b.go()
    checkroot(p, b, True)
    check(steps(b.d / "matrix.info") == [] and not roles(b.d / "matrix.info"), "not empty")
    check((db / p.name).resolve() == db / p.name, "bind path")
    (p / "bound.json").write_text(
        json.dumps(
            {
                "sessionHash": hashlib.sha256(S.encode()).hexdigest(),
                "job": p.name,
                "db": DB,
                "identity": (db / p.name).stat().st_ino,
            }
        )
    )
    if result(b, "COM is_job_open") == "yes":
        (p / "created-open").touch(exist_ok=False)
    print("bound", p.name, result(b, "COM is_job_open"))


def bound(p):
    g = Guard(p.name, json.loads((p / "catalog.json").read_text()), S)
    check(
        json.loads((p / "bound.json").read_text())
        == {
            "sessionHash": hashlib.sha256(S.encode()).hexdigest(),
            "job": p.name,
            "db": DB,
            "identity": (db / p.name).stat().st_ino,
        },
        "binding",
    )
    g.bound = g.created = True
    return g


class Edit(Batch):
    def __init__(self, p, tag, last):
        g = bound(p)
        super().__init__(p, tag, g)
        self.mat = p / last / "matrix.info"
        check((self.mat.parent / "result").read_text().splitlines()[-1] == "OK", "prior phase")
        g.steps = set(steps(self.mat))
        check(g.steps <= ALL, "unexpected step")
        self.limit = len(roles(self.mat))
        check(
            {q.name for q in (db / self.j / "steps").glob("*") if q.is_dir()} <= g.steps,
            "unexpected persisted step",
        )
        self.newsteps = set()

    def open(self):
        self._line("COM is_job_open,job=" + self.j, expect="no")
        self._line("COM open_job,job=" + self.j, "job")
        self.checkopen()

    def checkopen(self):
        self._line("COM is_job_open,job=" + self.j, expect="yes")

    def layers(self):
        check(self.limit == 0 and self.g.steps == set(), "layers")
        for row, (name, kind) in enumerate(
            [("cmp", "signal"), ("sld", "signal"), ("drill", "drill"), ("cutout", "rout")], 1
        ):
            self._line(
                f"COM matrix_add_layer,job={self.j},matrix=matrix,layer={name},row={row},context=board,type={kind},polarity=positive",
                "job",
            )
        self._line(
            f"COM matrix_layer_drill,job={self.j},matrix=matrix,layer=drill,start=cmp,end=sld", "job"
        )

    def add(self, s):
        check(s in ALL - self.g.steps and not (db / self.j / "steps" / s).exists(), "no overwrite")
        self.checkopen()
        if s.startswith("pcs_"):
            src = models[s[-3:]]["job"]
            check(
                src in sources
                and src != self.j
                and steps(self.p / "before" / src / "matrix.info") == ["pcs"],
                "src",
            )
            self._line(
                f"COM copy_entity,type=step,source_job={src},source_name=pcs,dest_job={self.j},dest_name={s}",
                s,
            )
        else:
            self._line(
                f"COM create_entity,job={self.j},is_fw=no,type=step,name={s},db={DB},fw_type=form", s
            )
        self.g.steps.add(s)
        self.newsteps.add(s)

    def editor(self, s):
        check(s in self.g.steps and not self.g.group, "step")
        self.checkopen()
        self._line(f"COM editor_group,job={self.j},is_step=yes,name={s}", expect="-1")
        self._line(f"COM open_entity,job={self.j},type=step,name={s},iconic=no", s)
        self.buf.extend(['set grp = "$READANS"', 'if ( "$grp" == "" ) exit 1', "if ( $grp < 0 ) exit 1"])
        self.g.group = (s, "$grp")
        self.scoped(s, "units,type=mm")
        self._line("COM get_units", expect="mm")

    def scoped(self, s, cmd):
        """editor_group 为 0 也有效，必须与打开本轮 Step 时的组号相等。"""
        self.g.verify(self.j, S, s, "$grp")
        check(
            cmd.split(",")[0]
            in (
                "units",
                "profile_rect",
                "sr_tab_add",
                "editor_page_close",
                "display_layer",
                "display_sr",
                "zoom_home",
                "sr_popup",
                "display_profile",
                "zoom_area",
            ),
            "editor operation",
        )
        self._line(f"COM editor_group,job={self.j},is_step=yes,name={s}", expect="$grp")
        self._line("AUX set_group,group=$grp", s)
        self._line("COM " + cmd, s)

    def leave(self, s):
        self.scoped(s, "editor_page_close")
        self.g.group = None

    def rect(self, s):
        check(s in self.newsteps and not s.startswith("pcs_"), "fresh rect")
        w, h = layout(s)[0]
        self.scoped(s, f"profile_rect,x1=0,y1=0,x2={w},y2={h}")

    def fill(self, s, sign):
        check(s in self.newsteps or (s == "cal" and self.tag == "orient"), "fresh SR")
        check(sign in (-1, 1), "angle sign")
        for sub, x, y, a in layout(s)[1]:
            check(sub in self.g.steps and sub != s, "no external")
            self.g.place(S, s, "$grp", (sub, x, y, a))
            self.scoped(
                s,
                f"sr_tab_add,line=0,step={sub},x={x:.7f},y={y:.7f},nx=1,ny=1,dx=0,dy=0,angle={int(sign * a % 360)},mirror=no,flip=no",
            )

    def save(self, reopen=False):
        check(not self.g.group, "editor still active")
        self.checkopen()
        self._line("COM save_job,job=" + self.j, "job")
        if reopen:
            self._line("COM close_job,job=" + self.j, "job")
            self.open()

    def matrix(self):
        self.query("matrix.info", "-t matrix -e " + self.j + "/matrix")

    def meta(self, s):
        self.query(s + "/step.info", "-t step -e " + self.j + "/" + s)
        self.query(s + "/profile.info", "-t step -e " + self.j + "/" + s + " -d PROF")

    def finish(self):
        self.matrix()
        self.go()
        check(set(steps(self.d / "matrix.info")) == self.g.steps, "wrong steps")
        check(
            roles(self.d / "matrix.info")
            == roles(self.p / "before" / models[M4]["job"] / "matrix.info"),
            "layer mapping",
        )
        check(
            snap(self.p, "post_" + self.tag) == json.loads((self.p / "initial.json").read_bytes()),
            "source drift",
        )


def setup(p):
    b = Edit(p, "setup", "create")
    if (p / "created-open").exists():
        b.checkopen()
    else:
        b.open()
    b.layers()
    b.add("cal")
    b.editor("cal")
    b.rect("cal")
    b.leave("cal")
    b.save(True)
    b.meta("cal")
    b.finish()
