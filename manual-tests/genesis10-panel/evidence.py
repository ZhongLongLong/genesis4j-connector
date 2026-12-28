"""比对独立的图形范围、轮廓和阵列表，输出现场证据。"""

import json

from lab import M1, M2, M3, M4, M5, check, db, models
from layout import layout, tr, writecsv
from sr import meta, orientation
from stage import info, roles, steps
from verify import payload


def lim(f, prefix="gLIMITS"):
    g = info(f)
    return [float(g[prefix + k][0]) for k in ("xmin", "ymin", "xmax", "ymax")]


def envelope(points):
    x, y = zip(*points)
    return [min(x), min(y), max(x), max(y)]


def geomcheck(p, d):
    sign = orientation(d)
    rows = [
        [
            "step",
            "type",
            "expected_xmin",
            "expected_ymin",
            "expected_xmax",
            "expected_ymax",
            "actual_xmin",
            "actual_ymin",
            "actual_xmax",
            "actual_ymax",
            "max_mm",
        ]
    ]
    for name in [
        "cal",
        "set_" + M1,
        "set_" + M3,
        "panel_pair",
        "set_" + M2,
        "set_" + M4,
        "set_" + M5,
        "panel",
    ]:
        dest = d / name / "step.info"
        check(dest.is_file(), "missing step " + name)
        local = info(dest)
        allpts = []
        for idx, (step, x, y, ang, bb) in enumerate(meta(d, name)):
            t = sign * ang % 360
            m = step[-3:]
            src = (
                p / "before" / models[m]["job"] / "step.info"
                if step.startswith("pcs_")
                else d / step / "step.info"
            )
            a, b, c, e = lim(src)
            allpts.extend(tr(v, t, x, y) for v in [(a, b), (c, e)])
            for k in ["step", "xa", "ya", "angle", "mirror", "xmin", "xmax", "ymin", "ymax"]:
                check(local["gREPEAT" + k][idx] == local["gSR" + k][idx], "S&R vs REPEAT")
        for key, expect, actual in [
            ("feature_limits", envelope(allpts), lim(dest)),
            ("profile", [0, 0, *layout(name)[0]], lim(dest, "gPROF_LIMITS")),
        ]:
            err = max(abs(x - y) for x, y in zip(expect, actual))
            rows.append([name, key, *expect, *actual, err])
            print(name, key, err)
    writecsv(p / "bounds.csv", rows)
    check(max(r[-1] for r in rows[1:]) <= 0.01, "bounds")


def metadata(p):
    rows = [
        [
            "model",
            "job",
            "saved",
            "steps",
            "layers",
            "datum",
            "profile_mm",
            "sr",
            "tools",
            "cutout_loops",
            "symbol_dirs",
            "source_files",
        ]
    ]
    for m, v in models.items():
        j = v["job"]
        d = p / "before" / j
        st = info(d / "step.info")
        tools = info(d / "tools-2.info")
        rows.append(
            [
                m,
                j,
                next(x for x in (db / j / "misc/info").read_text().splitlines() if "SAVE_DATE" in x),
                ",".join(steps(d / "matrix.info")),
                json.dumps(roles(d / "matrix.info")),
                "0,0",
                str(lim(d / "step.info", "gPROF_LIMITS")),
                st["gNUM_SR"][0],
                len(tools["gTOOLnum"]),
                sum(z.startswith("#OB ") for z in payload(d / "layer-3.info")) if m == M4 else 0,
                len(list((db / j / "symbols").iterdir())),
                len([z for z in (db / j).rglob("*") if z.is_file()]),
            ]
        )
    writecsv(p / "source-inventory.csv", rows)
