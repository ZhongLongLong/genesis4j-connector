"""手工测试。默认离线，只有显式 --write 加本轮预检目录名才能创建工程。"""

import argparse
import json
import os
import re
import secrets

from audit import audit, stats
from evidence import geomcheck, metadata
from lab import (
    BASE,
    M1,
    M2,
    M3,
    M4,
    M5,
    before,
    check,
    fixture,
    identity,
    live_settings,
    models,
    repo,
    sha,
    sources,
)
from layout import layout, preflight, validate_before
from sr import collect, generate, independent, meta, orientation, read_all
from stage import probe
from verify import duplicate, sources_after
from write import new, setup


def enable(p):
    check(p.resolve() == p and p.parent == BASE and re.fullmatch("aip_[a-f0-9]{6}", p.name), "name")
    check(json.loads((p / "identity.json").read_bytes()) == identity(), "changed fixture or session")
    check(sha(p / "fixture.json") == sha(fixture), "fixture drift")
    check(
        (p / "readprobe/matrix.info").read_bytes()
        == (p / "before" / sources[0] / "matrix.info").read_bytes(),
        "probe",
    )
    check(not (repo / "work/lan-demo/pending.json").exists(), "pending")
    validate_before(p)
    (p / "enable").touch(exist_ok=False)
    new(p)


def phases(p):
    setup(p)
    check(not meta(p / "setup", "cal"), "unexpected calibration instances")
    duplicate(p, M1, "setup")
    duplicate(p, M3, "copy" + M1)
    generate(p, "copy" + M3, "cal", 1)
    sign = orientation(p / "orient")
    runsets(p, sign)


def runsets(p, sign):
    last = "orient"
    for s in ("set_" + M1, "set_" + M3, "panel_pair"):
        last = generate(p, last, s, sign)
    collect(p / last, "panel_pair", sign)
    for m in (M2, M4, M5):
        last = duplicate(p, m, last)
        last = generate(p, last, "set_" + m, sign)
    last = generate(p, last, "panel", sign)
    collect(p / last, "panel", sign)
    d = read_all(p, last)
    independent(p, d, sign)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--prepare", action="store_true")
    ap.add_argument("--write", metavar="FRESH_RUN")
    ap.add_argument("--review", metavar="RUN")
    a = ap.parse_args()
    preflight()
    check(sum(bool(x) for x in vars(a).values()) <= 1, "one mode")
    if any(vars(a).values()):
        live_settings()
    if a.prepare:
        p = BASE / ("aip_" + secrets.token_hex(3))
        print(p, flush=True)
        before(p)
        probe(p)
        validate_before(p)
        metadata(p)
    elif a.write:
        check(re.fullmatch("aip_[a-f0-9]{6}", a.write), "invalid run identifier")
        p = BASE / a.write
        os.environ["PANEL_AUTHORIZED_RUN"] = p.name
        try:
            enable(p)
            phases(p)
        finally:
            os.environ.pop("PANEL_AUTHORIZED_RUN", None)
            if (p / "create_attempt").exists():
                audit(p)
        sources_after(p)
        geomcheck(p, p / "reopen")
        stats(p)
    elif a.review:
        check(re.fullmatch("aip_[a-f0-9]{6}", a.review), "run")
        p = BASE / a.review
        check(
            p.resolve() == p and json.loads((p / "identity.json").read_bytes()) == identity(), "binding"
        )
        sources_after(p)
        audit(p)
    else:
        print("DRY RUN. No Gateway commands. Jobs:", sources)
        for s in ["cal", *["set_" + m for m in models], "panel_pair", "panel"]:
            print(s, layout(s)[0], len(layout(s)[1]))


if __name__ == "__main__":
    main()
