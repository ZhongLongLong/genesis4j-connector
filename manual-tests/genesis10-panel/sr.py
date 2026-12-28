"""四向标定、两级 S&R 写入和重开后的逐片核对。"""

import math

from lab import M1, M4, check, models, rd
from layout import center, dims, expected, layout, placecsv, rot, tr, writecsv
from stage import info
from verify import attr, capture, payload, samepcs
from write import Edit


def meta(d, s):
    fields = info(d / s / "step.info")
    g = lambda k: fields["g" + k]
    v = lambda k: float(g(k)[0])
    check(v("DATUMx") == v("DATUMy") == 0, "datum " + s)
    limits = [v("PROF_LIMITS" + k) for k in ["xmin", "ymin", "xmax", "ymax"]]
    check(math.dist(limits, [0, 0, *layout(s)[0]]) < 0.01, "profile " + s + str(limits))
    rows = []
    for i, child in enumerate(g("SRstep")):

        def val(k, i=i):
            return g("SR" + k)[i]

        def num(k):
            return float(val(k))

        check(
            num("nx") == num("ny") == 1
            and val("mirror").lower() == "no"
            and g("REPEATmirror")[i] == "no"
            and ("gSRflip" not in fields or val("flip").lower() == "no"),
            "repeat/flip",
        )
        rows.append(
            (
                child,
                num("xa"),
                num("ya"),
                num("angle") % 360,
                tuple(num(k) for k in ["xmin", "ymin", "xmax", "ymax"]),
            )
        )
    check(len(rows) == v("NUM_SR"), "SR count")
    return rows


def bounds(size, x, y, a):
    u, v = rot(a, *size)
    return (min(x, x + u), min(y, y + v), max(x, x + u), max(y, y + v))


def orientation(d):
    """从实际 S&R 包围盒确定角度符号。方向不唯一时中止。"""
    rows = meta(d, "cal")
    check(
        len(rows) == 4
        and {r[3] for r in rows} == {0, 90, 180, 270}
        and all(r[0] == "pcs_" + M1 for r in rows),
        "cal",
    )
    errors = {}
    for sign in [1, -1]:
        errors[sign] = max(math.dist(bounds(dims[M1], x, y, a * sign), box) for _, x, y, a, box in rows)
    print("orientation errors", errors)
    sign = min(errors, key=errors.get)
    check(errors[sign] < 0.01 and errors[-sign] > 1, "angle ambiguous")
    return sign


def validate(d, s, sign):
    actual = meta(d, s)
    result = []
    for item, x, y, a in layout(s)[1]:
        row = min(actual, key=lambda r: math.dist((x, y), r[1:3]))
        actual.remove(row)
        child, xx, yy, b, box = row
        check(
            item == child and max(abs(xx - x), abs(yy - y)) <= 0.01 and (sign * b - a) % 360 == 0,
            "placement " + s + str(row),
        )
        size = dims[item[-3:]] if item.startswith("pcs_") else models[item[-3:]]["size"]
        check(
            max(abs(z - t) for z, t in zip(bounds(size, x, y, a), box)) <= 0.01, "SR bounds " + str(row)
        )
        result.append((child, xx, yy, (b * sign) % 360))
    check(not actual, "extra instances")
    return result


def generate(p, last, s, sign):
    b = Edit(p, "orient" if s == "cal" else "add_" + s, last)
    if s != "cal":
        b.add(s)
    b.editor(s)
    if s != "cal":
        b.rect(s)
    b.fill(s, sign)
    b.leave(s)
    b.save()
    b.meta(s)
    if s.startswith("panel"):
        for st in sorted(b.g.steps):
            if st.startswith("set_"):
                b.meta(st)
    b.finish()
    if s != "cal":
        validate(b.d, s, sign)
    return b.tag


def collect(d, s, sign):
    ac = {}
    for sub, x, y, b in validate(d, s, sign):
        m = sub[-3:]
        for i, (pcs, u, v, a) in enumerate(validate(d, sub, sign), 1):
            loc = tr(center(m), a, u, v)
            cx, cy = tr(loc, b, x, y)
            check((m, i) not in ac and pcs == "pcs_" + m, "source")
            ac[m, i] = cx, cy, (a + b) % 360, "no"
            check(max(abs(x - y) for x, y in zip(expected()[m, i], ac[m, i][:3])) <= 0.01, "final")
    check(len(ac) == (18 if s == "panel_pair" else 38), "count")
    print("validated", s, len(ac))
    return ac


def read_all(p, last):
    b = Edit(p, "reopen", last)
    b.save(True)
    for s in sorted(b.g.steps):
        if s.startswith("pcs_"):
            capture(b, p.name, s)
        else:
            b.meta(s)
    b.finish()
    return b.d


def independent(p, d, sign):
    for m in models:
        s = "pcs_" + m
        samepcs(p, d / s, m)
        attr(p, m)
        rd(p, "checked", p.name, s, d)
    ac = collect(d, "panel", sign)
    collect(d, "panel_pair", sign)
    placecsv(p, ac, "SR+profile bounds")
    rows = [
        [
            "model",
            "index",
            "feature",
            "localX",
            "localY",
            "expectedX",
            "expectedY",
            "actualX",
            "actualY",
            "dx",
            "dy",
        ]
    ]
    for m, v in models.items():
        a = p / "before" / v["job"]
        b = d / ("pcs_" + m)

        def witness(folder, m=m):
            feats = {}
            for name, k in [("drill", 2), ("cmp", 0), ("sld", 1)]:
                pts = [
                    tuple(map(float, z.split()[1:3]))
                    for z in payload(folder / f"layer-{k}.info")
                    if z.startswith(("#P ", "#L ", "#OB "))
                ]
                feats[name + "1"] = pts[0]
                feats[name + "2"] = max(pts, key=lambda t: math.dist(t, pts[0]))
            feats["edge"] = next(
                tuple(map(float, z.split()[1:3]))
                for z in payload(folder / "profile.info")
                if z.startswith("#OB ")
            )
            if m == M4:
                slots = [z for z in payload(folder / "layer-3.info") if z.startswith("#OB ")]
                check(len(slots) == 4, "slots")
                for j, z in enumerate(slots):
                    feats["slot" + str(j)] = tuple(map(float, z.split()[1:3]))
            return feats

        old = witness(a)
        new = witness(b)
        for k, pt in old.items():
            for (mm, i), (xx, yy, angle, _) in ac.items():
                if mm != m:
                    continue
                x, y, alpha = expected()[m, i]
                cx, cy = center(m)
                q = tr((pt[0] - cx, pt[1] - cy), alpha, x, y)
                r = tr((new[k][0] - cx, new[k][1] - cy), angle, xx, yy)
                rows.append([m, i, k, *pt, *q, *r, abs(q[0] - r[0]), abs(q[1] - r[1])])
    writecsv(p / "landmarks.csv", rows)
    check(max(max(r[-2:]) for r in rows[1:]) <= 0.01, "landmarks")
