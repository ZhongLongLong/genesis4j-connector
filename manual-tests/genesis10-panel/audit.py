"""只审计有 start 标记的命令。中断后保留未知状态，供现场人工核对。"""

import csv
import json
import re
from collections import Counter

from lab import DB, check
from layout import writecsv
from stage import ALL


def audit(p):
    lines = [["stage", "seq", "database", "job", "scope", "command", "status", "reply"]]
    for d in sorted(
        [q.parent for q in p.glob("*/result")], key=lambda z: (z / "result").stat().st_mtime_ns
    ):
        cmds = json.loads((d / "plan.json").read_bytes())
        t = (d / "result").read_text("latin1").splitlines()
        for i, (target, cmd) in enumerate(cmds):
            if not target or "start" + str(i) not in t:
                continue
            res = next((x for x in t if x.startswith("done" + str(i) + " ")), "done UNKNOWN").split(
                maxsplit=2
            )
            check(target in ALL | {"job"}, "scope")
            for j in re.findall("(?:^|,)(?:dest_job|job)=([^,]+)", cmd):
                check(j == p.name, "foreign job")
            if cmd.startswith("COM copy_entity"):
                check("dest_job=" + p.name in cmd, "foreign copy")
            lines.append(
                [
                    d.name,
                    i,
                    DB,
                    p.name,
                    target,
                    cmd.replace(p.as_posix(), "RUN"),
                    res[1],
                    res[2] if len(res) == 3 else "",
                ]
            )
    writecsv(p / "writes.csv", lines)
    print("executed", len(lines) - 1, "nonzero", [r[:2] + [r[6]] for r in lines[1:] if r[6] != "0"])
    print(Counter(r[5].split(",")[0] for r in lines[1:]))


def stats(p):
    rs = list(csv.DictReader((p / "placements.csv").open(encoding="utf-8-sig")))
    print("peak", max((float(r[k]), r["model"], r["index"], k) for r in rs for k in ("absDX", "absDY")))
    print(
        "first",
        [(r["model"], r["actualX"], r["actualY"], r["actualCCW"]) for r in rs if r["index"] == "1"],
    )
    print("status", Counter(r["result"] for r in rs))
    for k in ["source-diff", "landmarks", "bounds"]:
        path = p / (k + ".csv")
        if path.exists():
            print(k, len(path.read_text(encoding="utf-8-sig").splitlines()) - 1)
