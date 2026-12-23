import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "scripts"))
import live_qa  # noqa: E402


class LiveQaEvaluatorTests(unittest.TestCase):
    def test_parse_telemetry_line(self):
        line = '12-23 14:01:02.123  1234  5678 I SpatialTelemetry: {"t":1000,"fps":60.0,"gesture":"NONE"}'
        parsed = live_qa.parse_telemetry_line(line)
        self.assertIsNotNone(parsed)
        self.assertEqual(parsed["t"], 1000)
        self.assertEqual(parsed["gesture"], "NONE")
        self.assertIsNone(live_qa.parse_telemetry_line("not json"))

    def test_t1_tracking_lock(self):
        samples = [
            {"fps": 60, "camFps": 30, "L": {"tr": True, "z": -0.5}, "R": {"tr": False}},
            {"fps": 60, "camFps": 30, "L": {"tr": True, "z": -0.5}, "R": {"tr": True, "z": -0.52}},
            {"fps": 60, "camFps": 30, "L": {"tr": True, "z": -0.49}, "R": {"tr": True, "z": -0.51}},
            {"fps": 60, "camFps": 30, "L": {"tr": False}, "R": {"tr": True, "z": -0.50}},
        ]
        res = live_qa.eval_t1_tracking_lock(samples)
        self.assertTrue(res.passed, res.summary)

    def test_t2_fist_grab_3d_move_and_locked_orientation(self):
        samples = [
            {"gesture": "NONE", "wins": [{"id": 1, "x": 0.0, "y": 0.05, "z": -1.2, "qx": 0.0, "qy": 0.0}]},
            {"gesture": "FIST_GRAB", "wins": [{"id": 1, "x": 0.25, "y": 0.10, "z": -1.45, "qx": 0.0, "qy": 0.0}]},
        ]
        self.assertTrue(live_qa.eval_t2_fist_grab_3d_move(samples).passed)

        # Fail if orientation drifted
        bad = [
            {"gesture": "NONE", "wins": [{"id": 1, "x": 0.0, "y": 0.05, "z": -1.2, "qx": 0.0, "qy": 0.0}]},
            {"gesture": "FIST_GRAB", "wins": [{"id": 1, "x": 0.25, "y": 0.10, "z": -1.45, "qx": 0.0, "qy": 0.2}]},
        ]
        self.assertFalse(live_qa.eval_t2_fist_grab_3d_move(bad).passed)

    def test_t5_edge_rotate_catches_z_teleport_regression(self):
        good = [
            {"gesture": "HORIZONTAL_ROTATION", "wins": [{"id": 1, "x": 0.0, "y": 0.0, "z": -1.2, "qx": 0.0, "qy": 0.0}]},
            {"gesture": "HORIZONTAL_ROTATION", "wins": [{"id": 1, "x": 0.0, "y": 0.0, "z": -1.2, "qx": 0.0, "qy": 0.18}]},
        ]
        self.assertTrue(live_qa.eval_t5_two_hand_edge_rotate(good).passed)

        teleported = [
            {"gesture": "HORIZONTAL_ROTATION", "wins": [{"id": 1, "x": 0.0, "y": 0.0, "z": -1.2, "qx": 0.0, "qy": 0.0}]},
            {"gesture": "HORIZONTAL_ROTATION", "wins": [{"id": 1, "x": 0.0, "y": 0.0, "z": -0.52, "qx": 0.0, "qy": 0.18}]},
        ]
        self.assertFalse(live_qa.eval_t5_two_hand_edge_rotate(teleported).passed)

    def test_t6_clasp_close(self):
        samples = [
            {"gesture": "FIST_GRAB", "wins": [{"id": 1}]},
            {"gesture": "CLASP_CLOSE", "wins": [{"id": 1}]},
            {"gesture": "NONE", "wins": []},
        ]
        self.assertTrue(live_qa.eval_t6_clasp_close(samples).passed)

    def test_t7_palm_dock_flicker_rejection(self):
        clean = [{"dock": False}, {"dock": True}, {"dock": True}]
        self.assertTrue(live_qa.eval_t7_palm_dock_toggle(clean).passed)
        flickery = [{"dock": i % 2 == 0} for i in range(10)]
        self.assertFalse(live_qa.eval_t7_palm_dock_toggle(flickery).passed)

    def test_t9_6dof_world_lock_anchor_stability(self):
        good = [
            {"pose": "WORLD_LOCKED", "head": {"qx": 0.0, "qy": 0.0}, "wins": [{"id": 1, "x": 0.0, "z": -1.2}]},
            {"pose": "WORLD_LOCKED", "head": {"qx": 0.02, "qy": 0.22}, "wins": [{"id": 1, "x": 0.0, "z": -1.2}]},
        ]
        self.assertTrue(live_qa.eval_t9_6dof_world_lock_and_recenter(good).passed)

        head_locked_only = [
            {"pose": "HEAD_LOCKED", "head": {"qx": 0.0, "qy": 0.22}, "wins": [{"id": 1, "x": 0.0, "z": -1.2}]},
        ]
        self.assertFalse(live_qa.eval_t9_6dof_world_lock_and_recenter(head_locked_only).passed)

    def test_t10_interior_click_and_drag(self):
        good = [
            {"gesture": "PINCH", "wins": [{"id": 1, "clicks": 1, "ink": 1}]},
            {"gesture": "PINCH", "wins": [{"id": 1, "clicks": 2, "ink": 12}]},
        ]
        self.assertTrue(live_qa.eval_t10_interior_click_and_drag(good).passed)
        bad_grab = [
            {"gesture": "FIST_GRAB", "wins": [{"id": 1, "clicks": 1, "ink": 5}]},
        ]
        self.assertFalse(live_qa.eval_t10_interior_click_and_drag(bad_grab).passed)


if __name__ == "__main__":
    unittest.main()
