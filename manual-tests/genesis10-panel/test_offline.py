"""纯离线测试。即便误触进程入口也应立即失败。"""

import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import layout
import run
import stage
from lab import M1, M3, S, cfg, models, sources
from write import Edit


class PanelTest(unittest.TestCase):
    def setUp(self):
        block = patch("subprocess.run", side_effect=AssertionError("unexpected process"))
        block.start()
        self.addCleanup(block.stop)

    def test_default_is_offline(self):
        with patch.object(sys, "argv", ["run.py"]):
            run.main()

    def test_anchor_math(self):
        for angle, xy in [(0, (7, 18)), (90, (12, 17)), (180, (13, 22)), (270, (8, 23))]:
            self.assertEqual(layout.anchor((5, 3), (2, 1), (10, 20), angle), xy)

    def test_two_levels_and_final_centers(self):
        expected = layout.expected()
        self.assertEqual(len(expected), 38)
        for step, x, y, b in layout.layout("panel")[1]:
            model = step[-3:]
            for i, (pcs, u, v, a) in enumerate(layout.layout(step)[1], 1):
                self.assertEqual(pcs, "pcs_" + model)
                point = layout.tr(layout.center(model), a, u, v)
                rx, ry = layout.tr(point, b, x, y)
                X, Y, angle = expected[model, i]
                self.assertAlmostEqual(X, rx)
                self.assertAlmostEqual(Y, ry)
                self.assertEqual(angle, (a + b) % 360)

    def test_source_and_other_job_are_not_targets(self):
        job = "aip_abcdef"
        with self.assertRaises(ValueError):
            stage.Guard(job, [job], S)
        with self.assertRaises(ValueError):
            stage.scope(job, "job", "COM save_job,job=" + sources[0], False)
        with self.assertRaises(ValueError):
            stage.scope(
                job,
                "pcs_" + M1,
                f"COM copy_entity,type=step,source_job={sources[0]},source_name=pcs,dest_job=aip_123abc,dest_name=pcs_{M1}",
                False,
            )

    def test_editor_guards_and_clockwise_angles(self):
        # Only assemble the commands, never execute a script.
        with TemporaryDirectory() as td:
            p = Path(td) / "aip_abcdef"
            p.mkdir()
            g = stage.Guard(p.name, [], S)
            g.bound = True
            b = Edit.__new__(Edit)
            stage.Batch.__init__(b, p, "check", g)
            name = "set_" + M3
            g.steps = {name, "pcs_" + M3}
            b.newsteps = {name}
            with self.assertRaises(ValueError):
                b.fill(name, -1)
            g.group = (name, "$grp")
            with self.assertRaises(ValueError):
                g.verify(p.name, "changed", name, "$grp")
            b.fill(name, -1)
            for i in range(0, len(b.cmds), 3):
                self.assertTrue(b.cmds[i][1].startswith("COM editor_group,job=" + p.name))
                self.assertEqual(b.cmds[i + 1][1], "AUX set_group,group=$grp")
                self.assertIn("angle=90,mirror=no,flip=no", b.cmds[i + 2][1])
            self.assertEqual(len(b.cmds), 3 * len(models[M3]["pieces"]))
            with self.assertRaises(ValueError):
                b.fill(name, -1)

    def test_wrong_unit_and_invalid_input(self):
        for key, bad in [("unit", "inch"), ("mirror", True)]:
            with patch.dict(cfg, {key: bad}), self.assertRaises(ValueError):
                layout.preflight()
        with patch.dict(cfg["panel"], {"gap": 9999}), self.assertRaises(ValueError):
            layout.preflight()
        with patch.dict(models[M1], {"pieces": [[1, 2, "0;exit"]]}), self.assertRaises(ValueError):
            layout.preflight()
