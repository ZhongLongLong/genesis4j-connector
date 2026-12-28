"""约定毫米、逆时针、无镜像。输入中心与旋转后左下角分别换算为锚点。"""

import csv
import json
import math

from lab import M1, M3, M4, cfg, check, db, models, sha
from stage import ALL, dryguard, info, roles, steps

dims = {m: v["pcsSize"] for m, v in models.items()}
first = {m: v["first"] for m, v in models.items()}


def numeric(vals):
    return all(type(x) in (float, int) and math.isfinite(x) for x in vals)


def anchor(center, datum, desired, angle):
    # All three points must use the same axis convention and mm.
    return tr((datum[0] - center[0], datum[1] - center[1]), angle, *desired)


def rot(a, x, y):
    return {0: (x, y), 90: (-y, x), 180: (-x, -y), 270: (y, -x)}[a % 360]


def tr(p, a, x, y):
    u, v = rot(a, *p)
    return (u + x, v + y)


def center(m):
    w, h = dims[m]
    return w / 2, h / 2


def expected():
    d = {}
    for m, x, y, b in cfg["panel"]["placements"]:
        w, h = models[m]["size"]
        for i, (u, v, a) in enumerate(models[m]["pieces"], 1):
            xx, yy = {0: (u, v), 90: (h - v, u), 180: (w - u, h - v), 270: (v, w - u)}[b]
            d[m, i] = (x + xx, y + yy, (a + b) % 360)
    return d


def layout(name):
    if name == "cal":
        return (220, 100), [
            ("pcs_" + M1, x, y, a)
            for x, y, a in [(5, 35, 0), (75, 45, 90), (144, 75, 180), (181, 45, 270)]
        ]
    if name.startswith("set_"):
        m = name[-3:]
        v = models[m]
        items = []
        for x, y, a in v["pieces"]:
            items.append(("pcs_" + m, *anchor(center(m), (0, 0), (x, y), a), a))
        return v["size"], items
    check(name in ("panel", "panel_pair"), "layout")
    items = []
    for m, x, y, b in cfg["panel"]["placements"]:
        if name == "panel_pair" and m not in (M1, M3):
            continue
        w, h = models[m]["size"]
        u, v = rot(b, w, h)
        items.append(("set_" + m, x - min(0, u), y - min(0, v), b))
    return cfg["panel"]["size"], items


def writecsv(f, rows):
    with f.open("w", encoding="utf-8-sig", newline="") as stream:
        csv.writer(stream).writerows(rows)


def placecsv(p, actual=None, mode="STRUCTURE"):
    rows = [
        [
            "model",
            "index",
            "expectedX",
            "expectedY",
            "expectedCCW",
            "expectedMirror",
            "actualX",
            "actualY",
            "actualCCW",
            "mirror",
            "absDX",
            "absDY",
            "method",
            "result",
        ]
    ]
    for key, (x, y, a) in sorted(expected().items()):
        r = [*key, round(x, 6), round(y, 6), a, "no"]
        if actual and key in actual:
            i, j, b, m = actual[key]
            dx = abs(x - i)
            dy = abs(y - j)
            r.extend(
                [
                    round(i, 8),
                    round(j, 8),
                    b,
                    m,
                    round(dx, 8),
                    round(dy, 8),
                    mode,
                    "PASS" if max(dx, dy) <= 0.01 and a == b and m == "no" else "FAIL",
                ]
            )
        else:
            r.extend([""] * 6 + ["offline", "NOT_MEASURED"])
        rows.append(r)
    writecsv(p / "placements.csv", rows)


def preflight(p=None):
    dryguard()
    check(cfg["unit"] == "mm" and cfg["mirror"] is False and cfg["sourceStep"] == "pcs", "inputs")
    panel = cfg["panel"]
    pw, ph = panel["size"]
    gap = panel["gap"]
    edge = panel["edge"]
    check(numeric([pw, ph, edge, gap]) and min(pw, ph, gap, edge) > 0, "panel")
    check(
        len(panel["placements"]) == 5 and {t[0] for t in panel["placements"]} == set(models),
        "coverage",
    )
    for m, x, y, ang in panel["placements"]:
        check(numeric([x, y]) and type(ang) == int and ang in (0, 90, 180, 270), "panel pose")
        a, b = dims[m]
        w, h = models[m]["size"]
        check(numeric([a, b, w, h]) and min(a, b, w, h) > 0, "sizes")
        for u, v, theta in models[m]["pieces"]:
            check(numeric([u, v]) and type(theta) == int and theta in (0, 90, 180, 270), "piece pose")
    check(max(dims[M1]) <= 30, "calibration clearance")
    frames = []
    d = expected()
    check(len(d) == 38, "count")
    for m, x, y, b in cfg["panel"]["placements"]:
        check(math.dist(d[m, 1], first[m]) < 1e-6, "first")
        w, h = models[m]["size"]
        a, c = (w, h) if b % 180 == 0 else (h, w)
        check(min(x, y, pw - x - a, ph - y - c) >= edge - 1e-6, "edge")
        for i, j, l, k in frames:
            check(max(i - x - a, j - y - c, x - l, y - k) >= gap - 1e-6, "set gap")
        frames.append((x, y, x + a, y + c))
        pieces = models[m]["pieces"]
        check(len(pieces) == dict(zip(dims, [12, 6, 6, 8, 6]))[m], "qty")
        for u, v, angle in pieces:
            check(angle == (270 if m in (M3, M4) else 0), "angle")
            r, s = map(abs, rot(angle, *center(m)))
            check(min(u - r, v - s, w - u - r, h - v - s) >= -0.01, "PCS outside " + m)
            for U, V, A in pieces:
                if (U, V) != (u, v):
                    check(max(abs(U - u) - 2 * r, abs(V - v) - 2 * s) >= -0.01, "PCS overlap")
        check(len(set(map(tuple, pieces))) == len(pieces), "dupe")
    print(f"5 SET / 38 PCS, {pw} x {ph} mm, gap {gap}, edge {edge}: OK")
    if p:
        placecsv(p)
        (p / "layout.json").write_text(
            json.dumps({s: layout(s) for s in sorted(ALL) if not s.startswith("pcs_")}, indent=2)
        )


def validate_before(p):
    preflight(p)
    check(
        (p / "ready").exists()
        and (p / "initial.json").read_bytes() == (p / "baseline.json").read_bytes(),
        "baseline",
    )
    rows = [["model", "file", "size", "sha256"]]
    count = 0
    for m, v in models.items():
        j = v["job"]
        d = p / "before" / j
        mat = d / "matrix.info"
        check(steps(mat) == ["pcs"], "steps")
        expected_roles = [
            ("cmp", "board", "signal", "positive", "", ""),
            ("sld", "board", "signal", "positive", "", ""),
            ("drill", "board", "drill", "positive", "cmp", "sld"),
        ]
        if m == M4:
            expected_roles.append(("cutout", "board", "rout", "positive", "cmp", "sld"))
        check(roles(mat) == expected_roles, "matrix " + m)
        st = info(d / "step.info")
        check(
            [
                float(st["g" + k][0])
                for k in ["NUM_SR", "DATUMx", "DATUMy", "PROF_LIMITSxmin", "PROF_LIMITSymin"]
            ]
            == [0] * 5,
            "origin or child",
        )
        check(
            math.dist([float(st["gPROF_LIMITS" + k + "max"][0]) for k in "xy"], dims[m]) < 0.001,
            "dims " + m,
        )
        for z in json.loads((d / "manifest.json").read_bytes())["files"]:
            f = d / z["file"]
            check(sha(f) == z["sha256"] and f.stat().st_size == z["size"], "SHA")
            rows.append([m, f.name, z["size"], sha(f)])
            count += 1
        check(
            not list((db / j / "symbols").iterdir()) and not list((db / j).rglob("*.lnk")), "dependency"
        )
    check(count == 36, "info count")
    writecsv(p / "before/summary.csv", rows)


if __name__ == "__main__":
    preflight()
