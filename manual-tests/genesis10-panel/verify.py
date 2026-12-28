"""核对源前后摘要，复制前重新查重，每次新增副本均检查先前副本。"""

import itertools
import json
from collections import Counter

from lab import M4, check, db, log, models, rd, sha, snap
from layout import writecsv
from stage import Batch, info, roles, steps
from write import Edit, checkroot, rootquery


def capture(b, j, s, all_layers=True):
    pre = (j if s == "pcs" else s) + "/"
    b.query(pre + "matrix.info", "-t matrix -e " + j + "/matrix")
    stem = j + "/" + s
    b.query(pre + "step.info", "-t step -e " + stem)
    b.query(pre + "profile.info", "-t step -e " + stem + " -d PROF")
    for i, name in enumerate(["cmp", "sld", "drill"] + (["cutout"] if all_layers else [])):
        q = "-t layer -e " + stem + "/" + name
        b.query(pre + f"layer-{i}.info", q + " -d FEATURES")
        if name == "drill":
            b.query(pre + "tools-2.info", q + " -d TOOL")


def sources_after(p):
    b = Batch(p, "returned")
    rootquery(b)
    for m, v in models.items():
        capture(b, v["job"], "pcs", m == M4)
    b.go()
    for m, v in models.items():
        rd(p, "after", v["job"], fresh=b.d)
    return diff(p)


def diff(p):
    a = json.loads((p / "initial.json").read_bytes())
    z = snap(p, "final")
    out = [
        [
            "scope",
            "object",
            "before_size",
            "after_size",
            "before_sha256",
            "after_sha256",
            "status",
            "reason",
        ]
    ]
    for name in sorted(set(a) | set(z)):
        h, n, t = a.get(name, ("", 0, None))
        i, k, u = z.get(name, ("", 0, None))
        out.append(
            [
                "saved",
                name,
                n,
                k,
                h,
                i,
                "SAME" if (h, t) == (i, u) else "DIFF",
                "bytes + mtime" if t == u else "mtime differs",
            ]
        )
    for f in sorted((p / "before").glob("*/*.info")):
        dest = p / "after" / f.parent.name / f.name
        ok = dest.exists() and sha(f) == sha(dest)
        out.append(
            [
                "Gateway",
                f.parent.name + "/" + f.name,
                f.stat().st_size,
                dest.stat().st_size if dest.exists() else 0,
                sha(f),
                sha(dest) if dest.exists() else "",
                "SAME" if ok else "DIFF",
                "all lines" if ok else "inspect raw",
            ]
        )
    writecsv(p / "source-diff.csv", out)
    writecsv(
        p / "after/summary.csv",
        [["job/file", "size", "sha256"]] + [[r[1], r[3], r[5]] for r in out if r[0] == "Gateway"],
    )
    print(Counter(r[-2] for r in out[1:]))
    check(
        len(list((p / "before").glob("*/*.info"))) == 36
        and len(list((p / "after").glob("*/*.info"))) == 36
        and all(r[-2] == "SAME" for r in out[1:]),
        "source difference",
    )


def payload(f):
    return [
        t.strip() for t in f.read_text("latin1").splitlines() if t.strip() and not t.startswith("###")
    ]


def samepcs(p, d, m):
    src = p / "before" / models[m]["job"]
    check(roles(d / "matrix.info") == roles(p / "before" / models[M4]["job"] / "matrix.info"), "matrix")
    for f in ["layer-0.info", "layer-1.info", "layer-2.info", "tools-2.info", "profile.info"] + (
        ["layer-3.info"] if m == M4 else []
    ):
        a = payload(src / f)
        b = payload(d / f)
        check(
            a == b,
            m
            + " "
            + f
            + " differs: "
            + str(next(((u, v) for u, v in itertools.zip_longest(a, b) if u != v), None)),
        )
    if m != M4:
        check(not payload(d / "layer-3.info"), "ROUT spill")
    orig = info(src / "step.info")
    new = info(d / "step.info")
    for k in ["gDATUMx", "gDATUMy", "gNUM_SR", "gATTRname", "gATTRval", "gPROF_LENGTH"]:
        check(orig[k] == new[k], m + " step field " + k)
    print("verified", m, flush=True)


def attr(p, m):
    src = db / models[m]["job"] / "steps/pcs"
    dst = db / p.name / "steps" / ("pcs_" + m)
    for f in src.rglob("attrlist"):
        g = dst / f.relative_to(src)
        default = db / p.name / "steps/cal" / f.relative_to(src)

        def attrs(file):
            return dict(tuple(y.strip() for y in x.split("=", 1)) for x in payload(file))

        original = attrs(f)
        target = attrs(g)
        base = attrs(default)
        delta = {
            k: (base.get(k), v) for k, v in target.items() if k not in original and v != base.get(k)
        }
        check(
            all(target.get(k) == v for k, v in original.items())
            and set(delta) <= {".entity_version"}
            and set(base) <= set(target),
            "attributes " + str(delta),
        )
        log(
            p,
            "ATTR "
            + m
            + "/"
            + f.parent.name
            + " source="
            + str(len(original))
            + " explicit verified, defaults="
            + str(len(base))
            + " delta="
            + repr(delta),
        )


def duplicate(p, m, last):
    s = "pcs_" + m
    gate = Batch(p, "gate" + m)
    rootquery(gate)
    gate.query("matrix.info", "-t matrix -e " + p.name + "/matrix")
    gate._line("COM is_job_open,job=" + p.name, expect="yes")
    gate.go()
    checkroot(p, gate, True)
    check(
        steps(gate.d / "matrix.info") == steps(p / last / "matrix.info")
        and s not in steps(gate.d / "matrix.info"),
        "occupied",
    )
    b = Edit(p, "copy" + m, last)
    b.add(s)
    b.save()
    for step in sorted(b.g.steps):
        if step.startswith("pcs_"):
            capture(b, p.name, step)
    b.finish()
    for step in sorted(b.g.steps):
        if step.startswith("pcs_"):
            samepcs(p, b.d / step, step[-3:])
    rd(p, "copied", p.name, s, b.d)
    attr(p, m)
    return b.tag
